package org.prooftray.app.camera

import android.app.Application
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.prooftray.app.camera.nikon.NikonCameraController
import org.prooftray.app.camera.nikon.NikonReports
import org.prooftray.app.camera.nikon.nikonScanFilters
import org.prooftray.app.camera.nikon.nikonScanResult
import org.prooftray.app.camera.sony.SonyCameraController
import org.prooftray.app.camera.sony.SonyReports
import org.prooftray.app.camera.sony.sonyScanFilters
import org.prooftray.app.camera.sony.sonyScanResult
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.SortOrder

/** Service and UI entry point. Route requests here; each camera controller owns its radio and session policy. */
class CameraController private constructor(private val context: Application) {
    init { check(Application.getProcessName() == context.packageName + ":camera") { "相机会话只能由相机服务创建" } }
    private val host = CameraSessionHost(context, ::onReady)
    private val settings = host.settings
    private val nikonReports = NikonReports()
    private val sonyReports = SonyReports()
    private val nikonDriver = lazy { NikonCameraController(host, nikonReports, ::disconnectByUser) }
    private val sonyDriver = lazy { SonyCameraController(host, sonyReports) }
    private val nikon by nikonDriver
    private val sony by sonyDriver
    private val manual = ManualCameraConnection(host, ::driver)
    private val imports = host.imports
    private val browser = host.browser
    private var backgroundRelease: Job? = null
    val state = host.camera
    val bleState = host.scanner.state.asStateFlow()
    val autoState = host.automaticStatus(nikonReports.automatic)
    val endpoints = host.discovery.endpoints
    val catalogChanged = host.catalogChanged
    internal val locationChanges = merge(nikonReports.locationRequests, sonyReports.locationRevision.map { Unit })
    internal val sonyStandbyAllowed = sonyReports.standbyAllowed.asStateFlow()
    internal val nikonStandbyAllowed = nikonReports.standbyAllowed.asStateFlow()
    internal val location = CameraLocationRouter(settings, state) { owner, selected, current ->
        driver(selected.selectedCamera?.make)?.location(owner, selected, current)
    }

    private fun driver(make: CameraMake?): CameraDriver? = when (make) {
        CameraMake.NIKON -> nikon
        CameraMake.SONY -> sony
        else -> null
    }

    private fun existingDriver(make: CameraMake): CameraDriver? = when (make) {
        CameraMake.NIKON -> if (nikonDriver.isInitialized()) nikon else null
        CameraMake.SONY -> if (sonyDriver.isInitialized()) sony else null
        CameraMake.OTHER -> null
    }

    private val selectedMake get() = settings.state.value.selectedCamera?.make ?: CameraMake.OTHER
    private val activeMake get() = host.active?.link?.make?.takeUnless { it == CameraMake.OTHER } ?: host.active?.make ?: selectedMake

    private fun onReady() {
        if (!host.foreground) scheduleBackgroundRelease()
    }

    internal fun setAppVisible(visible: Boolean): Unit = synchronized(host) {
        if (visible == host.foreground) return
        host.visibility.value = visible
        driver(selectedMake)?.setVisible(visible)
        if (selectedMake != CameraMake.SONY && sonyDriver.isInitialized()) sony.setVisible(visible)
        backgroundRelease?.cancel()
        if (visible) {
            host.wifiSession()?.link?.refreshCatalog(user = true)
            host.wakeTransfers()
        } else scheduleBackgroundRelease()
    }

    private fun scheduleBackgroundRelease() {
        val owner = host.active ?: return
        backgroundRelease?.cancel()
        backgroundRelease = host.scope.launch {
            delay(1000)
            synchronized(host) {
                if (host.foreground || host.active !== owner) return@synchronized
                val camera = state.value
                if (!camera.connected && !camera.recovering) return@synchronized
                if (settings.state.value.keepWifiInBackground(camera.connectionMake, camera.wifiMode)) return@synchronized
                if (camera.recovering) host.stopRecovery("后台已停止连接恢复")
                else endConnection(all = false, onBackground = true)
            }
        }
    }

    private fun prepareOwner(make: CameraMake) {
        val previous = activeMake
        if (host.active?.make == make || previous == make || previous == CameraMake.OTHER) return
        host.retire()
        existingDriver(previous)?.let {
            it.disconnectControl()
            host.handOver(it)
        }
    }

