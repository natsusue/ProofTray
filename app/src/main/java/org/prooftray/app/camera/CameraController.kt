package org.prooftray.app.camera

import android.app.Application
import android.content.Context
import android.net.Network
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.domain.SortOrder
import org.prooftray.app.domain.SavedCamera

/**
 * Facade over the camera stack. It owns the connection lifecycle (BLE control, camera Wi-Fi, PTP session) and hands
 * catalog reading, the import queue and location routing to [CameraCatalogBrowser], [CameraDownloadQueue] and [CameraLocationRouter].
 */
class CameraController private constructor(private val context: Application) {
    init { check(Application.getProcessName() == context.packageName + ":camera") { "相机会话只能由相机服务创建" } }
    private val browsingPreferences = context.getSharedPreferences("camera-browser", Context.MODE_PRIVATE)
    private val mutableState = MutableStateFlow(CameraState(
        paused = browsingPreferences.getBoolean("downloadPaused", false),
        manuallyDisconnected = browsingPreferences.getBoolean("disconnected", false),
        catalogBatchSize = CatalogBatchSize.fromPreference(browsingPreferences.all["batchSize"])
    ))
    val state = mutableState.asStateFlow()
    @Volatile private var catalogSort = SortOrder.NEWEST
    private val errors = CoroutineExceptionHandler { _, error ->
        Log.e("ProofTray.Camera", "controller failure", error)
        mutableState.update { it.copy(busy = false, connecting = false, message = error.message ?: "相机任务失败") }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + errors)
    private val identities = CameraIdentityStore(context)
    private val network = CameraNetwork(context, scope, identities)
    private val scanner = CameraBleScanner(context, scope, identities)
    internal val ble = NikonBle(context, scope, identities, scanner)
    private val sony = SonyControl(context, scanner::deviceForAddress) { ready, transfer, notifications ->
        mutableState.update { it.copy(sonyControlConnected = ready, sonyTransferReady = transfer, sonyNotificationsActive = notifications) }
    }
    internal val sonyLocationChanges = sony.locationChanges
    internal val nikonLocationRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val bleState = ble.state
    val endpoints = network.endpoints
    private val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val catalogChanged = changed.asSharedFlow()
    private val settings = AppSettingsRepository.get(context)
    private val sonyStandby = SonyBleStandby(context, scope, sony, settings.state, state, bleState, { issue ->
        mutableState.update { it.copy(standbyIssue = issue) }
    }) { found ->
        mutableState.update { it.copy(sonyNearby = found) }
    }
    private val bluetoothPairing: BluetoothPairingCoordinator by lazy {
        BluetoothPairingCoordinator(context, scope, ble, settings) {
            nikonImports.cancelActiveBluetooth()
            nikonImports.awaitBluetoothIdle()
        }
    }
    private val requests = Mutex()
    @Volatile private var link: PtpLink? = null
    @Volatile private var connectionGeneration = 0
    private var connectionJob: Job? = null
    private var sonySignals: Job? = null
    private var wifiPreferenceJob: Job? = null
    private data class WifiPlan(val connection: CameraConnection, val expectedSerial: String? = null,
                                val route: Network? = null, val sonyId: UUID? = null, val cameraId: String? = null,
                                val station: CameraEndpoint? = null, val sonySelectionOnce: Boolean = false,
                                val cameraSelection: Boolean = false)
    private data class WifiTarget(val plan: WifiPlan, val route: Network, val host: String, val description: SonyDescription?)
    private var promptAnswer: CompletableDeferred<Unit>? = null
    private var manualRegistration: Job? = null
    private var retryWifi: (() -> Unit)? = null
    private var repairingCameraId: String? = null
    @Volatile private var changingSelection = false
    private var manualBluetoothJob: Job? = null
    private var wmuJob: Job? = null
    private var identity = ""
    private val browser = CameraCatalogBrowser(context, scope, requests, ::browseSession, ::catalogProgress) { changed.emit(Unit) }
    private val remote get() = browser.photos
    internal val location = CameraLocationRouter(settings, state, sony, ble, requests, ::browseSession)
    private val downloads = CameraDownloadQueue(context, scope, mutableState, requests, object : DownloadSource {
        override val identity: String get() = this@CameraController.identity
        override fun photo(id: String) = remote[id]
        override fun remember(photo: RemotePhoto) { remote[photo.asset.id] = photo }
        override fun session() = browseSession()
        override fun active() = this@CameraController.active()
        override fun isLive(link: PtpLink) = this@CameraController.link === link && link.connected
    }) { changed.emit(Unit) }
    private val visibility = MutableStateFlow(false)
    private val automation = CameraAutomation(context, scope, settings, TransferHost())
    private val nikonImports = automation.bluetooth
    val autoState = automation.state
    internal val sonyStandbyAllowed = sony.standbyAllowed.asStateFlow()
    internal val nikonStandbyAllowed = nikonImports.standbyEnabled
    private var suspendedByService = false

    private inner class TransferHost : AutomaticTransferHost {
        override val camera = state
        override val visible = visibility.asStateFlow()
        override fun selectionBatch(generation: Int, version: Int?) {
            mutableState.update { if (it.generation == generation) it.copy(sonyBatch = version) else it }
        }
        override fun finishSelection(generation: Int, message: String?) {
            mutableState.update { state ->
                if (state.generation != generation) state else state.copy(sonySelectionOnce = false, message = message ?: state.message)
            }
        }
        override val ble = this@CameraController.ble
        override fun wifiSession() = browseSession()
        override fun clientIdentity(): ByteArray = identities.bleIdentity() ?: error("请先完成本应用的 BLE 配对")
        override suspend fun handles(session: CameraBrowseSession, changes: SonyCatalogChanges?): CameraObjectSnapshot {
            suspend fun <T> request(read: (PtpLink) -> T): T = requests.withLock {
                check(browseSession()?.generation == session.generation) { "相机会话已变化" }
                read(session.link)
            }
            val storages = request { it.storageIds() }.sorted()
            if (changes != null) {
                return changes.snapshot(storages.map(Long::toInt), session.link.catalogRevision) { slot, time, count, local ->
                    request { it.sonyChangePage(slot, time, count, local) }
                }
            }
            val handles = mutableSetOf<Long>()
            for (storage in storages) handles.addAll(request { it.objectHandles(storage) }.asList())
            return CameraObjectSnapshot(handles, "${session.link.catalogRevision}:${storages.joinToString(",")}")
        }
        override suspend fun photo(session: CameraBrowseSession, handle: Long): RemotePhoto? = requests.withLock {
            check(browseSession()?.generation == session.generation) { "相机会话已变化" }
            cameraPhoto(session.link.objectInfo(handle), handle, session) { null }
        }
        override suspend fun enqueueWifi(session: CameraBrowseSession, photos: List<RemotePhoto>, variant: DownloadVariant) =
            downloads.enqueue(photos, variant, automaticSession = session)
        override suspend fun receiveSelection(session: CameraBrowseSession, photo: RemotePhoto, variant: DownloadVariant,
            selection: SonySelectionSession, signal: SonySelectionSignal) = downloads.receiveSelection(session, photo, variant, selection, signal)
        override suspend fun receiveBluetooth(photo: RemotePhoto, variant: DownloadVariant, receive: () -> NikonReceivedImage) =
            downloads.receiveBluetooth(photo, variant, receive)
        override fun announceImports(count: Int, photoId: String, automatic: Boolean) = downloads.announceImports(count, photoId, automatic)
        override suspend fun reconnectBluetooth(camera: BleCamera, cameraId: String) {
            currentCoroutineContext().ensureActive()
            val job = synchronized(this@CameraController) {
                val target = settings.state.value.selectedCamera
                if (target == null || target.id != cameraId || !nikonImports.canReconnectAutomatically() ||
                    !matchesCameraName(camera.name, setOf(target.name))) {
                    throw CancellationException("相机或连接意图已变化")
                }
                check(scanner.pairedDevices().any { it.classic && it.address == settings.state.value.transferAddress }) {
                    "系统配对已移除，请在前台重新配对相机"
                }
                CameraService.start(context)
                bluetoothPairing.connect(camera, target, initializePairing = false)
            }
            job.join()
        }
    }

