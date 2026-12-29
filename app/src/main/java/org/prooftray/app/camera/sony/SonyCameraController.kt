package org.prooftray.app.camera.sony

import android.util.Log
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.prooftray.app.camera.AutomaticTransferHost
import org.prooftray.app.camera.BleCamera
import org.prooftray.app.camera.CameraBrowseSession
import org.prooftray.app.camera.CameraConnection
import org.prooftray.app.camera.CameraDriver
import org.prooftray.app.camera.CameraEndpoint
import org.prooftray.app.camera.CameraIdentity
import org.prooftray.app.camera.CameraLocationChannel
import org.prooftray.app.camera.CameraLocationFix
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraMode
import org.prooftray.app.camera.CameraNetworkLost
import org.prooftray.app.camera.CameraObjectSnapshot
import org.prooftray.app.camera.CameraPrompt
import org.prooftray.app.camera.CameraSession
import org.prooftray.app.camera.CameraSessionHost
import org.prooftray.app.camera.ConnectionPhase
import org.prooftray.app.camera.IdentifiedCamera
import org.prooftray.app.camera.PtpLink
import org.prooftray.app.camera.SonyStandbyService
import org.prooftray.app.camera.WifiLease
import org.prooftray.app.camera.WifiRoute
import org.prooftray.app.camera.WifiRouteId
import org.prooftray.app.camera.WifiSelection
import org.prooftray.app.camera.acquireWifi
import org.prooftray.app.camera.awaitWifiRelease
import org.prooftray.app.camera.canScanCameras
import org.prooftray.app.camera.checkRecovery
import org.prooftray.app.camera.matchesSelection
import org.prooftray.app.camera.returningRoute
import org.prooftray.app.camera.verifyCamera
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.SavedCamera

internal class SonyReports {
    val standbyAllowed = MutableStateFlow(true)
    val locationRevision = MutableStateFlow(0)
}

internal interface SonyTransferHost : AutomaticTransferHost {
    fun schedulerFor(session: CameraBrowseSession): SonyWifiTransfers
    fun finishSelection(generation: Int, message: String?)
    fun selectionBatch(generation: Int, version: Int?)
    suspend fun handles(session: CameraBrowseSession, changes: SonyCatalogChanges): CameraObjectSnapshot
}