    fun connect(config: CameraConnection): Unit = synchronized(host) {
        if (host.changingSelection || state.value.connecting) return
        val station = config.station(endpoints.value)
        val make = config.make.takeUnless { it == CameraMake.OTHER } ?: station?.make?.takeUnless { it == CameraMake.OTHER } ?: selectedMake
        val target = config.copy(make = make)
        if (make == CameraMake.OTHER && existingDriver(activeMake)?.reuse(target, station) == true) return
        prepareOwner(make)
        host.retry = { connect(config) }
        val vendor = driver(make)
        if (vendor == null) manual.connect(target, station) else vendor.connect(target, station)
    }

    fun wakeWifi(receiveSelection: Boolean = false): Unit = synchronized(host) {
        if (host.changingSelection || state.value.connecting) return
        val make = selectedMake
        if (receiveSelection && make != CameraMake.SONY) return
        if (receiveSelection && sony.receiveInSession()) return
        check(make != CameraMake.OTHER) { "请先搜索并配对相机" }
        prepareOwner(make)
        host.retry = { wakeWifi(receiveSelection) }
        if (receiveSelection) sony.wakeWifi(receiveSelection = true) else checkNotNull(driver(make)).wakeWifi()
    }

    fun retryConnection(): Unit = synchronized(host) {
        if (!host.changingSelection && !state.value.connecting) host.retry?.invoke()
        Unit
    }

    fun answerCameraPrompt(id: String, allow: Boolean, remember: Boolean): Unit = synchronized(host) {
        host.active?.answer(id, allow, remember)
        Unit
    }

    fun scanBle(): Unit = synchronized(host) {
        if (host.changingSelection) return
        host.userConnected()
        CameraService.start(context)
        if (nikonDriver.isInitialized() && activeMake == CameraMake.NIKON) nikon.cancelBluetooth()
        host.scanner.scan(nikonScanFilters() + sonyScanFilters(), { result -> sonyScanResult(result) ?: nikonScanResult(result) })
        Unit
    }

    fun stopBleScan(): Unit = synchronized(host) {
        host.scanner.stopScan()
        host.scanner.state.update { it.record(if (it.authenticated) "已停止搜索，蓝牙控制仍连接" else "已停止搜索") }
    }

    fun connectBle(camera: BleCamera): Unit = synchronized(host) {
        if (host.changingSelection || state.value.connectionPhase == ConnectionPhase.DISCONNECTING) return
        val saved = settings.state.value
        val vendor = checkNotNull(driver(camera.make)) { "此相机请使用手动 Wi-Fi 连接" }
        val known = vendor.knownCamera(camera, saved)
        if (known != null && known.hasScanRegistration && known.id != saved.selectedCameraId) {
            selectCamera(known.id)
            return
        }
        if (!canChangeCamera()) return
        val previous = activeMake
        disconnectNow()
        if (previous != camera.make) existingDriver(previous)?.let(host::handOver)
        host.retry = { connectBle(camera) }
        vendor.pair(camera, known, repair = false)
    }

    fun repairSelectedCamera(): Unit = synchronized(host) {
        val target = settings.state.value.selectedCamera ?: return
        if (!canChangeCamera()) return
        if (state.value.connected || state.value.connecting) {
            host.state.update { it.copy(message = "请先断开当前连接，再重新配对这台相机") }
            return
        }
        if (target.controlAddress.isBlank()) {
            host.state.update { it.copy(message = "请先搜索并选择这台相机的蓝牙控制设备") }
            return
        }
        val camera = BleCamera(target.controlAddress, target.name, make = target.make)
        disconnectNow()
        host.retry = { repairSelectedCamera() }
        checkNotNull(driver(target.make)).pair(camera, target, repair = true)
    }

    fun selectCamera(id: String): Unit = synchronized(host) {
        val saved = settings.state.value
        if (saved.cameras.none { it.id == id }) return
        val current = state.value
        if (saved.selectedCameraId == id && current.pairingTarget == null && (!current.connected || current.activeCameraId == id)) return
        changeSelection { settings.selectCamera(id) }
    }