    init {
        scope.launch {
            bleState.map { it.adapterEnabled }.distinctUntilChanged().collect { enabled -> if (!enabled) sony.close() }
        }
        scope.launch {
            state.map { it.sonyTransferReady }.distinctUntilChanged().collect { ready ->
                val options = settings.state.value
                if (ready && options.sonyTransferNotifications && state.value.matchesSelection(options.selectedCamera)) {
                    browseSession()?.link?.sonyTransferNotified()
                }
            }
        }
    }

    @Volatile private var foreground = false
    private var backgroundRelease: Job? = null
    private data class WifiLease(val target: WifiTarget, val owner: WifiRecoveryOwner, val networkId: WifiRouteId?)
    private var lease: WifiLease? = null

    @Synchronized internal fun setAppVisible(visible: Boolean) {
        if (visible == foreground) return
        foreground = visible
        visibility.value = visible
        sonyStandby.setVisible(visible)
        backgroundRelease?.cancel()
        if (visible) {
            if (state.value.standbyIssue != null) sonyStandby.resume()
            browseSession()?.link?.refreshCatalog(user = true)
            downloads.wake()
        } else scheduleBackgroundRelease()
    }

    private fun scheduleBackgroundRelease() {
        val generation = connectionGeneration
        backgroundRelease?.cancel()
        backgroundRelease = scope.launch {
            // A permission sheet or activity recreation can temporarily hide the UI during network acquisition.
            delay(1000)
            synchronized(this@CameraController) {
                if (foreground || connectionGeneration != generation) return@synchronized
                val camera = state.value
                if ((!camera.connected && !camera.recovering) || settings.state.value.keepWifiInBackground(camera.connectionMake, camera.wifiMode)) {
                    return@synchronized
                }
                if (camera.recovering) stopRecovery("后台已停止连接恢复")
                else endConnection(all = false, onBackground = true)
            }
        }
    }

    private fun stopRecovery(message: String) {
        if (!state.value.recovering) return
        disconnectWifi()
        releaseWifiPreference()
        mutableState.update { it.copy(stage = message, message = "断点已保留，重新连接同一台相机后复核") }
    }

    private fun mayReconnect(previous: CameraState, active: WifiLease, error: Throwable): Boolean =
        !changingSelection && active.owner.allows(previous, settings.state.value, foreground, SystemClock.elapsedRealtime(), error)

    private suspend fun recoverTarget(active: WifiLease, generation: Int, progress: (ConnectionPhase, String) -> Unit): WifiTarget {
        val target = active.target
        delay(1000)
        fun checkOwner() {
            ensureGeneration(generation)
            val camera = state.value
            val options = settings.state.value
            if (camera.paused || camera.manuallyDisconnected || changingSelection || options.selectedCameraId != active.owner.selectedId ||
                (!foreground && !options.keepWifiInBackground(camera.connectionMake, camera.wifiMode))) {
                throw CancellationException("已停止自动重连")
            }
        }
        checkOwner()
        if (network.retaining(target.route)) return target
        synchronized(this) { checkOwner(); network.release() }
        val networkId = active.networkId ?: throw IOException("无法确认原 Wi-Fi，请在前台重新连接相机")
        progress(ConnectionPhase.PHONE_WIFI, "等待原 Wi-Fi 恢复，断点已保留")
        val route = network.awaitReturn(networkId)
        currentCoroutineContext().ensureActive()
        checkOwner()
        // A fixed route bypasses Android's consent request. Never switch topology during recovery.
        return resolveWifi(target.plan.copy(route = route), generation, progress, recovering = true)
    }

    @Synchronized
    fun connect(config: CameraConnection) {
        if (changingSelection || state.value.connecting) return
        retryWifi = { connect(config) }
        val selected = settings.state.value
        val station = if (config.mode == CameraMode.STA) endpoints.value.singleOrNull {
            (config.make == CameraMake.OTHER || it.make == config.make) && it.host == config.host.trim() && it.port == config.port
        } else null
        val make = config.make.takeUnless { it == CameraMake.OTHER } ?: station?.make ?: selected.selectedCamera?.make ?: CameraMake.OTHER
        val target = config.copy(make = make)
        if (target.needsSonyControl(selected.sonySelected)) {
            startWifiConnection(ConnectionPhase.BLUETOOTH, make) {
                WifiPlan(sony.transfer(selected.sonyAddress).connection(target), station = station)
            }
        } else {
            startWifiConnection(ConnectionPhase.PHONE_WIFI, make) {
                val serial = station?.takeIf { it.make == CameraMake.NIKON }?.let(identities::stationSerial)
                WifiPlan(target, serial, station = station)
            }
        }
    }

    @Synchronized fun retryConnection() {
        val target = state.value.pairingTarget
        if (target == null) retryWifi?.invoke()
        else if (repairingCameraId != null && repairingCameraId == settings.state.value.selectedCameraId) repairSelectedCamera()
        else connectBle(target)
    }

    private fun ensureGeneration(generation: Int) {
        if (generation != connectionGeneration) throw CancellationException("连接操作已取消")
    }