/** Owns Sony control, LAN permission, hotspot ownership, Wi-Fi registration and selection sessions. */
internal class SonyCameraController(
    private val host: CameraSessionHost, reports: SonyReports
) : CameraDriver, SonyTransferHost, AutomaticTransferHost by host {
    private val context = host.context
    private val settings = host.settings
    private val network = host.network
    private val identities = host.identities.sony
    private val state = host.state
    private val control = SonyControl(context, host.scanner::deviceForAddress, reports) { ready, transfer, notifications ->
        state.update { it.copy(sonyControlConnected = ready, sonyTransferReady = transfer, sonyNotificationsActive = notifications) }
    }
    private val standbyAllowed = control.standbyAllowed.asStateFlow()
    private val standby = SonyBleStandby(context, host.scope, control, settings.state, camera, host.scanner.state, { issue ->
        state.update { it.copy(standbyIssue = issue) }
    }) { found -> state.update { it.copy(sonyNearby = found) } }
    private var lease: WifiLease<SonyWifiPlan>? = null
    private var resumeJob: Job? = null

    init {
        standby.setVisible(host.foreground)
        host.scope.launch {
            host.scanner.state.map { it.adapterEnabled }.distinctUntilChanged().collect { enabled -> if (!enabled) control.close() }
        }
        host.scope.launch {
            camera.map { it.sonyTransferReady }.distinctUntilChanged().collect { ready ->
                val options = settings.state.value
                if (ready && options.sonyTransferNotifications && camera.value.matchesSelection(options.selectedCamera)) {
                    wifiSession()?.link?.takeIf { it.make == CameraMake.SONY }?.sony?.transferNotified()
                }
            }
        }
    }

    override fun selectionBatch(generation: Int, version: Int?) {
        state.update { if (it.generation == generation) it.copy(sonyBatch = version) else it }
    }

    override fun finishSelection(generation: Int, message: String?) {
        state.update { if (it.generation != generation) it else it.copy(sonySelectionOnce = false, message = message ?: it.message) }
    }

    override suspend fun handles(session: CameraBrowseSession, changes: SonyCatalogChanges): CameraObjectSnapshot {
        val storages = host.read(session) { it.storageIds() }.sorted()
        return changes.snapshot(storages.map(Long::toInt), session.link.catalogRevision) { slot, time, count, local ->
            host.read(session) { it.sony.changePage(slot, time, count, local) }
        }
    }

    override fun schedulerFor(session: CameraBrowseSession) = host.scheduler(session) as SonyWifiTransfers

    suspend fun resumeBatch(generation: Int, batch: String) {
        val session = wifiSession()?.takeIf { it.generation == generation && it.link.make == CameraMake.SONY } ?: return
        schedulerFor(session).resumeBatch(generation, batch)
    }

    override fun manualVariant(options: AppSettings) = options.sonyOptions.phoneSize

    override fun knownCamera(device: BleCamera, saved: AppSettings): SavedCamera? = saved.cameras.firstOrNull {
        it.make == CameraMake.SONY && it.controlAddress.equals(device.address, true)
    }

    override fun pair(device: BleCamera, known: SavedCamera?, repair: Boolean) {
        val attempt = host.begin(CameraMake.SONY, ConnectionPhase.BLUETOOTH, pairing = device)
        attempt.onRetire = { control.close() }
        attempt.start({ error ->
            control.close()
            val bluetooth = error as? SonyBluetoothFailure
            val message = error.message ?: "蓝牙配对未完成，请查看机身提示"
            attempt.pairingFailed(error, bluetooth?.diagnostic,
                if (bluetooth?.gattStatus == 0x9d) "$message 请在机身打开「智能手机连接」后重试。" else message)
        }) {
            val model = control.pair(device, restoreOnly = known != null && !repair) { stage ->
                attempt.progress(ConnectionPhase.BLUETOOTH, stage)
            }
            currentCoroutineContext().ensureActive()
            attempt.locked {
                val name = device.name.takeUnless { it.isBlank() || it == "Sony α" } ?: model
                settings.savePairedCamera(CameraMake.SONY, name, device.address, knownId = known?.id)
                control.standbyAllowed.value = true
                attempt.paired()
                restoreVisibleStandby()
            }
        }
    }

    private data class SonyWifiPlan(
        val connection: CameraConnection, val cameraId: String? = null, val id: UUID? = null, val station: CameraEndpoint? = null,
        val preferred: WifiSelection? = null, val selection: Boolean = false, val once: Boolean = false, val ownsHotspot: Boolean = false,
        val description: SonyDescription? = null, val entry: SonyEntry = SonyEntry.PAIRED
    )

    override fun connect(config: CameraConnection, station: CameraEndpoint?) {
        if (reuse(config, station)) return
        val options = settings.state.value
        val viaBluetooth = config.needsSonyControl(options.sonySelected, station)
        start(if (viaBluetooth) ConnectionPhase.BLUETOOTH else ConnectionPhase.PHONE_WIFI) {
            val target = if (viaBluetooth) control.transfer(options.sonyAddress).connection(config) else config
            val entry = when {
                viaBluetooth -> SonyEntry.PAIRED
                station?.sonyId != null -> SonyEntry.ONE_TIME
                else -> SonyEntry.MANUAL
            }
            SonyWifiPlan(target, id = station?.sonyId, station = station, preferred = station?.network?.let { WifiSelection(it) }, entry = entry)
        }
    }

    override fun wakeWifi() = wakeWifi(receiveSelection = false)

    fun wakeWifi(receiveSelection: Boolean) {
        if (!receiveSelection && reuse(null, null)) return
        val selected = settings.state.value
        start(ConnectionPhase.BLUETOOTH) { attempt -> prepare(attempt, selected, receiveSelection) }
    }

    override fun reuse(request: CameraConnection?, station: CameraEndpoint?): Boolean {
        val current = lease ?: return false
        if (station?.sonyId != null && current.plan.id?.let { sonyNetworkMatches(station.sonyId, it) } != true) return false
        if (!current.matches(host, request, station)) return false
        val session = wifiSession() ?: return false
        val snapshot = camera.value
        if (!snapshot.busy && snapshot.sonyBatch == null && !snapshot.sonySelectionOnce) resumeBrowsing(session)
        return true
    }

    private fun start(phase: ConnectionPhase, previous: WifiLease<SonyWifiPlan>? = null,
        prepare: suspend (CameraSession) -> SonyWifiPlan) {
        val attempt = host.begin(CameraMake.SONY, phase, recovery = previous?.owner, mode = previous?.plan?.connection?.mode)
        lease = previous
        attempt.onRetire = { lease = null; resumeJob = null }
        control.standbyAllowed.value = true
        if (previous == null && settings.state.value.sonyTransferNotifications) restoreVisibleStandby()
        attempt.start({ error -> failed(attempt, error) }) {
            val plan = prepare(attempt)
            currentCoroutineContext().ensureActive()
            val target = if (previous == null) resolve(attempt, plan) else recover(attempt, previous, plan)
            open(attempt, target)
        }
    }

    private suspend fun prepare(attempt: CameraSession, selected: AppSettings, receive: Boolean): SonyWifiPlan {
        val saved = checkNotNull(selected.selectedCamera)
        val once = receive && !selected.sonyTransferNotifications
        attempt.progress(ConnectionPhase.BLUETOOTH, "正在核对索尼机身的网络设置")
        val link = control.transfer(saved.controlAddress, cameraSelection = receive)
        val route = link.networkSsid()?.let { network.matchingSonyWifi(it, sharedLan = true) }
        if (route != null) {
            attempt.progress(ConnectionPhase.BLUETOOTH, "正在请求机身允许通过局域网连接")
            val reason = when (val result = link.prepareLan()) {
                is SonyLanResult.Accepted -> {
                    val config = link.connection(CameraConnection(mode = CameraMode.STA))
                    return SonyWifiPlan(config, saved.id, result.id, preferred = route, selection = receive, once = once)
                }
                SonyLanResult.Rejected -> throw IOException("机身未允许局域网控制，请在相机上确认后重试")
                SonyLanResult.Timeout -> "等待机身允许局域网控制超时"
                SonyLanResult.InvalidIdentity -> "机身未提供有效的局域网标识"
                SonyLanResult.Unsupported -> "机身当前不支持局域网控制"
            }
            confirmHotspot(attempt, reason)
        }
        return hotspot(attempt, saved, link, receive, once)
    }

    private suspend fun confirmHotspot(attempt: CameraSession, reason: String) {
        attempt.checkCurrent()
        if (host.preferences.getBoolean("skipSonyHotspotNotice", false)) return
        attempt.confirm(CameraPrompt.SONY_HOTSPOT, reason, "等待确认切换到机身热点", reject = { host.retire() }) {
            host.preferences.edit().putBoolean("skipSonyHotspotNotice", true).apply()
        }
    }

    private suspend fun hotspot(attempt: CameraSession, saved: SavedCamera, link: SonyBleSession, receive: Boolean, once: Boolean): SonyWifiPlan {
        attempt.progress(ConnectionPhase.CAMERA_WIFI, "正在通过蓝牙开启索尼 Wi-Fi")
        check(settings.state.value.selectedCameraId == saved.id) { "所选相机已更换" }
        val hotspot = link.cameraHotspot()
        return SonyWifiPlan(hotspot.connection, saved.id, selection = receive, once = once, ownsHotspot = hotspot.startedHere)
    }

    private class Target(val plan: SonyWifiPlan, val route: WifiRoute)

    private suspend fun resolve(attempt: CameraSession, initial: SonyWifiPlan): Target {
        var plan = initial
        var requestHotspot = false
        while (true) {
            val config = plan.connection
            val preferred = when {
                requestHotspot -> null
                plan.preferred != null -> plan.preferred
                config.mode == CameraMode.AP && config.ssid.isNotEmpty() -> network.matchingSonyWifi(config.ssid, config.bssid)
                else -> null
            }
            try {
                return acquire(attempt, plan, preferred, null)
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                attempt.checkCurrent()
                if (config.mode == CameraMode.AP && config.ssid.isNotEmpty() && preferred != null && error is CameraNetworkLost) {
                    requestHotspot = true
                    continue
                }
                val saved = settings.state.value.selectedCamera
                if (plan.preferred == null || saved == null || saved.id != plan.cameraId || config.mode != CameraMode.STA) throw error
                confirmHotspot(attempt, "局域网未找到所选机身")
                val link = control.transfer(saved.controlAddress, cameraSelection = plan.selection)
                plan = hotspot(attempt, saved, link, plan.selection, plan.once)
            }
        }
    }

    private suspend fun recover(attempt: CameraSession, previous: WifiLease<SonyWifiPlan>, plan: SonyWifiPlan): Target {
        delay(1000)
        attempt.checkRecovery()
        if (previous.onOriginalRoute(network)) return Target(plan, previous.route)
        return acquire(attempt, plan.copy(ownsHotspot = false), null, attempt.returningRoute(previous))
    }

    private suspend fun acquire(attempt: CameraSession, plan: SonyWifiPlan, preferred: WifiSelection?, returning: WifiRouteId?): Target {
        val config = plan.connection
        attempt.awaitWifiRelease()
        return attempt.acquireWifi(config, preferred, returning, timeoutMillis = 60_000) { binding, route ->
            val discover = (plan.cameraId != null && config.host.isBlank()) || (returning != null && plan.id != null && config.sonyCamera)
            val found = if (discover) {
                attempt.progress(ConnectionPhase.PHONE_WIFI, "正在 Wi-Fi 网络上确认索尼机身和传图能力")
                network.findSony(route, plan.id)
            } else plan.station?.let { endpoint ->
                endpoint.sonyId?.let { SonyLanCamera(it, endpoint.name, endpoint.host, endpoint.description, endpoint.sonyInfo) }
            }
            val info = found?.info ?: found?.readCapabilities(route)
            info?.checkImport(config.sonyAccess, plan.entry, finalCheck = false)
            val address = found?.host ?: config.host.trim().ifEmpty {
                check(config.mode == CameraMode.AP) { "STA 模式请填相机 IP，或从发现列表选择相机" }
                network.hotspotAddress(binding, preferDhcp = false)
            }
            attempt.checkCurrent()
            if (!binding.activeOn(route)) throw CameraNetworkLost()
            network.bindProcess(binding, route)
            Target(plan.copy(id = plan.id ?: found?.id, description = info), WifiRoute(config, binding, route, address))
        }
    }

    private fun registration(id: UUID?, restoring: Boolean) =
        SonyWifiPairing(id, restoring, identities::sonyWifiRegistration, identities::setSonyWifiRegistered)

    private suspend fun authorize(
        attempt: CameraSession, registration: SonyWifiPairing, info: SonyDescription, label: String, repair: Boolean = false
    ) {
        currentCoroutineContext().ensureActive()
        attempt.checkCurrent()
        registration.authorize(info, repair) { renew ->
            check(host.foreground) { "请在前台核对索尼机身的 Wi-Fi 登记" }
            val prompt = if (renew) CameraPrompt.SONY_WIFI_REPAIR else CameraPrompt.SONY_WIFI_PAIRING
            attempt.confirm(prompt, label.filterNot(Char::isISOControl).take(80), "等待确认相机配对", reject = { host.retire() })
            attempt.progress(ConnectionPhase.PTP, "请在索尼机身确认这台手机的 Wi-Fi 配对")
        }
    }

    override fun identified(attempt: CameraSession, ptp: PtpLink, route: WifiRoute, standardOpen: Boolean): IdentifiedCamera {
        check(!standardOpen) { "请从相机页选择这台索尼机身，重新开启智能手机传输会话" }
        val pairing = registration(null, attempt.recovery != null)
        val protocol = SonyPtpSession(ptp) { info -> authorize(attempt, pairing, info, route.host) }
        return IdentifiedCamera(protocol) {
            val routeId = network.routeId(route.binding)
            val identity = attempt.verifyCamera(null, null, pairing.id?.let { "sony:$it" })
            pairing.accepted()
            attempt.adopt(CameraMake.SONY, { failed(attempt, it) }) { lease = null; resumeJob = null }
            val plan = SonyWifiPlan(route.connection, id = pairing.id, description = pairing.description, entry = SonyEntry.MANUAL)
            lease = WifiLease(route, plan, identity, routeId)
            connected(attempt, identity, route.connection.mode, selection = false, once = false)
        }
    }

    private suspend fun open(attempt: CameraSession, target: Target) {
        val plan = target.plan
        val config = plan.connection
        val route = target.route
        attempt.progress(ConnectionPhase.PTP, "Wi-Fi 已就绪，正在建立相机传图会话")
        val registration = registration(plan.id, attempt.recovery != null)
        val ptp = handshake(attempt, target, registration)
        attempt.resetBrowser()
        if (plan.selection && attempt.recovery == null) ptp.sony.transferNotified()
        attempt.locked {
            val routeId = network.routeId(route.binding)
            val verifiedId = plan.id ?: registration.id
            val fallback = config.sonyAccess?.cameraKey ?: verifiedId?.let { "sony:$it" }
            val identity = attempt.verifyCamera(plan.cameraId, null, fallback, matchBySerial = plan.station?.sonyWifiPairing == true)
            registration.accepted()
            val retained = plan.copy(id = verifiedId, preferred = null, selection = false, once = false, description = registration.description)
            lease = WifiLease(route, retained, identity, routeId)
            connected(attempt, identity, config.mode, plan.selection, plan.once)
        }
    }

    private suspend fun handshake(attempt: CameraSession, target: Target, registration: SonyWifiPairing): PtpLink {
        val plan = target.plan
        val route = target.route
        val config = plan.connection
        var info = plan.description
        var label = settings.state.value.selectedCamera?.takeIf { it.id == plan.cameraId }?.name ?: plan.station?.name ?: route.host
        var retried = false
        while (true) {
            val ptp = sonyPtpLink(route.network, route.host, config.port, config.mode, config.sonyAccess, info,
                plan.ownsHotspot, plan.selection, attempt::socketFailed, attempt::diagnostic, plan.entry) { description ->
                authorize(attempt, registration, description, label)
            }
            try {
                attempt.open(ptp) { ptp.connect(identities.ptpGuid(), config.make) }
                return ptp
            } catch (error: SonyInitiatorRejected) {
                val recovery = attempt.locked { registration.rejected() }
                if (retried || !host.foreground) throw error
                info = when (recovery) {
                    SonyWifiRecovery.STOP -> throw error
                    SonyWifiRecovery.RENEW -> checkNotNull(registration.description)
                    SonyWifiRecovery.REDISCOVER -> {
                        attempt.progress(ConnectionPhase.PTP, "正在重新搜索需要 Wi-Fi 登记的索尼机身")
                        val candidate = network.sonyPairingCandidate(route.network, route.host, registration.id)
                            ?: throw SonyInitiatorRejected("未能核对机身标识，请在局域网搜索列表中选择相机后重新登记")
                        label = "${candidate.name}（${candidate.host}）"
                        requireNotNull(candidate.info)
                    }
                }
                info.checkImport(config.sonyAccess, plan.entry, finalCheck = false)
                authorize(attempt, registration, info, label, repair = true)
                check(plan.cameraId == null || settings.state.value.selectedCameraId == plan.cameraId) { "所选相机已更换" }
                if (!route.binding.activeOn(route.network)) throw CameraNetworkLost()
                attempt.releaseFailedLink(ptp)
                retried = true
            }
        }
    }

    private fun connected(attempt: CameraSession, identity: CameraIdentity, mode: CameraMode, selection: Boolean, once: Boolean) {
        val session = attempt.publish(identity, mode, ::SonyWifiTransfers) { it.copy(sonySelectionOnce = once) }
        val ptp = session.link
        attempt.scope.launch {
            ptp.sony.signals.collect { signal ->
                state.update {
                    if (!it.connected || it.generation != attempt.generation) it
                    else it.copy(sonyPtpReady = signal.state == SonySelectionState.START)
                }
                if (signal.state != SonySelectionState.START) attempt.scheduler?.wake()
            }
        }
        val automation = SonyAutomation(this, settings, PhotoRepository.get(context), attempt::report)
        attempt.watch(session, automation::run)
        val awaitingPush = selection || (settings.state.value.sonyTransferNotifications && state.value.sonyTransferReady) ||
            (ptp.sony.virtualSelection && ptp.sony.signals.value.state == SonySelectionState.START)
        if (!once && !awaitingPush) host.refreshBrowser()
    }

    private fun failed(attempt: CameraSession, error: Throwable) {
        if (state.value.connected && error is SonyInitiatorRejected) {
            lease?.plan?.takeIf { it.description?.pairingRequired == true }?.id?.let { identities.setSonyWifiRegistered(it, false) }
        }
        val once = state.value.sonySelectionOnce
        val recovery = lease?.takeIf { it.canRecover(host, error) }
        val retain = recovery?.retainedFor(error, network) == true
        attempt.failed(error, retain, (error as? SonyBluetoothFailure)?.diagnostic)
        if (recovery != null && (retain || recovery.networkId != null)) {
            start(ConnectionPhase.PHONE_WIFI, recovery) { recovery.plan.copy(once = once) }
        }
    }

    private fun resumeBrowsing(session: CameraBrowseSession) {
        if (resumeJob?.isActive == true) return
        val attempt = host.active ?: return
        resumeJob = attempt.scope.launch {
            try {
                session.link.protocol.browse {
                    host.requests.withLock {
                        if (wifiSession()?.link === session.link) session.link.sony.resumeBrowsing()
                    }
                }
                attempt.locked {
                    val current = camera.value
                    if (wifiSession()?.link === session.link && !current.busy && current.catalogIds.isEmpty() && !current.sonyPtpReady) {
                        host.refreshBrowser()
                    }
                }
            } catch (stop: CancellationException) { throw stop }
            catch (error: Exception) {
                state.update { if (it.generation == session.generation) it.copy(message = error.message) else it }
            }
        }
    }

    fun receiveInSession(): Boolean {
        val session = wifiSession() ?: return false
        if (host.changingSelection) return true
        if (session.link.make != CameraMake.SONY || !state.value.matchesSelection(settings.state.value.selectedCamera)) {
            state.update { it.copy(message = "当前会话与所选索尼机身不匹配，请先连接目标相机") }
            return true
        }
        session.link.sony.transferNotified()
        if (!settings.state.value.sonyTransferNotifications) state.update { it.copy(sonySelectionOnce = true) }
        return true
    }

    fun cancelBatch(generation: Int, version: Int) {
        host.active?.scope?.launch {
            val session = wifiSession() ?: return@launch
            if (session.generation != generation || state.value.sonyBatch != version) return@launch
            try { session.link.sony.cancelSelection(version) }
            catch (error: IOException) {
                state.update { if (it.generation != generation) it else it.copy(message = "已停止本机接收，机身未确认取消") }
            }
        }
    }

    fun setStandbyRunning(running: Boolean) = standby.setRunning(running)
    override fun setVisible(visible: Boolean) {
        standby.setVisible(visible)
        if (visible && camera.value.standbyIssue != null) standby.resume()
    }

    override fun restoreVisibleStandby() {
        val options = settings.state.value
        if (!host.foreground || host.changingSelection || camera.value.manuallyDisconnected || !standbyAllowed.value) return
        if (!canScanCameras(context)) return
        if (options.sonyTransferNotifications && options.sonyAddress.isNotEmpty()) {
            try { SonyStandbyService.start(context) }
            catch (error: RuntimeException) {
                Log.w("ProofTray.Bluetooth", "Standby service unavailable", error)
                state.update { it.copy(message = "系统未允许启动后台蓝牙监听，请检查附近设备权限和后台运行设置") }
            }
        }
        if (camera.value.standbyIssue != null) standby.resume()
    }

    override fun resumeAutomatic() {
        control.standbyAllowed.value = true
        standby.resume()
        restoreVisibleStandby()
    }

    override fun resumeLocation() { control.standbyAllowed.value = true }

    override suspend fun location(owner: Any, selected: AppSettings, current: () -> Boolean): CameraLocationChannel? {
        if (!standbyAllowed.value || (control.canScan && !camera.value.sonyControlConnected)) return null
        check(selected.sonyAddress.isNotBlank()) { "请先添加索尼相机" }
        return SonyLocationChannel(owner, control, control.location(selected.sonyAddress)) { current() && standbyAllowed.value }
    }

    override fun transferServiceStopped() { host.retire() }

    override suspend fun awaitControlIdle() = control.awaitIdle()

    override fun clearDeviceState() {
        state.update { it.copy(sonyNearby = false, sonyTransferReady = false, sonyControlConnected = false,
            sonyNotificationsActive = false, standbyIssue = null) }
    }

    override fun disconnectControl() {
        control.standbyAllowed.value = false
        control.close()
    }
}

private class SonyLocationChannel(
    owner: Any, private val control: SonyControl, private val session: SonyBleSession, private val selected: () -> Boolean
) : CameraLocationChannel(owner, SonyLocationProtocol.MAX_AGE_NANOS, "机身已暂停位置关联，请在机身确认后点「恢复同步」", periodSeconds = 10) {
    override fun isCurrent() = selected() && control.isCurrent(session)
    override fun requested(manual: Boolean) = !session.locationSync.paused
    override suspend fun prepare(resume: Boolean) = session.locationSync.prepare(resume)
    override suspend fun send(fix: CameraLocationFix): String {
        session.locationSync.send(fix, ::isCurrent)
        return "索尼蓝牙"
    }
    override suspend fun clear() = session.locationSync.stop()
}