    fun removeCamera(id: String): Unit = synchronized(host) {
        val saved = settings.state.value
        if (saved.cameras.none { it.id == id } || host.changingSelection) return
        if (saved.selectedCameraId == id || state.value.activeCameraId == id) changeSelection { settings.removeCamera(id) }
        else if (state.value.pairingTarget == null && !bleState.value.pairingInProgress) settings.removeCamera(id)
        else host.state.update { it.copy(message = "请等待当前蓝牙操作结束后再移除设备") }
    }

    private fun canChangeCamera(): Boolean {
        if (host.changingSelection || state.value.connectionPhase == ConnectionPhase.DISCONNECTING) return false
        if (autoState.value.transferring || host.transfers.value.any { it.status == DownloadStatus.RUNNING }) {
            host.state.update { it.copy(message = "请先完成或停止当前传图") }
            return false
        }
        return true
    }

    private fun changeSelection(change: () -> Unit) {
        if (!canChangeCamera()) return
        host.changingSelection = true
        val previous = setOf(activeMake, selectedMake).mapNotNull(::existingDriver)
        endConnection(all = true) {
            host.state.update { it.copy(connecting = true, busy = true, connectionPhase = ConnectionPhase.DISCONNECTING, stage = "正在切换相机") }
            host.scope.launch {
                try {
                    host.awaitHandover()
                    previous.forEach { it.awaitControlIdle() }
                    runCatching { location.finishSelection() }
                    synchronized(host) {
                        previous.forEach { it.clearDeviceState() }
                        change()
                    }
                } finally {
                    synchronized(host) {
                        host.changingSelection = false
                        val selected = settings.state.value.selectedCameraId != null
                        host.state.update { it.disconnected(it.generation).copy(cameraName = "", manuallyDisconnected = selected) }
                    }
                }
            }
        }
    }

    private fun stopControl(make: CameraMake) {
        existingDriver(make)?.disconnectControl()
    }

    private fun disconnectNow() {
        val previous = activeMake
        host.retry = null
        host.scanner.stopScan()
        host.retire()
        stopControl(previous)
        if (selectedMake != previous) stopControl(selectedMake)
    }

    fun disconnect() = synchronized(host) { if (!host.changingSelection) disconnectNow() }
    fun disconnectControl() = synchronized(host) { stopControl(selectedMake) }
    fun disconnectWifiSession() = synchronized(host) { endConnection(all = false) }
    fun disconnectByUser() = synchronized(host) { endConnection(all = true) }

    private fun endConnection(all: Boolean, onBackground: Boolean = false, afterDisconnect: (() -> Unit)? = null) {
        if (state.value.connectionPhase == ConnectionPhase.DISCONNECTING) return
        val owner = host.active
        owner?.beforeDisconnect?.invoke()
        val previous = activeMake
        if (all) {
            host.preferences.edit().putBoolean("disconnected", true).apply()
            host.retry = null
            host.state.update { it.copy(manuallyDisconnected = true) }
        }
        fun finish() {
            if (all) {
                disconnectNow()
                host.state.update { it.copy(stage = "相机已断开", manuallyDisconnected = true) }
                afterDisconnect?.invoke()
            } else {
                host.retire()
                if (onBackground) host.state.update {
                    it.copy(stage = "已按后台设置释放 Wi-Fi", message = "重新连接同一台相机后会复核未完成任务")
                }
                if (selectedMake == previous) existingDriver(previous)?.wifiReleased()
            }
        }
        if (state.value.connecting && !all) {
            disconnectNow()
            return
        }
        val link = owner?.link
        if (owner == null || link?.connected != true || state.value.connecting || link.make == CameraMake.OTHER) {
            finish()
            return
        }
        host.state.update { it.copy(connecting = true, connectionPhase = ConnectionPhase.DISCONNECTING, stage = "正在断开相机") }
        owner.scope.coroutineContext.cancelChildren()
        val deadline = owner.scope.launch { delay(1800); link.close() }
        owner.scope.launch {
            try { host.requests.withLock { link.finishImportSession() } }
            catch (stop: CancellationException) { throw stop }
            catch (_: Exception) { /* Closing the transport also ends an interrupted session. */ }
            finally {
                deadline.cancel()
                synchronized(host) { if (host.active === owner) finish() }
            }
        }
    }