    @Synchronized
    private fun startWifiConnection(
        initialPhase: ConnectionPhase, make: CameraMake = settings.state.value.selectedCamera?.make ?: CameraMake.OTHER,
        recovery: WifiLease? = null, prepare: suspend ((ConnectionPhase, String) -> Unit) -> WifiPlan
    ) {
        if (recovery == null) {
            CameraService.start(context)
            preferWifi()
            disconnectWifi()
            clearManualDisconnect()
        }
        val generation = connectionGeneration
        lease = recovery
        mutableState.update { it.copy(connecting = true, busy = true, connectionPhase = initialPhase, manuallyDisconnected = false,
            protocolDiagnostic = if (recovery != null) it.protocolDiagnostic else null, connectionMake = make, connectionTrail = listOf(initialPhase),
            recovering = recovery != null, wifiMode = recovery?.target?.plan?.connection?.mode,
            bluetoothAssisted = initialPhase == ConnectionPhase.BLUETOOTH,
            stage = if (recovery != null) "正在恢复同一机身的传图会话" else "正在准备相机连接", message = null) }
        sony.standbyAllowed.value = true
        if (recovery == null && settings.state.value.sonyTransferNotifications) restoreVisibleStandby()
        connectionJob = scope.launch {
            val failed: (Throwable) -> Unit = { error -> scope.launch { wifiFailed(generation, error) } }
            var session: PtpLink? = null
            var deadline: Job? = null
            fun progress(phase: ConnectionPhase, message: String) {
                synchronized(this@CameraController) {
                    ensureGeneration(generation)
                    mutableState.update { it.copy(connectionPhase = phase, connectionTrail = it.connectionTrail - phase + phase, stage = message) }
                }
            }
            try {
                nikonImports.awaitBluetoothIdle()
                val initial = prepare(::progress)
                currentCoroutineContext().ensureActive()
                val config = initial.connection
                if (recovery == null && config.mode == CameraMode.AP && !config.sonyCamera && config.ssid.isNotEmpty()) {
                    // The hotspot request includes the socket handshake and OpenSession, even during a blocking read.
                    deadline = scope.launch {
                        delay(180_000)
                        synchronized(this@CameraController) {
                            if (generation == connectionGeneration && state.value.connecting) {
                                wifiFailed(generation, PtpTimeout("等待机身热点和传图会话超时"))
                            }
                        }
                    }
                }
                val target = if (recovery == null) resolveWifi(initial, generation, ::progress)
                    else recoverTarget(recovery, generation, ::progress)
                val plan = target.plan
                val connection = plan.connection
                progress(ConnectionPhase.PTP, "Wi-Fi 已就绪，正在建立相机传图会话")
                val cameraAp = connection.sonyCamera && plan.cameraId != null && connection.mode == CameraMode.AP && connection.ssid.isNotEmpty()
                val ptp = PtpLink(target.route, target.host, connection.port, failed, connection.sonyAccess, connection.make,
                    connection.mode, target.description, ownsSonyHotspot = cameraAp, initialSelection = plan.cameraSelection) { detail ->
                    mutableState.update { if (it.generation == generation) it.copy(protocolDiagnostic = detail) else it }
                }
                session = ptp
                ptp.transferGate.wakeDownloads = downloads::wake
                val options = settings.state.value
                ptp.captureObjectEvents = !options.sonySelected && options.automaticEnabled
                ptp.nikonRequest = { instruction -> handleNikonRequest(ptp, generation, instruction) }
                synchronized(this@CameraController) {
                    ensureGeneration(generation)
                    link = ptp
                }
                requests.withLock { ptp.connect(identities.initiator(connection)) }
                currentCoroutineContext().ensureActive()
                plan.station?.takeIf { it.registration }?.let { registerStation(it, ptp, generation) }
                browser.resetSession()
                if (plan.cameraSelection && recovery == null) ptp.sonyTransferNotified()
                wifiReady(generation, target, ptp, recovery)
                downloads.wake()
                // The camera owns the directory during a push. Only pull sessions start the date browser at connection time.
                val awaitingPush = plan.cameraSelection || (settings.state.value.sonyTransferNotifications && state.value.sonyTransferReady) ||
                    (ptp.virtualSelection && ptp.sonySignals.value.state == SonySelectionState.START)
                if (ptp.make != CameraMake.SONY || (!plan.sonySelectionOnce && !awaitingPush)) {
                    browser.refresh(state.value.catalogBatchSize, catalogSort.catalogDirection())
                }
            } catch (error: Exception) {
                session?.close()
                wifiFailed(generation, error)
                if (error is CancellationException) throw error
            } finally { deadline?.cancel() }
        }
    }

    private fun handleNikonRequest(session: PtpLink, generation: Int, instruction: NikonInstruction) {
        scope.launch {
            requests.withLock {
                val active = browseSession() ?: return@withLock
                val selected = settings.state.value
                if (active.link !== session || active.generation != generation || selected.sonySelected ||
                    !state.value.matchesSelection(selected.selectedCamera)) return@withLock
                when (instruction) {
                    NikonInstruction.UPDATE_TIME -> if (selected.requestedTimeSync) {
                        try { session.updateRequestedTime(ble.currentTime()) }
                        catch (error: Exception) { Log.i("ProofTray.Camera", "Nikon clock update unavailable", error) }
                    }
                    NikonInstruction.CURRENT_LOCATION, NikonInstruction.NEW_LOCATION -> {
                        if (selected.locationSync && (!session.nikonStation || selected.nikonStationLocation)) nikonLocationRequests.tryEmit(Unit)
                    }
                    else -> Unit
                }
            }
        }
    }

    private suspend fun resolveWifi(initial: WifiPlan, generation: Int, progress: (ConnectionPhase, String) -> Unit,
        recovering: Boolean = false): WifiTarget {
        var plan = initial
        while (true) {
            val config = plan.connection
            progress(ConnectionPhase.PHONE_WIFI, if (config.ssid.isNotEmpty()) "正在连接热点，出现系统提示时请确认" else "正在检查手机 Wi-Fi")
            val binding = synchronized(this) {
                ensureGeneration(generation)
                network.bind(config, plan.route) { owner, error ->
                    scope.launch {
                        synchronized(this@CameraController) {
                            if (network.owns(owner)) wifiFailed(connectionGeneration, error)
                        }
                    }
                }
            }
            val route = binding.awaitRoute()
            network.awaitAddress(route)
            val found = if (config.sonyCamera && plan.cameraId != null && config.host.isBlank()) {
                progress(ConnectionPhase.PHONE_WIFI, "正在 Wi-Fi 网络上确认索尼机身和传图能力")
                try { network.findSony(route, plan.sonyId) }
                catch (failure: IOException) {
                    currentCoroutineContext().ensureActive()
                    val camera = settings.state.value.selectedCamera
                    if (recovering || plan.route == null || camera == null || camera.id != plan.cameraId) throw failure
                    synchronized(this) {
                        ensureGeneration(generation)
                        network.release()
                    }
                    confirmConnection(generation, CameraPrompt.SONY_HOTSPOT, "")
                    progress(ConnectionPhase.CAMERA_WIFI, "局域网未找到机身，正在切换到索尼热点")
                    val control = sony.transfer(camera.controlAddress, cameraSelection = plan.cameraSelection)
                    plan = plan.copy(connection = control.connection(), route = null, station = null, sonyId = null)
                    continue
                }
            } else plan.station?.let { endpoint ->
                endpoint.sonyId?.let { SonyLanCamera(it, endpoint.name, endpoint.host, endpoint.description) }
            }
            val description = found?.readCapabilities(route)
            description?.checkImport(config.sonyAccess)
            val host = found?.host ?: config.host.trim().ifEmpty {
                check(config.mode == CameraMode.AP) { "STA 模式请填相机 IP，或从发现列表选择相机" }
                network.hotspotAddress(route, preferDhcp = !config.sonyCamera)
            }
            if (config.sonyCamera) network.bindSony(binding, route)
            return WifiTarget(plan.copy(sonyId = plan.sonyId ?: found?.id), route, host, description)
        }
    }

    /** Replies name one dialog, even if the same type of confirmation reappears during this session. */
    private suspend fun confirmConnection(generation: Int, kind: CameraPrompt, target: String) {
        val caller = currentCoroutineContext()
        val answer = CompletableDeferred<Unit>()
        val prompt = CameraConfirmation(kind, target)
        synchronized(this) {
            caller.ensureActive()
            ensureGeneration(generation)
            if (kind == CameraPrompt.SONY_HOTSPOT && browsingPreferences.getBoolean("skipSonyHotspotNotice", false)) return
            val camera = state.value
            val manual = kind == CameraPrompt.NIKON_STATION && camera.connected && !camera.connecting
            check(promptAnswer == null && (manual || camera.connecting)) { "当前连接已结束或正在等待确认" }
            val stage = when (kind) {
                CameraPrompt.NIKON_STATION -> if (manual) camera.stage else "等待核对尼康机身配对码"
                CameraPrompt.SONY_HOTSPOT -> "等待确认切换到机身热点"
                else -> "等待确认相机配对"
            }
            promptAnswer = answer
            mutableState.update { it.copy(prompt = prompt, stage = stage) }
        }
        try { answer.await() }
        finally {
            synchronized(this) {
                if (answer === promptAnswer) {
                    promptAnswer = null
                    mutableState.update { it.copy(prompt = null) }
                }
            }
        }
        caller.ensureActive()
        ensureGeneration(generation)
    }

