package org.prooftray.app.camera.nikon

import android.util.Log
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import org.prooftray.app.camera.AutoDownloadState
import org.prooftray.app.camera.BleCamera
import org.prooftray.app.camera.BleState
import org.prooftray.app.camera.CameraBrowseSession
import org.prooftray.app.camera.CameraConnection
import org.prooftray.app.camera.CameraDriver
import org.prooftray.app.camera.CameraEndpoint
import org.prooftray.app.camera.CameraIdentity
import org.prooftray.app.camera.CameraLocationChannel
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraMode
import org.prooftray.app.camera.CameraPrompt
import org.prooftray.app.camera.CameraService
import org.prooftray.app.camera.CameraSession
import org.prooftray.app.camera.CameraSessionHost
import org.prooftray.app.camera.CameraState
import org.prooftray.app.camera.CameraWifiSettings
import org.prooftray.app.camera.ConnectionPhase
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.IdentifiedCamera
import org.prooftray.app.camera.PtpLink
import org.prooftray.app.camera.WifiLease
import org.prooftray.app.camera.WifiRoute
import org.prooftray.app.camera.cameraSerial
import org.prooftray.app.camera.cameraSerialMatches
import org.prooftray.app.camera.canScanCameras
import org.prooftray.app.camera.dataReady
import org.prooftray.app.camera.matchesSelection
import org.prooftray.app.camera.runtime.CameraImports
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.camera.verifyCamera
import org.prooftray.app.camera.withDirectRoute
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.domain.SavedCamera

internal class NikonReports {
    val standbyAllowed = MutableStateFlow(true)
    val automatic = MutableStateFlow(AutoDownloadState())
    val locationSample = AtomicReference<Any?>()
    val locationRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
}

internal interface NikonTransferHost {
    val camera: StateFlow<CameraState>
    val ble: NikonBle
    fun wifiSession(): CameraBrowseSession?
    fun clientIdentity(): ByteArray
    suspend fun reconnectBluetooth(camera: BleCamera, cameraId: String)
    val imports: CameraImports
}