    fun discoverSta() = host.discovery.discover()
    fun pairedDevices(): List<BleCamera> = host.scanner.pairedDevices()
    fun discoverClassic() = synchronized(host) { if (selectedMake == CameraMake.NIKON) nikon.discoverClassic() }
    fun connectSavedControl() = synchronized(host) { if (selectedMake == CameraMake.NIKON) nikon.connectSavedControl() }
    fun checkBluetoothTransfers(): Unit = synchronized(host) {
        if (selectedMake == CameraMake.NIKON) nikon.checkBluetoothTransfers()
    }
    fun checkWmuTransfers(generation: Int) = synchronized(host) { if (activeMake == CameraMake.NIKON) nikon.checkWmuTransfers(generation) }
    fun beginRegistration() = synchronized(host) { if (activeMake == CameraMake.NIKON) nikon.beginRegistration() }
    fun switchToNikonBluetooth(): Unit = synchronized(host) {
        if (selectedMake == CameraMake.NIKON) {
            prepareOwner(CameraMake.NIKON)
            nikon.switchToNikonBluetooth()
        }
    }
    internal fun assignBluetoothDevice(cameraId: String?, address: String, name: String, control: Boolean): Unit = synchronized(host) {
        check(selectedMake != CameraMake.SONY) { "所选机身已变化" }
        nikon.assignBluetoothDevice(cameraId, address, name, control)
    }

    fun receiveSonyInSession() = synchronized(host) { activeMake == CameraMake.SONY && sony.receiveInSession() }
    fun cancelSonyBatch(generation: Int, version: Int) = synchronized(host) {
        if (activeMake == CameraMake.SONY) sony.cancelBatch(generation, version)
    }
    suspend fun resumeSonyBatch(generation: Int, batch: String) {
        if (activeMake == CameraMake.SONY) sony.resumeBatch(generation, batch)
    }
    internal fun setSonyStandbyRunning(running: Boolean) {
        if (running || sonyDriver.isInitialized()) sony.setStandbyRunning(running)
    }
    internal fun isSonyConnection(): Boolean = activeMake == CameraMake.SONY
    internal fun restoreNikonStandby() = synchronized(host) { selectedMake == CameraMake.NIKON && nikon.restoreStandby() }

    internal fun transferServiceStopped(): Unit = synchronized(host) {
        if (host.changingSelection) return
        existingDriver(activeMake)?.transferServiceStopped() ?: disconnectNow()
    }

    internal fun restoreVisibleStandby(): Unit = synchronized(host) {
        if (!host.foreground || host.changingSelection || state.value.manuallyDisconnected || !canScanCameras(context)) return
        try {
            host.scanner.refreshAdapterState()
            driver(selectedMake)?.restoreVisibleStandby()
        } catch (error: RuntimeException) {
            Log.w("ProofTray.Bluetooth", "Standby service unavailable", error)
            host.state.update { it.copy(message = "系统未允许启动后台蓝牙监听，请检查附近设备权限和后台运行设置") }
        }
    }

    fun resumeAutomaticDownloads(): Unit = synchronized(host) {
        if (host.changingSelection) return
        host.userConnected()
        driver(selectedMake)?.resumeAutomatic()
    }

    fun resumeLocationSync(): Unit = synchronized(host) {
        if (host.changingSelection) return
        host.userConnected()
        driver(selectedMake)?.resumeLocation()
    }

    fun setCatalogSort(order: SortOrder): Unit = synchronized(host) {
        if (host.catalogSort == order) return
        host.catalogSort = order
        browser.refresh(state.value.catalogBatchSize, order.catalogDirection(), sortChanged = true)
    }

    fun refreshDiagnostics(): Unit = synchronized(host) {
        val details = state.value.connectionDetails(host.active?.link?.trace, if (host.foreground) "前台" else "后台", host.transfers.value)
        host.state.update { it.copy(sessionDetails = details) }
    }