    @Synchronized fun answerCameraPrompt(id: String, allow: Boolean, remember: Boolean) {
        val prompt = state.value.prompt?.takeIf { it.id == id } ?: return
        val pending = promptAnswer?.takeIf { it.isActive } ?: return
        if (!allow) {
            when (prompt.kind) {
                CameraPrompt.NIKON_STATION -> endConnection(all = true)
                CameraPrompt.SONY_HOTSPOT -> pending.cancel(CancellationException("已取消热点连接"))
                else -> disconnectNow()
            }
        } else if (pending.complete(Unit) && remember && prompt.kind == CameraPrompt.SONY_HOTSPOT) {
            browsingPreferences.edit().putBoolean("skipSonyHotspotNotice", true).apply()
        }
    }

    @Synchronized
    private fun wifiReady(generation: Int, target: WifiTarget, session: PtpLink, recovery: WifiLease?) {
        val plan = target.plan
        ensureGeneration(generation)
        check(session === link && session.connected) { "连接已取消或会话已结束" }
        val device = session.device
        val serial = cameraSerial(device.optString("serial"))
        check(cameraSerialMatches(serial, plan.expectedSerial)) { "Wi-Fi 相机与已连接的蓝牙相机不一致，已停止连接" }
        val cameraIdentity = serial?.let { "${device.optString("model")}:$it" } ?: plan.connection.sonyAccess?.cameraKey
            ?: plan.sonyId?.let { "sony:$it" } ?: "session:${UUID.randomUUID()}"
        val saved = settings.state.value
        if (recovery != null) {
            check(cameraIdentity == recovery.owner.sourceId && saved.selectedCameraId == recovery.owner.selectedId) {
                "恢复连接时机身身份发生变化，未继续传输"
            }
            if (state.value.paused || state.value.manuallyDisconnected) throw CancellationException("用户已暂停恢复")
        }
        val activeId = plan.cameraId ?: saved.cameras.singleOrNull {
            it.make == session.make && it.wifiSourceId == cameraIdentity && !cameraIdentity.startsWith("session:")
        }?.id
        if (activeId != null) {
            val expected = saved.cameras.firstOrNull { it.id == activeId }
            check(expected != null && expected.make == session.make && cameraSerialMatches(serial, cameraSerial(expected.serial))) {
                "Wi-Fi 相机与所选机身不一致，请核对后重试"
            }
            settings.markConnected(activeId, serial, cameraIdentity)
        }
        identity = cameraIdentity
        val routeId = network.routeId(target.route) ?: plan.connection.ssid.takeIf { it.isNotBlank() }?.let {
            WifiRouteId(it, plan.connection.bssid)
        }
        val persistent = target.copy(plan = plan.copy(sonySelectionOnce = false, cameraSelection = false))
        val owner = WifiRecoveryOwner(cameraIdentity, saved.selectedCameraId, SystemClock.elapsedRealtime(), recovery != null,
            plan.station?.registration == true)
        lease = WifiLease(persistent, owner, routeId)
        mutableState.update { it.copy(connected = true, connecting = false, busy = false, connectionPhase = ConnectionPhase.READY,
            cameraName = device.optString("model"), connectionMake = session.make, make = session.make, stage = "已连接，可导入原片",
            recovering = false, wifiMode = plan.connection.mode, nikonWmu = session.nikonWmu,
            sourceId = identity, activeCameraId = activeId, generation = generation, indexed = 0, total = 0, hasMore = false,
            catalogIds = emptySet(), protocolDiagnostic = null, message = null, sonySelectionOnce = plan.sonySelectionOnce) }
        if (session.make == CameraMake.SONY) sonySignals = scope.launch {
            session.sonySignals.collect { signal ->
                mutableState.update {
                    if (!it.connected || it.generation != generation) it
                    else it.copy(sonyPtpReady = signal.state == SonySelectionState.START)
                }
                if (signal.state != SonySelectionState.START) downloads.wake()
            }
        }
        if (!foreground) scheduleBackgroundRelease()
        Log.i("ProofTray.Camera", "connect stage=ready; model=${device.optString("model")}; firmware=${device.optString("version")}")
    }

    @Synchronized
    private fun wifiFailed(generation: Int, error: Throwable) {
        if (generation != connectionGeneration || state.value.connectionPhase == ConnectionPhase.DISCONNECTING) return
        if (error is CancellationException) {
            disconnectWifi()
            releaseWifiPreference()
            return
        }
        val previous = state.value
        val lost = error is CameraNetworkLost
        val details = previous.connectionDetails(link?.trace, error.javaClass.simpleName)
        Log.w("ProofTray.Camera", details)
        val message = if (previous.connected && !lost && error !is PtpResponseException) "相机传图会话已中断，请重新连接后重试"
            else error.message ?: "连接失败"
        val recovery = lease?.takeIf { mayReconnect(previous, it, error) }?.let {
            // A one-shot import belongs to the interrupted request, never to the lifetime of the Wi-Fi route.
            it.copy(target = it.target.copy(plan = it.target.plan.copy(sonySelectionOnce = previous.sonySelectionOnce)))
        }
        val retain = recovery != null && !lost && network.retaining(recovery.target.route)
        disconnectWifi(message, keepNetwork = retain)
        mutableState.update {
            val trail = if (lost) it.connectionTrail - ConnectionPhase.PHONE_WIFI + ConnectionPhase.PHONE_WIFI else it.connectionTrail
            val diagnostic = when {
                lost -> "Android Wi-Fi · 本次连接的网络已丢失"
                error is SonyBluetoothFailure -> error.diagnostic
                error is PtpTimeout -> error.message
                previous.connected -> previous.protocolDiagnostic ?: "PTP/IP · ${error.javaClass.simpleName}"
                else -> previous.protocolDiagnostic
            }
            it.copy(connectionTrail = trail, protocolDiagnostic = diagnostic,
                lastDisconnect = if (previous.recovering) previous.lastDisconnect ?: details else details,
                stage = if (previous.connected) "连接已断开" else "失败步骤 · ${previous.stage}")
        }
        if (recovery != null && (retain || recovery.networkId != null)) {
            startWifiConnection(ConnectionPhase.PHONE_WIFI, previous.make, recovery) { recovery.target.plan }
        } else releaseWifiPreference()
    }

    @Synchronized
    fun disconnect() {
        if (!changingSelection) disconnectNow()
    }

    private fun disconnectNow() {
        retryWifi = null
        releaseWifiPreference()
        disconnectWifi()
        disconnectControl()
    }

    @Synchronized
    private fun disconnectWifi(reason: String? = null, keepNetwork: Boolean = false) {
        val previous = state.value
        lease = null
        sonySignals?.cancel()
        sonySignals = null
        wmuJob?.cancel()
        wmuJob = null
        backgroundRelease?.cancel()
        connectionGeneration++
        manualRegistration?.cancel()
        manualRegistration = null
        promptAnswer?.cancel()
        promptAnswer = null
        connectionJob?.cancel()
        if (state.value.connecting) when (state.value.pairingTarget?.make) {
            CameraMake.NIKON -> { bluetoothPairing.cancel(); ble.disconnect() }
            CameraMake.SONY -> sony.close()
            else -> Unit
        }
        browser.stop()
        link?.close()
        link = null
        if (!keepNetwork) network.release()
        network.stopDiscovery()
        mutableState.update { it.disconnected(connectionGeneration, reason) }
        if (previous.connected) downloads.sessionEnded(previous.sourceId, previous.generation)
    }

    private fun clearManualDisconnect() {
        browsingPreferences.edit().putBoolean("disconnected", false).apply()
        mutableState.update { it.copy(manuallyDisconnected = false) }
    }