/** Owns Nikon control, classic transfer, radio handoff, PTP registration and recovery. */
internal class NikonCameraController(
    private val host: CameraSessionHost, private val reports: NikonReports, private val disconnectByUser: () -> Unit
) : CameraDriver, NikonTransferHost {
    private val context = host.context
    private val scope = host.scope
    private val settings = host.settings
    private val identities = host.identities.nikon
    private val state = host.camera
    private val mutableState = host.state
    override val camera get() = state
    private val scanner = NikonBleScanner(host.scanner, settings.state, identities, host.visible)
    override val ble = NikonBle(context, scope, identities, scanner)
    private val nikonImports = NikonBluetoothAutomation(context, scope, settings, this, reports)
    private val bluetoothPairing: BluetoothPairingCoordinator by lazy {
        BluetoothPairingCoordinator(context, scope, ble, settings) {
            nikonImports.cancelActiveBluetooth()
            nikonImports.awaitBluetoothIdle()
        }
    }
    private val automatic get() = nikonImports.state
    private val standbyAllowed get() = nikonImports.standbyEnabled
    private var suspendedByService = false
    private var manualBluetoothJob: Job? = null
    private val pendingRetries = linkedSetOf<String>()
    private var manualRegistration: Job? = null
    private var wmuJob: Job? = null
    private var lease: WifiLease<NikonWifiPlan>? = null

    override fun wifiSession() = host.wifiSession()
    override fun clientIdentity() = identities.bleIdentity() ?: error("请先完成本应用的 BLE 配对")
    override val imports get() = host.imports

    override suspend fun reconnectBluetooth(camera: BleCamera, cameraId: String) {
        currentCoroutineContext().ensureActive()
        val job = synchronized(host) {
            val target = settings.state.value.selectedCamera
            if (host.changingSelection || target == null || target.id != cameraId || !nikonImports.canReconnectAutomatically() ||
                !matchesCameraName(camera.name, setOf(target.name))) {
                throw CancellationException("相机或连接意图已变化")
            }
            check(scanner.pairedDevices().any { it.classic && it.address == settings.state.value.transferAddress }) {
                "系统配对已移除，请在前台重新配对相机"
            }
            CameraService.start(context)
            bluetoothPairing.connect(camera, target, initializePairing = false, onFailure = nikonImports::standbyFailed)
        }
        job.join()
    }

    override fun knownCamera(device: BleCamera, saved: AppSettings): SavedCamera? {
        val exact = saved.cameras.firstOrNull { it.make == CameraMake.NIKON &&
            (if (device.classic) it.transferAddress else it.controlAddress).equals(device.address, true) }
        if (exact != null) return exact
        if (device.classic) return saved.selectedCamera?.takeIf { it.make == CameraMake.NIKON }
        if (!scanner.registeredAdvertisement(device)) return null
        val candidates = saved.cameras.filter {
            it.hasScanRegistration && it.make == CameraMake.NIKON && matchesCameraName(device.name, setOf(it.name))
        }
        check(candidates.size <= 1 && candidates.singleOrNull()?.serial?.isBlank() != true) {
            "发现已登记的同名机身，请从「我的相机」选择目标并连接"
        }
        return candidates.singleOrNull()
    }

    override fun pair(device: BleCamera, known: SavedCamera?, repair: Boolean) {
        val attempt = host.begin(CameraMake.NIKON, ConnectionPhase.BLUETOOTH, pairing = device)
        attempt.onRetire = { bluetoothPairing.cancel(); ble.disconnect() }
        attempt.start({ error -> attempt.pairingFailed(error) }) {
            nikonImports.awaitBluetoothIdle()
            val pairing = attempt.locked {
                val initialize = repair || known?.hasScanRegistration != true || device.classic
                val confirm: (suspend (CameraPrompt, String) -> Unit)? = if (repair) {
                    { kind, target -> attempt.confirm(kind, target, "等待确认相机配对", reject = { host.retire() }) }
                } else null
                bluetoothPairing.connect(device, known, rediscover = repair, initializePairing = initialize, confirmRepair = confirm)
            }
            pairing.await()
            currentCoroutineContext().ensureActive()
            attempt.locked {
                val status = ble.state.value
                val selected = settings.state.value.selectedCamera
                check(status.systemPaired && selected?.make == CameraMake.NIKON &&
                    status.classicAddress.equals(selected.transferAddress, true)) { status.message }
                ble.requireSystemBond(status.classicAddress)
                nikonImports.allowStandbyReconnect(true)
                attempt.paired(status.message)
                runCatching { restoreVisibleStandby() }.onFailure { Log.w("ProofTray.Camera", "Standby unavailable", it) }
            }
        }
    }

    private data class NikonWifiPlan(
        val connection: CameraConnection, val cameraId: String? = null, val serial: String? = null,
        val station: CameraEndpoint? = null, val bond: String? = null
    )

    override fun reuse(request: CameraConnection?, station: CameraEndpoint?): Boolean {
        val current = lease ?: return false
        if (station?.registration == true && !identities.registered(station)) return false
        if (station?.guid != null && station.guid != current.plan.station?.guid) return false
        return current.matches(host, request, station)
    }

    override fun connect(config: CameraConnection, station: CameraEndpoint?) {
        if (reuse(config, station)) return
        start(NikonWifiPlan(config, serial = station?.let(identities::stationSerial), station = station))
    }

    override fun wakeWifi() {
        if (reuse(null, null)) return
        val selected = settings.state.value
        nikonImports.allowStandbyReconnect(true)
        val handoff = selected.selectedCamera?.takeUnless { it.nikonWifiSupported == false }?.let(nikonImports::takeWifiHandoff)
        try { start(null, handoff = handoff) }
        catch (error: Exception) { handoff?.close(); throw error }
    }

    private fun start(plan: NikonWifiPlan?, previous: WifiLease<NikonWifiPlan>? = null, handoff: NikonWifiHandoff? = null) {
        val selected = settings.state.value
        val phase = if (plan == null) ConnectionPhase.BLUETOOTH else ConnectionPhase.PHONE_WIFI
        val attempt = host.begin(CameraMake.NIKON, phase, recovery = previous?.owner, mode = previous?.plan?.connection?.mode)
        lease = previous
        attempt.beforeDisconnect = { manualRegistration?.cancel() }
        attempt.onRetire = {
            handoff?.close()
            if (plan == null && !state.value.connected && ble.state.value.pairingInProgress) {
                bluetoothPairing.cancel()
                ble.disconnect()
            }
            lease = null
            manualRegistration = null
            wmuJob = null
            ble.releaseWifiReservation()
        }
        // Take an idle cooperative session before advertising Wi-Fi priority to the import watcher.
        manualBluetoothJob?.cancel()
        if (handoff == null) nikonImports.cancelActiveBluetooth()
        attempt.start({ error -> failed(attempt, error) }) {
            attempt.locked { ble.reserveWifi() }
            nikonImports.awaitBluetoothIdle()
            attempt.checkCurrent()
            val prepared = plan ?: prepareWifi(attempt, selected, handoff)
            attempt.withDirectRoute(prepared.connection, prepared.station, previous) { route -> open(attempt, prepared, route) }
        }
    }

    private suspend fun prepareWifi(attempt: CameraSession, selected: AppSettings, handoff: NikonWifiHandoff?): NikonWifiPlan {
        val saved = checkNotNull(selected.selectedCamera) { "请先搜索并配对相机，再连接相机 Wi-Fi" }
        if (saved.nikonWifiSupported == false && ble.wifiSupport(saved.controlAddress) != true) {
            error("机身未报告蓝牙开启 Wi-Fi 的能力，请使用手动连接")
        }
        if (handoff != null) handoff.use {
            attempt.progress(ConnectionPhase.BLUETOOTH, "正在通过已连接的经典蓝牙切换到机身 Wi-Fi")
            val wifi = handoff.migrate { wifiSettings ->
                attempt.checkCurrent()
                check(settings.state.value.selectedCamera?.let(handoff::matches) == true) { "机身或配对记录已更换" }
                ble.requireSystemBond(handoff.transferAddress)
                host.network.checkApSecurity(wifiSettings.security)
                attempt.progress(ConnectionPhase.CAMERA_WIFI, "正在请求机身切换到 Wi-Fi")
            }
            if (wifi != null) return hotspot(wifi, saved.id, handoff.serial, handoff.transferAddress)
        }
        attempt.progress(ConnectionPhase.BLUETOOTH, "正在连接已保存的相机")
        val (control, prepared) = prepareNikonWifi(reset = {
            attempt.progress(ConnectionPhase.BLUETOOTH, "蓝牙准备未完成，正在重新连接同一台相机")
            val latest = settings.state.value
            check(latest.selectedCameraId == saved.id && latest.transferAddress == saved.transferAddress) { "机身或配对记录已更换，请重新连接" }
            ble.disconnectForHandoff(latest.controlAddress)
        }) {
            attempt.checkCurrent()
            val ready = awaitSavedControl("请先搜索并配对相机，再连接相机 Wi-Fi")
            val confirmed = checkNotNull(settings.state.value.selectedCamera?.takeIf { it.id == saved.id }) { "所选相机已更换" }
            ready to ble.prepareCameraHotspot(ready, confirmed.nikonWifiSupported)
        }
        attempt.progress(ConnectionPhase.CAMERA_WIFI, "蓝牙已就绪，正在读取相机热点配置")
        val wifi = ble.startCameraHotspot(prepared) {
            host.network.checkApSecurity(it.security)
            attempt.progress(ConnectionPhase.CAMERA_WIFI, "正在通过蓝牙开启机身 Wi-Fi 热点")
        }
        if (needsBluetoothHandoff(control.modelNumber)) {
            ble.disconnectForHandoff(control.connectedAddress, prepared)
            ble.connectionMessage("正在切换到相机 Wi-Fi")
        }
        return hotspot(wifi, saved.id, cameraSerial(control.serialNumber), control.classicAddress)
    }

    private fun hotspot(wifi: CameraWifiSettings, id: String, serial: String?, bond: String): NikonWifiPlan {
        val config = CameraConnection(ssid = wifi.ssid, password = wifi.password, security = wifi.security, make = CameraMake.NIKON)
        return NikonWifiPlan(config, id, serial, bond = bond)
    }

    private suspend fun open(attempt: CameraSession, plan: NikonWifiPlan, route: WifiRoute) {
        plan.bond?.let(ble::requireSystemBond)
        attempt.progress(ConnectionPhase.PTP, "Wi-Fi 已就绪，正在建立相机传图会话")
        val config = plan.connection
        val ptp = nikonPtpLink(route.network, route.host, config.port, config.mode, attempt::socketFailed, attempt::diagnostic)
        configure(attempt, ptp, ptp.nikon)
        attempt.open(ptp) { ptp.connect(identities.initiator(config), config.make) }
        plan.station?.takeIf { it.registration }?.let { registerStation(it, ptp, attempt) }
        attempt.resetBrowser()
        attempt.locked {
            val routeId = host.network.routeId(route.binding)
            val identity = attempt.verifyCamera(plan.cameraId, plan.serial, registration = plan.station?.registration == true,
                matchBySerial = true)
            lease = WifiLease(route, plan, identity, routeId)
            connected(attempt, identity, config.mode)
        }
    }

    override fun identified(attempt: CameraSession, ptp: PtpLink, route: WifiRoute, standardOpen: Boolean): IdentifiedCamera {
        val protocol = NikonPtpSession(ptp, alreadyOpen = standardOpen)
        configure(attempt, ptp, protocol)
        return IdentifiedCamera(protocol) {
            val routeId = host.network.routeId(route.binding)
            val identity = attempt.verifyCamera(null, null, matchBySerial = true)
            attempt.adopt(CameraMake.NIKON, { failed(attempt, it) }) {
                lease = null
                manualRegistration = null
                wmuJob = null
            }
            attempt.beforeDisconnect = { manualRegistration?.cancel() }
            lease = WifiLease(route, NikonWifiPlan(route.connection), identity, routeId)
            connected(attempt, identity, route.connection.mode)
        }
    }

    private fun configure(attempt: CameraSession, ptp: PtpLink, protocol: NikonPtpSession) {
        ptp.captureObjectEvents = settings.state.value.automaticEnabled
        protocol.instruction = { instruction -> handleNikonRequest(attempt, ptp, instruction) }
    }

    private fun connected(attempt: CameraSession, identity: CameraIdentity, mode: CameraMode) {
        val session = attempt.publish(identity, mode, ::NikonWifiTransfers) { it.copy(nikonWmu = attempt.link?.nikon?.wmu == true) }
        val automation = NikonWifiAutomation(host, settings, PhotoRepository.get(context), attempt::report)
        attempt.watch(session, automation::run)
        host.refreshBrowser()
    }

    private fun failed(attempt: CameraSession, error: Throwable) {
        val recovery = lease?.takeIf { it.canRecover(host, error) }
        val retain = recovery?.retainedFor(error, host.network) == true
        attempt.failed(error, retain)
        if (recovery != null && (retain || recovery.networkId != null)) start(recovery.plan, recovery)
    }

    private fun handleNikonRequest(attempt: CameraSession, session: PtpLink, instruction: NikonInstruction) {
        attempt.scope.launch {
            host.requests.withLock {
                val active = wifiSession() ?: return@withLock
                val selected = settings.state.value
                if (active.link !== session || active.generation != attempt.generation || selected.selectedCamera?.make != CameraMake.NIKON ||
                    !state.value.matchesSelection(selected.selectedCamera)) return@withLock
                when (instruction) {
                    NikonInstruction.UPDATE_TIME -> if (selected.requestedTimeSync) {
                        try { session.nikon.updateRequestedTime(ble.currentTime()) }
                        catch (error: Exception) { Log.i("ProofTray.Camera", "Nikon clock update unavailable", error) }
                    }
                    NikonInstruction.CURRENT_LOCATION, NikonInstruction.NEW_LOCATION -> {
                        if (selected.locationSync && (!session.nikon.station || selected.nikonStationLocation)) reports.locationRequests.tryEmit(Unit)
                    }
                    else -> Unit
                }
            }
        }
    }

    override fun manualVariant(options: AppSettings) = options.manualVariant

    fun discoverClassic() {
        if (host.changingSelection) return
        host.userConnected()
        nikonImports.allowStandbyReconnect(true)
        val saved = settings.state.value
        if (saved.controlAddress.isBlank()) {
            ble.pairingStatus("请先搜索并选择相机的 BLE 控制设备", false, false)
            return
        }
        CameraService.start(context)
        if (host.active?.link == null) ble.releaseWifiReservation()
        val known = saved.selectedCamera ?: return
        bluetoothPairing.connect(BleCamera(saved.controlAddress, saved.controlName), known, rediscover = true, initializePairing = true)
    }

    /** Reconnects the saved Nikon BLE control link when it is not the live one, then returns its ready state. */
    private suspend fun awaitSavedControl(missingMessage: String, reconnecting: () -> Unit = {}): BleState {
        bluetoothPairing.awaitCurrent()
        val saved = settings.state.value
        check(saved.controlAddress.isNotBlank()) { missingMessage }
        val current = ble.state.value
        if (!current.dataReady || current.connectedAddress != saved.controlAddress) {
            reconnecting()
            val caller = currentCoroutineContext()
            synchronized(host) {
                caller.ensureActive()
                check(!host.changingSelection && settings.state.value.selectedCameraId == saved.selectedCameraId) { "所选相机已更换" }
                bluetoothPairing.connect(BleCamera(saved.controlAddress, saved.controlName), saved.selectedCamera,
                    rediscover = true, initializePairing = false)
            }.await()
        }
        currentCoroutineContext().ensureActive()
        val control = ble.state.value
        check(control.dataReady) { control.message }
        val latest = settings.state.value
        check(latest.selectedCameraId == saved.selectedCameraId && latest.controlAddress.equals(control.connectedAddress, true) &&
            latest.transferAddress.equals(control.classicAddress, true)) { "所选相机或系统配对已更换，请重新连接" }
        ble.requireSystemBond(control.classicAddress)
        return control
    }

    fun assignBluetoothDevice(cameraId: String?, address: String, name: String, control: Boolean) {
        val camera = state.value
        check(!host.changingSelection && !camera.connected && !camera.connecting && !ble.state.value.pairingInProgress &&
            !automatic.value.transferring && host.transfers.value.none { it.status == DownloadStatus.RUNNING }) {
            "请先结束相机连接和传输"
        }
        check(settings.state.value.selectedCameraId == cameraId) { "所选机身已变化" }
        if (control) { host.retry = null; host.retire() }
        disconnectControl()
        settings.update { latest ->
            check(latest.selectedCameraId == cameraId && address.isNotBlank() &&
                (latest.selectedCamera == null || latest.selectedCamera?.make == CameraMake.NIKON)) { "所选机身已变化" }
            check(latest.cameras.none { it.id != cameraId &&
                (address.equals(it.controlAddress, true) || address.equals(it.transferAddress, true)) }) { "该设备已关联其他机身" }
            val current = latest.selectedCamera ?: SavedCamera(make = CameraMake.NIKON, name = name, controlAddress = "")
            latest.withCamera(if (control) current.copy(controlAddress = address, name = name.ifBlank { current.name }, nikonWifiSupported = null)
                else current.copy(transferAddress = address))
        }
    }

    fun cancelBluetooth() = nikonImports.cancelActiveBluetooth()

    override fun disconnectControl() {
        nikonImports.allowStandbyReconnect(false)
        manualBluetoothJob?.cancel()
        bluetoothPairing.cancel()
        ble.disconnect()
        nikonImports.cancelActiveBluetooth()
    }

    override suspend fun awaitControlIdle() {
        manualBluetoothJob?.join()
        bluetoothPairing.awaitCurrent()
        nikonImports.awaitBluetoothIdle()
        ble.awaitRelease()
    }

    override fun clearDeviceState() {
        ble.clearDeviceState()
        nikonImports.clearDeviceState()
        suspendedByService = false
    }

    fun checkWmuTransfers(generation: Int) {
        val attempt = host.active ?: return
        val session = wifiSession()?.takeIf { it.generation == generation && it.link.nikon.wmu } ?: return
        if (!host.foreground || state.value.paused || wmuJob?.isActive == true) return
        wmuJob = attempt.scope.launch {
            try {
                val importer = NikonWifiAutomation(host, settings, PhotoRepository.get(context), attempt::report)
                imports.awaitReady()
                val count = importer.receiveMarked(session)
                mutableState.update {
                    if (it.generation != generation) it else it.copy(stage = "已加入 $count 张机身待传照片")
                }
            } catch (stop: CancellationException) { throw stop }
            catch (error: Exception) {
                mutableState.update { if (it.generation == generation) it.copy(message = error.message ?: "读取机身待传列表失败") else it }
            }
        }
    }

    /** A task retry may share a connection with other requested IDs. It never implies importing the whole marked list. */
    fun checkBluetoothTransfers(retries: List<TransferTask> = emptyList()) {
        if (host.changingSelection) return
        val saved = settings.state.value
        val ids = retries.filter { it.belongsTo(saved) }.mapTo(linkedSetOf()) { it.id }
        if (ids.size != retries.size || saved.controlAddress.isBlank()) {
            if (retries.isNotEmpty()) mutableState.update { it.copy(message = "请先选择此任务原来的尼康机身") }
            if (ids.isEmpty() || saved.controlAddress.isBlank()) return
        }
        if (!nikonImports.beginManualCheck()) {
            pendingRetries += ids
            return
        }
        host.userConnected()
        manualBluetoothJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var result = "蓝牙检查已取消"
            try {
                // Install cleanup even if a disconnect cancels this request before the IO dispatcher first runs it.
                yield()
                CameraService.start(context)
                synchronized(host) {
                    check(!state.value.connected && !state.value.connecting) { "Wi-Fi 正在连接或传输，请先断开 Wi-Fi 会话" }
                    ble.releaseWifiReservation()
                }
                nikonImports.manualProgress("正在等待上一批蓝牙传输结束")
                nikonImports.awaitBluetoothIdle()
                nikonImports.manualProgress("正在检查已关联相机的控制连接")
                awaitSavedControl("请先在设备设置中选择相机的 BLE 控制设备") { nikonImports.manualProgress("正在重新发现并连接已关联相机") }
                nikonImports.manualProgress("正在等待蓝牙通道并检查待传照片")
                val requested = synchronized(host) {
                    check(settings.state.value.selectedCameraId == saved.selectedCameraId) { "所选相机已变化" }
                    if (retries.isEmpty()) null else {
                        ids.addAll(pendingRetries)
                        pendingRetries.clear()
                        ids
                    }
                }
                result = nikonImports.checkBluetoothOnce(requested)
            } catch (stop: CancellationException) { throw stop }
            catch (error: Exception) {
                Log.w("ProofTray.Bluetooth", "manual transfer check failed", error)
                result = "检查未完成：${error.message ?: "请重试"}"
            } finally {
                val caller = currentCoroutineContext()
                synchronized(host) {
                    nikonImports.finishManualCheck(result)
                    val later = host.transfers.value.filter { it.id in pendingRetries && it.canTransfer }
                    pendingRetries.clear()
                    if (caller.isActive && later.isNotEmpty() && settings.state.value.selectedCameraId == saved.selectedCameraId) {
                        checkBluetoothTransfers(later)
                    }
                }
            }
        }
    }

    private fun TransferTask.belongsTo(saved: AppSettings): Boolean {
        if (owner.make != CameraMake.NIKON || (owner.cameraId != null && owner.cameraId != saved.selectedCameraId)) return false
        if (saved.cameras.any { it.id != saved.selectedCameraId && it.wifiSourceId == owner.sourceId }) return false
        if (owner.sourceId.startsWith("bluetooth:", true)) return owner.sourceId.substringAfter(':').equals(saved.transferAddress, true)
        val serial = cameraSerial(owner.sourceId.substringAfterLast(':', ""))
        return cameraSerialMatches(serial, saved.selectedCamera?.serial?.let(::cameraSerial))
    }

    fun switchToNikonBluetooth() {
        if (host.changingSelection) return
        val saved = settings.state.value
        if (saved.controlAddress.isBlank()) return
        val retry = state.value.connectionPhase == ConnectionPhase.FAILED
        host.retire()
        host.retry = null
        host.userConnected()
        val control = ble.state.value
        if (!retry && control.dataReady && control.connectedAddress == saved.controlAddress) {
            CameraService.start(context)
            nikonImports.allowStandbyReconnect(true)
        } else connectSavedControl()
    }

    fun connectSavedControl() {
        if (host.changingSelection) return
        if (settings.state.value.selectedCamera?.make != CameraMake.NIKON) return
        host.userConnected()
        val address = settings.state.value.controlAddress
        check(address.isNotBlank()) { "请先选择 BLE 控制设备" }
        CameraService.start(context)
        nikonImports.allowStandbyReconnect(true)
        if (!state.value.connected && !state.value.connecting) ble.releaseWifiReservation()
        val target = settings.state.value.selectedCamera ?: return
        bluetoothPairing.connect(BleCamera(address, target.name), target, rediscover = true, initializePairing = false)
    }

    override fun wifiReleased() {
        val options = settings.state.value
        val keepControl = (options.autoDownload && options.autoKind == AutoDownloadKind.CAMERA_JPEG) || options.locationSync
        if (options.controlAddress.isNotBlank() && keepControl && !ble.state.value.dataReady) connectSavedControl()
    }

    override fun transferServiceStopped() {
        suspendedByService = standbyAllowed.value
        host.retry = null
        host.retire()
        disconnectControl()
    }

    fun restoreStandby(): Boolean {
        val options = settings.state.value
        if (state.value.manuallyDisconnected || !options.automaticEnabled || !canScanCameras(context) ||
            options.autoKind != AutoDownloadKind.CAMERA_JPEG || options.controlAddress.isEmpty() || options.transferAddress.isEmpty()) return false
        nikonImports.allowStandbyReconnect(true)
        nikonImports.recheckStandby()
        return true
    }

    override fun resumeAutomatic() {
        nikonImports.allowStandbyReconnect(true)
        restoreVisibleStandby()
    }

    override fun restoreVisibleStandby() {
        if (!host.foreground || host.changingSelection || state.value.manuallyDisconnected || !canScanCameras(context)) return
        if (suspendedByService) {
            suspendedByService = false
            nikonImports.allowStandbyReconnect(true)
        }
        val options = settings.state.value
        if (options.automaticEnabled && options.autoKind == AutoDownloadKind.CAMERA_JPEG &&
            options.controlAddress.isNotBlank() && options.transferAddress.isNotBlank() && standbyAllowed.value) {
            CameraService.start(context)
            nikonImports.recheckStandby()
        }
    }

    fun beginRegistration() {
        val attempt = host.active ?: return
        val session = wifiSession() ?: return
        if (host.changingSelection || manualRegistration?.isActive == true || session.link.make != CameraMake.NIKON) return
        manualRegistration = attempt.scope.launch {
            try {
                registerStation(null, session.link, attempt)
                attempt.locked {
                    mutableState.update { it.copy(message = "相机已确认主机登记，身份会在后续连接中复用") }
                    host.refresh()
                }
            } catch (stop: CancellationException) { throw stop }
            catch (error: Exception) {
                mutableState.update { if (it.generation == session.generation) it.copy(message = error.message) else it }
            }
        }
    }

    private suspend fun registerStation(endpoint: CameraEndpoint?, ptp: PtpLink, attempt: CameraSession) {
        val serial = cameraSerial(ptp.device.optString("serial"))
        if (endpoint != null) check(cameraSerialMatches(serial, identities.stationSerial(endpoint))) { "局域网机身与已登记的相机不同" }
        val code = host.requests.withLock {
            attempt.checkCurrent()
            ptp.nikon.registrationCode()
        }
        if (code.isEmpty() && endpoint != null && identities.registered(endpoint)) return
        check(code.isNotEmpty()) { "机身未提供配对码，请确认是否已登记或在相机上重新开始登记" }
        val stage = if (endpoint == null) state.value.stage else "等待核对尼康机身配对码"
        attempt.confirm(CameraPrompt.NIKON_STATION, code, stage, reject = disconnectByUser)
        host.requests.withLock {
            attempt.checkCurrent()
            ptp.nikon.confirmRegistration()
        }
        if (endpoint?.guid != null) attempt.locked { identities.register(endpoint, serial) }
    }

    override suspend fun location(owner: Any, selected: AppSettings, current: () -> Boolean): CameraLocationChannel? {
        val control = ble.locationSession()
        val wifi = wifiSession()
        return when {
            control != null && ble.state.value.connectedAddress == selected.controlAddress ->
                NikonBleLocationChannel(owner, reports, ble, control, current)
            wifi?.link?.make == CameraMake.NIKON && wifi.link.nikon.supportsLocation() &&
                (!wifi.link.nikon.station || selected.nikonStationLocation) ->
                NikonWifiLocationChannel(owner, reports, wifi, host.requests, ::wifiSession) {
                    current() && (!wifi.link.nikon.station || settings.state.value.nikonStationLocation)
                }
            else -> null
        }
    }
}