    fun refresh() = host.refresh()
    fun loadMore() = browser.loadMore(state.value.catalogBatchSize, host.catalogSort.catalogDirection())
    fun autoLoadMore(readId: Long) {
        val camera = state.value
        if (camera.canAutoLoadCatalog && camera.catalogReadId == readId) {
            browser.loadMore(camera.catalogBatchSize, host.catalogSort.catalogDirection(), readId)
        }
    }
    fun stopCatalogRead() = browser.stopReading()
    fun jumpToDay(day: CameraCaptureDay) {
        val camera = state.value
        if (camera.connected && !camera.connecting && day in camera.catalogDates) {
            browser.refresh(camera.catalogBatchSize, host.catalogSort.catalogDirection(), day)
        }
    }
    fun requestPreview(id: String, detailed: Boolean): () -> Unit = browser.requestPreview(id, detailed)

    internal suspend fun inspectPhoto(id: String, generation: Int, source: String, show: suspend (String) -> Unit) {
        val session = checkNotNull(host.wifiSession()) { "请先连接原相机" }
        check(session.generation == generation && session.sourceId == source) { "连接已变化，请重新查看照片" }
        browser.inspect(id, host.scheduler(session).access, show)
    }

    fun setCatalogBatchSize(size: Int?) {
        require(CatalogBatchSize.valid(size)) { "请输入 1–5000 的整数，或选择不限" }
        host.preferences.edit().apply {
            if (size == null) putString("batchSize", CatalogBatchSize.UNLIMITED_PREF) else putInt("batchSize", size)
        }.apply()
        host.state.update { it.copy(catalogBatchSize = size) }
    }

    suspend fun clearImportList(generation: Int, source: String) {
        imports.awaitReady()
        val identity = source.takeIf { it.isNotBlank() }
        imports.catalog.whenIdle(identity, null) {
            val camera = state.value
            check(camera.generation == generation && camera.sourceId == source) { "机身已变化，未清理列表" }
            browser.clearImportList(identity)
        }
    }

    internal suspend fun hideImportSelection(generation: Int, source: String?, ids: Set<String>): Set<String> {
        imports.awaitReady()
        return imports.catalog.hide(source, ids) { state.value.generation == generation }
    }

    suspend fun enqueue(generation: Int, source: String, ids: Set<String>, variant: DownloadVariant): Int {
        val session = checkNotNull(host.wifiSession()) { "请先连接相机" }
        check(session.generation == generation && session.sourceId == source) { "相机已重连，请重新选择" }
        val photos = ids.mapNotNull { browser.photos[it] }
        check(photos.size == ids.size) { "请连接原相机并刷新目录后再添加导入" }
        return host.scheduler(session).enqueue(photos, variant, automatic = false)
    }

    fun pause(paused: Boolean): Unit = synchronized(host) {
        host.preferences.edit().putBoolean("downloadPaused", paused).apply()
        imports.setPaused(paused)
        host.wakeTransfers()
        if (paused) host.stopRecovery("已暂停自动恢复")
    }

    suspend fun cancel(id: String) {
        imports.awaitReady()
        synchronized(host) {
            if (state.value.recovering) {
                val source = host.active?.recovery?.sourceId
                val last = host.transfers.value.singleOrNull {
                    it.canTransfer && it.channel == DownloadChannel.WIFI && it.owner.sourceId == source
                }
                if (last?.id == id) host.stopRecovery("已取消本次传输和自动恢复")
            }
        }
        try { imports.maintenance.cancel(id) } finally { host.wakeTransfers() }
    }

    suspend fun retry(ids: Set<String>) {
        imports.awaitReady()
        val admitted = try {
            imports.maintenance.retry(ids) { pending ->
                host.active?.scheduler?.access?.let { it.live && it.owns(pending) } == true
            }
        } finally { host.wakeTransfers() }
        val bluetooth = admitted.filter { it.channel == DownloadChannel.BLUETOOTH }
        if (bluetooth.isEmpty()) return
        synchronized(host) {
            if (selectedMake == CameraMake.NIKON) nikon.checkBluetoothTransfers(bluetooth)
            else host.state.update { it.copy(message = "请先选择此任务原来的机身") }
        }
    }

    suspend fun clearDownloadHistory() {
        imports.awaitReady()
        imports.catalog.clearFinished()
    }

    suspend fun clearImportHistory() {
        imports.awaitReady()
        imports.catalog.clearHistory { autoState.value }
    }

    companion object {
        @Volatile private var instance: CameraController? = null
        fun get(context: Context): CameraController = instance ?: synchronized(this) {
            instance ?: CameraController(context.applicationContext as Application).also { instance = it }
        }
    }
}