    @Synchronized
    fun scanBle() {
        if (changingSelection) return
        clearManualDisconnect()
        CameraService.start(context)
        nikonImports.cancelActiveBluetooth()
        scanner.scan(includeSony = true)
    }

    @Synchronized
    fun stopBleScan() {
        scanner.stopScan()
        ble.connectionMessage(if (ble.state.value.authenticated) "已停止搜索，蓝牙控制仍连接" else "已停止搜索")
    }

    @Synchronized
    fun connectBle(camera: BleCamera) {
        if (changingSelection) return
        val saved = settings.state.value
        val exact = saved.cameras.firstOrNull { it.make == camera.make &&
            (if (camera.classic) it.transferAddress else it.controlAddress).equals(camera.address, true) }
            ?: saved.selectedCamera?.takeIf { camera.classic && it.make == CameraMake.NIKON }
        val registered = exact == null && camera.make == CameraMake.NIKON && !camera.classic && scanner.registeredAdvertisement(camera)
        val candidates = if (registered) saved.cameras.filter {
            it.hasScanRegistration && it.make == camera.make && matchesCameraName(camera.name, setOf(it.name))
        } else emptyList()
        if (candidates.size > 1 || candidates.singleOrNull()?.serial?.isBlank() == true) {
            mutableState.update { it.copy(message = "发现已登记的同名机身，请从「我的相机」选择目标并连接") }
            return
        }
        val known = exact ?: candidates.singleOrNull()
        if (known != null && known.hasScanRegistration && known.id != saved.selectedCameraId) {
            selectCamera(known.id)
            return
        }
        connectBle(camera, known, repair = false)
    }

    @Synchronized
    fun repairSelectedCamera() {
        val target = settings.state.value.selectedCamera ?: return
        if (!canChangeCamera()) return
        if (state.value.connected || state.value.connecting) {
            mutableState.update { it.copy(message = "请先断开当前连接，再重新配对这台相机") }
            return
        }
        if (target.controlAddress.isBlank()) {
            mutableState.update { it.copy(message = "请先搜索并选择这台相机的蓝牙控制设备") }
            return
        }
        connectBle(BleCamera(target.controlAddress, target.name, make = target.make), target, repair = true)
    }

    private fun connectBle(camera: BleCamera, known: SavedCamera?, repair: Boolean) {
        clearManualDisconnect()
        CameraService.start(context)
        disconnect()
        val generation = connectionGeneration
        repairingCameraId = known?.id.takeIf { repair }
        val pairingSony = camera.make == CameraMake.SONY
        mutableState.update { it.copy(connecting = true, busy = true, connectionPhase = ConnectionPhase.BLUETOOTH,
            connectionTrail = listOf(ConnectionPhase.BLUETOOTH), connectionMake = camera.make,
            pairingTarget = camera, stage = "正在准备蓝牙配对", message = null, protocolDiagnostic = null) }
        connectionJob = scope.launch {
            try {
                nikonImports.awaitBluetoothIdle()
                val sonyModel = if (pairingSony) {
                    sony.pair(camera, restoreOnly = known != null && !repair) { stage ->
                        synchronized(this@CameraController) {
                            ensureGeneration(generation)
                            mutableState.update { it.copy(stage = stage) }
                        }
                    }
                } else {
                    val pairing = synchronized(this@CameraController) {
                        ensureGeneration(generation)
                        val initialize = repair || known?.hasScanRegistration != true || camera.classic
                        val confirm: (suspend (CameraPrompt, String) -> Unit)? = if (repair) {
                            { prompt, target -> confirmConnection(generation, prompt, target) }
                        } else null
                        bluetoothPairing.connect(camera, known, rediscover = repair, initializePairing = initialize, confirmRepair = confirm)
                    }
                    pairing.await()
                    val control = ble.state.value
                    check(control.dataReady) { control.message }
                    null
                }
                currentCoroutineContext().ensureActive()
                synchronized(this@CameraController) {
                    if (generation != connectionGeneration) return@launch
                    if (sonyModel != null) {
                        val name = camera.name.takeUnless { it.isBlank() || it == "Sony α" } ?: sonyModel
                        settings.savePairedCamera(CameraMake.SONY, name, camera.address, knownId = known?.id)
                    } else nikonImports.allowStandbyReconnect(true)
                    sony.standbyAllowed.value = true
                    mutableState.update { it.copy(connecting = false, busy = false, connectionPhase = ConnectionPhase.IDLE,
                        pairingTarget = null, stage = "相机已配对，蓝牙控制已连接", message = null) }
                    restoreVisibleStandby()
                }
            } catch (error: Exception) {
                // A retired BLE client may cancel its own operation while this foreground request is still active.
                currentCoroutineContext().ensureActive()
                synchronized(this@CameraController) {
                    if (generation != connectionGeneration) return@launch
                    if (pairingSony) sony.close()
                    val bluetooth = error as? SonyBluetoothFailure
                    val message = error.message ?: "蓝牙配对未完成，请查看机身提示"
                    val detail = bluetooth?.diagnostic ?: if (pairingSony) message else ble.state.value.message
                    Log.w("ProofTray.Bluetooth", "${camera.make} pairing failed during ${state.value.stage}. $detail", error)
                    mutableState.update { it.copy(connecting = false, busy = false, connectionPhase = ConnectionPhase.FAILED,
                        message = if (bluetooth?.gattStatus == 0x9d) "$message 请在机身打开「智能手机连接」后重试。" else message,
                        protocolDiagnostic = bluetooth?.diagnostic) }
                }
            }
        }
    }

    @Synchronized
    fun discoverClassic() {
        if (changingSelection) return
        if (settings.state.value.sonySelected) return
        clearManualDisconnect()
        nikonImports.allowStandbyReconnect(true)
        val saved = settings.state.value
        if (saved.controlAddress.isBlank()) {
            ble.pairingStatus("请先搜索并选择相机的 BLE 控制设备", false, false)
            return
        }
        CameraService.start(context)
        releaseStaleWifiPreference()
        val known = saved.selectedCamera ?: return
        bluetoothPairing.connect(BleCamera(saved.controlAddress, saved.controlName), known, rediscover = true, initializePairing = true)
    }

    @Synchronized
    fun wakeWifi(receiveSelection: Boolean = false) {
        if (changingSelection || state.value.connecting) return
        val selected = settings.state.value
        if (receiveSelection && (!selected.sonySelected || receiveSonyInSession())) return
        retryWifi = { wakeWifi(receiveSelection) }
        if (selected.sonySelected) {
            val camera = checkNotNull(selected.selectedCamera)
            startWifiConnection(ConnectionPhase.BLUETOOTH) { progress ->
                prepareSonyWifi(camera, progress, receiveSelection).copy(cameraSelection = receiveSelection,
                    sonySelectionOnce = receiveSelection && !selected.sonyTransferNotifications)
            }
            return
        }
        nikonImports.allowStandbyReconnect(true)
        startWifiConnection(ConnectionPhase.BLUETOOTH) { progress ->
            progress(ConnectionPhase.BLUETOOTH, "正在连接已保存的相机")
            val control = awaitSavedControl("请先搜索并配对相机，再连接相机 Wi-Fi")
            progress(ConnectionPhase.CAMERA_WIFI, "蓝牙已就绪，正在读取相机热点配置")
            val serial = cameraSerial(control.serialNumber)
            val wifi = ble.startCameraHotspot { settings ->
                network.checkApSecurity(settings.security)
                progress(ConnectionPhase.CAMERA_WIFI, "正在通过蓝牙开启机身 Wi-Fi 热点")
            }
            if (needsBluetoothHandoff(control.modelNumber)) {
                ble.disconnectForHandoff(control.connectedAddress)
                ble.connectionMessage("正在切换到相机 Wi-Fi")
            }
            val config = CameraConnection(ssid = wifi.ssid, password = wifi.password, security = wifi.security, make = CameraMake.NIKON)
            WifiPlan(config, serial, cameraId = selected.selectedCameraId)
        }
    }

    private suspend fun prepareSonyWifi(camera: SavedCamera, progress: (ConnectionPhase, String) -> Unit, receiveSelection: Boolean): WifiPlan {
        progress(ConnectionPhase.BLUETOOTH, "正在核对索尼机身的网络设置")
        val control = sony.transfer(camera.controlAddress, cameraSelection = receiveSelection)
        val ssid = control.networkSsid()
        val route = ssid?.let { network.matchingSonyWifi(it, null, sharedLan = true) }
        if (route != null) {
            progress(ConnectionPhase.BLUETOOTH, "正在请求机身允许通过局域网连接")
            val id = control.prepareLan()
            if (id != null) {
                val config = control.connection(CameraConnection(mode = CameraMode.STA))
                return WifiPlan(config, route = route, sonyId = id, cameraId = camera.id)
            }
            confirmConnection(connectionGeneration, CameraPrompt.SONY_HOTSPOT, "")
        }
        progress(ConnectionPhase.CAMERA_WIFI, "正在通过蓝牙开启索尼 Wi-Fi")
        return WifiPlan(control.connection(), cameraId = camera.id)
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
            synchronized(this) {
                caller.ensureActive()
                check(settings.state.value.selectedCameraId == saved.selectedCameraId) { "所选相机已更换" }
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

    @Synchronized
    fun selectCamera(id: String) {
        val saved = settings.state.value
        if (saved.cameras.none { it.id == id }) return
        val current = state.value
        if (saved.selectedCameraId == id && current.pairingTarget == null && (!current.connected || current.activeCameraId == id)) return
        changeSelection { settings.selectCamera(id) }
    }

    @Synchronized
    fun removeCamera(id: String) {
        val saved = settings.state.value
        if (saved.cameras.none { it.id == id } || changingSelection) return
        if (saved.selectedCameraId == id || state.value.activeCameraId == id) changeSelection { settings.removeCamera(id) }
        else if (state.value.pairingTarget == null && !bleState.value.pairingInProgress) settings.removeCamera(id)
        else mutableState.update { it.copy(message = "请等待当前蓝牙操作结束后再移除设备") }
    }

    private fun canChangeCamera(): Boolean {
        if (changingSelection || state.value.connectionPhase == ConnectionPhase.DISCONNECTING) return false
        if (autoState.value.transferring || state.value.tasks.any { it.status == DownloadStatus.RUNNING }) {
            mutableState.update { it.copy(message = "请先完成或停止当前传图") }
            return false
        }
        return true
    }

    private fun changeSelection(change: () -> Unit) {
        if (!canChangeCamera()) return
        changingSelection = true
        endConnection(all = true) {
            mutableState.update { it.copy(connecting = true, busy = true, connectionPhase = ConnectionPhase.DISCONNECTING, stage = "正在切换相机") }
            scope.launch {
                try {
                    manualBluetoothJob?.join()
                    bluetoothPairing.awaitCurrent()
                    nikonImports.awaitBluetoothIdle()
                    runCatching { location.finishSelection() }
                    synchronized(this@CameraController) {
                        sony.close()
                        ble.clearDeviceState()
                        nikonImports.clearDeviceState()
                        repairingCameraId = null
                        change()
                    }
                } finally {
                    synchronized(this@CameraController) {
                        changingSelection = false
                        val selected = settings.state.value.selectedCameraId != null
                        mutableState.update { it.disconnected(connectionGeneration).copy(cameraName = "", manuallyDisconnected = selected) }
                    }
                }
            }
        }
    }

    @Synchronized fun receiveSonyInSession(): Boolean {
        val session = browseSession() ?: return false
        if (session.link.make != CameraMake.SONY || changingSelection ||
            !state.value.matchesSelection(settings.state.value.selectedCamera)) return true
        session.link.sonyTransferNotified()
        if (!settings.state.value.sonyTransferNotifications) mutableState.update { it.copy(sonySelectionOnce = true) }
        return true
    }

    fun cancelSonyBatch(generation: Int, version: Int) {
        scope.launch {
            val session = browseSession() ?: return@launch
            if (session.generation != generation || state.value.sonyBatch != version) return@launch
            try { session.link.cancelSonySelection(version) }
            catch (error: IOException) {
                mutableState.update { if (it.generation != generation) it else it.copy(message = "已停止本机接收，机身未确认取消") }
            }
        }
    }

    fun disconnectWifiSession() = endConnection(all = false)
    fun disconnectByUser() = endConnection(all = true)

    @Synchronized private fun endConnection(all: Boolean, onBackground: Boolean = false, afterDisconnect: (() -> Unit)? = null) {
        if (state.value.connectionPhase == ConnectionPhase.DISCONNECTING) return
        manualRegistration?.cancel()
        if (all) {
            browsingPreferences.edit().putBoolean("disconnected", true).apply()
            retryWifi = null
            nikonImports.allowStandbyReconnect(false)
            mutableState.update { it.copy(manuallyDisconnected = true) }
        }
        fun finish() {
            if (all) {
                disconnectNow()
                mutableState.update { it.copy(stage = "相机已断开", manuallyDisconnected = true) }
                afterDisconnect?.invoke()
            } else {
                disconnectWifi()
                releaseWifiPreference()
                if (onBackground) mutableState.update {
                    it.copy(stage = "已按后台设置释放 Wi-Fi", message = "重新连接同一台相机后会复核未完成任务")
                }
                val options = settings.state.value
                val keepControl = (options.autoDownload && options.autoKind == AutoDownloadKind.CAMERA_JPEG) || options.locationSync
                if (!options.sonySelected && options.controlAddress.isNotBlank() && keepControl && !ble.state.value.dataReady) connectSavedControl()
            }
        }
        if (state.value.connecting) { if (all) finish() else disconnect(); return }
        val session = link
        if (session?.connected == true && session.make != CameraMake.OTHER) {
            val generation = connectionGeneration
            mutableState.update { it.copy(connecting = true, connectionPhase = ConnectionPhase.DISCONNECTING, stage = "正在断开相机") }
            val deadline = scope.launch { delay(1800); session.close() }
            connectionJob = scope.launch {
                try { requests.withLock { session.finishImportSession() } }
                catch (stop: CancellationException) { throw stop }
                catch (_: Exception) { /* Closing the transport also terminates the session if the camera has already left Wi-Fi. */ }
                finally {
                    deadline.cancel()
                    synchronized(this@CameraController) {
                        if (generation == connectionGeneration) finish()
                    }
                }
            }
            return
        }
        finish()
    }

    @Synchronized
    private fun preferWifi() {
        manualBluetoothJob?.cancel()
        wifiPreferenceJob?.cancel()
        ble.reserveWifi()
        nikonImports.cancelActiveBluetooth()
        wifiPreferenceJob = scope.launch {
            val owner = currentCoroutineContext()[Job]
            delay(5 * 60 * 1000L)
            synchronized(this@CameraController) {
                if (wifiPreferenceJob === owner && !state.value.connected && !state.value.connecting) {
                    ble.releaseWifiReservation()
                    ble.connectionMessage("等待 Wi-Fi 连接超时，已恢复蓝牙待机")
                }
            }
        }
    }

    @Synchronized
    private fun releaseWifiPreference() {
        wifiPreferenceJob?.cancel()
        wifiPreferenceJob = null
        ble.releaseWifiReservation()
    }

    @Synchronized
    private fun releaseStaleWifiPreference() {
        if (!state.value.connected && !state.value.connecting) releaseWifiPreference()
    }

    @Synchronized internal fun assignBluetoothDevice(cameraId: String?, address: String, name: String, control: Boolean) {
        val camera = state.value
        check(!changingSelection && !camera.connected && !camera.connecting && !ble.state.value.pairingInProgress &&
            !autoState.value.transferring && camera.tasks.none { it.status == DownloadStatus.RUNNING }) { "请先结束相机连接和传输" }
        check(settings.state.value.selectedCameraId == cameraId && !settings.state.value.sonySelected) { "所选机身已变化" }
        if (control) disconnectNow() else disconnectControl()
        settings.update { latest ->
            check(latest.selectedCameraId == cameraId && !latest.sonySelected && address.isNotBlank()) { "所选机身已变化" }
            check(latest.cameras.none { it.id != cameraId &&
                (address.equals(it.controlAddress, true) || address.equals(it.transferAddress, true)) }) { "该设备已关联其他机身" }
            val current = latest.selectedCamera ?: SavedCamera(make = CameraMake.NIKON, name = name, controlAddress = "")
            latest.withCamera(if (control) current.copy(controlAddress = address, name = name.ifBlank { current.name })
                else current.copy(transferAddress = address))
        }
    }

    fun discoverSta() { network.discover() }
    fun pairedDevices(): List<BleCamera> = scanner.pairedDevices()

    @Synchronized
    fun disconnectControl() {
        sony.standbyAllowed.value = false
        sony.close()
        nikonImports.allowStandbyReconnect(false)
        manualBluetoothJob?.cancel()
        bluetoothPairing.cancel()
        ble.disconnect()
        nikonImports.cancelActiveBluetooth()
    }

    @Synchronized
    fun checkWmuTransfers(generation: Int) {
        val session = browseSession()?.takeIf { it.generation == generation && it.link.nikonWmu } ?: return
        if (!foreground || state.value.paused || wmuJob?.isActive == true) return
        wmuJob = scope.launch {
            try {
                val count = automation.nikon.receiveMarked(session)
                mutableState.update {
                    if (it.generation != generation) it else it.copy(stage = "已加入 $count 张机身待传照片")
                }
            } catch (stop: CancellationException) { throw stop }
            catch (error: Exception) {
                mutableState.update { if (it.generation == generation) it.copy(message = error.message ?: "读取机身待传列表失败") else it }
            }
        }
    }

    @Synchronized
    fun checkBluetoothTransfers(expectedSource: String? = null) {
        if (changingSelection) return
        val saved = settings.state.value
        val sourceAddress = expectedSource?.takeIf { it.startsWith("bluetooth:") }?.removePrefix("bluetooth:")
        val anotherSource = expectedSource != null && saved.cameras.any { it.id != saved.selectedCameraId && it.wifiSourceId == expectedSource }
        if (saved.sonySelected || saved.controlAddress.isBlank() || anotherSource ||
            (sourceAddress != null && !sourceAddress.equals(saved.transferAddress, true))) {
            if (expectedSource != null) mutableState.update { it.copy(message = "请先选择此任务原来的尼康机身") }
            return
        }
        if (!nikonImports.beginManualCheck()) return
        clearManualDisconnect()
        manualBluetoothJob = scope.launch {
            var result = "蓝牙检查已取消"
            try {
                CameraService.start(context)
                synchronized(this@CameraController) {
                    check(!state.value.connected && !state.value.connecting) { "Wi-Fi 正在连接或传输，请先断开 Wi-Fi 会话" }
                    releaseWifiPreference()
                }
                nikonImports.manualProgress("正在等待上一批蓝牙传输结束")
                nikonImports.awaitBluetoothIdle()
                nikonImports.manualProgress("正在检查已关联相机的控制连接")
                awaitSavedControl("请先在设备设置中选择相机的 BLE 控制设备") { nikonImports.manualProgress("正在重新发现并连接已关联相机") }
                nikonImports.manualProgress("正在等待蓝牙通道并检查待传照片")
                result = nikonImports.checkBluetoothOnce(expectedSource)
            } catch (stop: CancellationException) { throw stop }
            catch (error: Exception) {
                Log.w("ProofTray.Bluetooth", "manual transfer check failed", error)
                result = "检查未完成：${error.message ?: "请重试"}"
            } finally { nikonImports.finishManualCheck(result) }
        }
    }

    @Synchronized
    fun switchToNikonBluetooth() {
        if (changingSelection) return
        val saved = settings.state.value
        if (saved.sonySelected || saved.controlAddress.isBlank()) return
        val retry = state.value.connectionPhase == ConnectionPhase.FAILED
        disconnectWifi()
        releaseWifiPreference()
        retryWifi = null
        clearManualDisconnect()
        val control = ble.state.value
        if (!retry && control.dataReady && control.connectedAddress == saved.controlAddress) {
            CameraService.start(context)
            nikonImports.allowStandbyReconnect(true)
        } else connectSavedControl()
    }

    @Synchronized
    fun connectSavedControl() {
        if (changingSelection) return
        if (settings.state.value.sonySelected) return
        clearManualDisconnect()
        val address = settings.state.value.controlAddress
        check(address.isNotBlank()) { "请先选择 BLE 控制设备" }
        CameraService.start(context)
        nikonImports.allowStandbyReconnect(true)
        releaseStaleWifiPreference()
        val target = settings.state.value.selectedCamera ?: return
        bluetoothPairing.connect(BleCamera(address, target.name), target, rediscover = true, initializePairing = false)
    }

    @Synchronized
    internal fun restoreNikonStandby(): Boolean {
        val options = settings.state.value
        if (state.value.manuallyDisconnected || !options.automaticEnabled || !SonyBleStandby.canScan(context) ||
            options.autoKind != AutoDownloadKind.CAMERA_JPEG || options.controlAddress.isEmpty() || options.transferAddress.isEmpty()) return false
        nikonImports.allowStandbyReconnect(true)
        nikonImports.recheckStandby()
        return true
    }

    internal fun setSonyStandbyRunning(running: Boolean) = sonyStandby.setRunning(running)

    internal fun isSonyConnection(): Boolean {
        val active = state.value
        return when {
            active.connected -> active.make == CameraMake.SONY
            active.connecting -> active.connectionMake == CameraMake.SONY
            else -> settings.state.value.sonySelected
        }
    }

    @Synchronized internal fun transferServiceStopped() {
        if (changingSelection) return
        if (isSonyConnection()) {
            disconnectWifi()
            releaseWifiPreference()
        } else {
            suspendedByService = nikonImports.standbyEnabled.value
            disconnectNow()
        }
    }

    /** A service shutdown is reversible on foreground entry. Explicit user disconnection remains authoritative. */
    @Synchronized internal fun restoreVisibleStandby() {
        val options = settings.state.value
        if (!foreground || changingSelection || state.value.manuallyDisconnected || !SonyBleStandby.canScan(context)) return
        try {
            scanner.refreshAdapterState()
            if (suspendedByService) {
                suspendedByService = false
                nikonImports.allowStandbyReconnect(true)
            }
            if (options.sonySelected && sonyStandbyAllowed.value) {
                if (options.sonyTransferNotifications && options.sonyAddress.isNotBlank()) SonyStandbyService.start(context)
                if (state.value.standbyIssue != null) sonyStandby.resume()
            } else if (options.automaticEnabled && options.autoKind == AutoDownloadKind.CAMERA_JPEG &&
                options.controlAddress.isNotBlank() && options.transferAddress.isNotBlank() && nikonStandbyAllowed.value) {
                CameraService.start(context)
                nikonImports.recheckStandby()
            }
        } catch (error: RuntimeException) {
            Log.w("ProofTray.Bluetooth", "Standby service unavailable: ${error.javaClass.simpleName}")
            mutableState.update { it.copy(message = "系统未允许启动后台蓝牙监听，请检查附近设备权限和后台运行设置") }
        }
    }

    @Synchronized
    fun resumeAutomaticDownloads() {
        if (changingSelection) return
        if (settings.state.value.sonySelected) {
            sony.standbyAllowed.value = true
            sonyStandby.resume()
        }
        clearManualDisconnect()
        nikonImports.allowStandbyReconnect(true)
        restoreVisibleStandby()
    }

    @Synchronized
    fun resumeLocationSync() {
        if (changingSelection) return
        sony.standbyAllowed.value = true
        clearManualDisconnect()
    }

    @Synchronized fun beginRegistration() {
        val session = browseSession() ?: return
        if (changingSelection || manualRegistration?.isActive == true || session.link.make != CameraMake.NIKON) return
        manualRegistration = scope.launch {
            try {
                registerStation(null, session.link, session.generation)
                synchronized(this@CameraController) {
                    ensureGeneration(session.generation)
                    mutableState.update { it.copy(message = "相机已确认主机登记，身份会在后续连接中复用") }
                    refresh()
                }
            } catch (stop: CancellationException) { throw stop }
            catch (error: Exception) {
                mutableState.update { if (it.generation == session.generation) it.copy(message = error.message) else it }
            }
        }
    }

    /** Manual registration and the automatic NSPP flow require the same user confirmation before sending CompletePairing. */
    private suspend fun registerStation(endpoint: CameraEndpoint?, ptp: PtpLink, generation: Int) {
        val serial = cameraSerial(ptp.device.optString("serial"))
        if (endpoint != null) check(cameraSerialMatches(serial, identities.stationSerial(endpoint))) { "局域网机身与已登记的相机不同" }
        val code = requests.withLock {
            ensureGeneration(generation)
            ptp.registrationCode()
        }
        if (code.isEmpty() && endpoint != null && identities.registered(endpoint)) return
        check(code.isNotEmpty()) { "机身未提供配对码，请确认是否已登记或在相机上重新开始登记" }
        confirmConnection(generation, CameraPrompt.NIKON_STATION, code)
        requests.withLock {
            ensureGeneration(generation)
            ptp.confirmRegistration()
        }
        if (endpoint?.guid != null) synchronized(this) {
            ensureGeneration(generation)
            identities.register(endpoint, serial)
        }
    }

    @Synchronized fun setCatalogSort(order: SortOrder) {
        if (catalogSort == order) return
        catalogSort = order
        browser.refresh(state.value.catalogBatchSize, order.catalogDirection(), sortChanged = true)
    }

    @Synchronized fun refreshDiagnostics() {
        val current = state.value
        val details = current.connectionDetails(link?.trace, if (foreground) "前台" else "后台")
        mutableState.update { it.copy(sessionDetails = details) }
    }

    fun refresh() {
        browseSession()?.link?.refreshCatalog(user = true)
        browser.refresh(state.value.catalogBatchSize, catalogSort.catalogDirection())
    }
    fun loadMore() = browser.loadMore(state.value.catalogBatchSize, catalogSort.catalogDirection())
    fun autoLoadMore(readId: Long) {
        val camera = state.value
        if (camera.canAutoLoadCatalog && camera.catalogReadId == readId) {
            browser.loadMore(camera.catalogBatchSize, catalogSort.catalogDirection(), readId)
        }
    }
    fun stopCatalogRead() = browser.stopReading()
    fun jumpToDay(day: SonyCaptureDay) {
        val camera = state.value
        if (camera.connected && !camera.connecting && day in camera.catalogDates) {
            browser.refresh(camera.catalogBatchSize, catalogSort.catalogDirection(), day)
        }
    }
    fun requestPreview(id: String, detailed: Boolean): () -> Unit = browser.requestPreview(id, detailed)

    fun setCatalogBatchSize(size: Int?) {
        require(CatalogBatchSize.valid(size)) { "请输入 1–5000 的整数，或选择不限" }
        browsingPreferences.edit().apply {
            if (size == null) putString("batchSize", CatalogBatchSize.UNLIMITED_PREF) else putInt("batchSize", size)
        }.apply()
        mutableState.update { it.copy(catalogBatchSize = size) }
    }

    suspend fun clearImportList(selectedIds: Set<String>? = null): Unit = withContext(Dispatchers.IO) {
        val camera = state.value
        val source = camera.sourceId.takeIf { camera.connected }
        downloads.clearImportListWhenIdle(source, selectedIds) { browser.clearImportList(source, selectedIds) }
    }

    internal suspend fun hideImportSelection(sourceId: String?, ids: Set<String>) = downloads.hideImportSelection(sourceId, ids)

    private fun browseSession(): CameraBrowseSession? {
        val camera = state.value
        val session = link?.takeIf { it.connected && camera.connected && !camera.connecting } ?: return null
        if (camera.generation != connectionGeneration) return null
        return CameraBrowseSession(session, camera.sourceId, camera.cameraName, camera.generation)
    }

    private fun catalogProgress(progress: BrowseProgress) {
        mutableState.update { it.withCatalogProgress(progress) }
        if (!progress.busy && state.value.connected && progress.generation == state.value.generation) downloads.wake()
    }

    suspend fun enqueue(ids: Set<String>): Int = withContext(Dispatchers.IO) {
        check(state.value.connected) { "请先连接相机" }
        val photos = ids.mapNotNull { remote[it] }
        check(photos.size == ids.size) { "请连接原相机并刷新目录后再添加导入" }
        val options = settings.state.value
        val variant = when (active().make) {
            CameraMake.NIKON -> options.manualVariant
            CameraMake.SONY -> options.sonyOptions.phoneSize
            CameraMake.OTHER -> DownloadVariant.ORIGINAL
        }
        downloads.enqueue(photos, variant)
    }

    @Synchronized fun pause(paused: Boolean) {
        browsingPreferences.edit().putBoolean("downloadPaused", paused).apply()
        downloads.pause(paused)
        if (paused) stopRecovery("已暂停自动恢复")
    }
    @Synchronized fun cancel(id: String) {
        val camera = state.value
        if (camera.recovering) {
            val source = lease?.owner?.sourceId
            val remaining = camera.tasks.filter {
                it.pending && !it.cancelRequested && it.channel == DownloadChannel.WIFI && it.photo.cameraIdentity == source
            }
            if (remaining.singleOrNull()?.id == id) stopRecovery("已取消本次传输和自动恢复")
        }
        downloads.cancel(id, nikonImports::cancelActiveBluetooth)
    }
    suspend fun resumeSonyBatch(generation: Int, batch: String) = downloads.resumeSonyBatch(generation, batch)
    fun retry(id: String) = downloads.retry(id, ::checkBluetoothTransfers)
    suspend fun clearDownloadHistory() = downloads.clearHistory()
    suspend fun clearImportHistory() = downloads.clearImportHistory { autoState.value }

    private fun active(): PtpLink = link?.takeIf { it.connected } ?: error("相机未连接")

    companion object {
        @Volatile private var instance: CameraController? = null
        fun get(context: Context): CameraController = instance ?: synchronized(this) {
            instance ?: CameraController(context.applicationContext as Application).also { instance = it }
        }
    }
}
