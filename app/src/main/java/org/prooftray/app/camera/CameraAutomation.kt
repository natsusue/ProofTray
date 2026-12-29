package org.prooftray.app.camera

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.domain.DownloadVariant

internal data class CameraObjectSnapshot(val handles: Set<Long>, val revision: String)

internal interface AutomaticTransferHost {
    val camera: StateFlow<CameraState>
    val visible: StateFlow<Boolean>
    fun finishSelection(generation: Int, message: String?)
    fun selectionBatch(generation: Int, version: Int?)
    val ble: NikonBle
    fun wifiSession(): CameraBrowseSession?
    fun clientIdentity(): ByteArray
    suspend fun handles(session: CameraBrowseSession, changes: SonyCatalogChanges?): CameraObjectSnapshot
    suspend fun photo(session: CameraBrowseSession, handle: Long): RemotePhoto?
    suspend fun enqueueWifi(session: CameraBrowseSession, photos: List<RemotePhoto>, variant: DownloadVariant): Int
    suspend fun receiveSelection(session: CameraBrowseSession, photo: RemotePhoto, variant: DownloadVariant,
        selection: SonySelectionSession, signal: SonySelectionSignal): DownloadStatus?
    suspend fun receiveBluetooth(photo: RemotePhoto, variant: DownloadVariant, receive: () -> NikonReceivedImage): String
    fun announceImports(count: Int, photoId: String, automatic: Boolean)
    suspend fun reconnectBluetooth(camera: BleCamera, cameraId: String)
}

/** One owner per live PTP session. A settings edit for another transport must not tear down a running import. */
internal class CameraAutomation(
    context: Context, scope: CoroutineScope, settings: AppSettingsRepository, private val host: AutomaticTransferHost
) {
    val bluetooth = NikonBluetoothAutomation(context, scope, settings, host)
    private val wifi = MutableStateFlow(AutoDownloadState())
    private val repository = PhotoRepository.get(context)
    private val sony = SonyAutomation(host, settings, repository, ::report)
    val nikon = NikonWifiAutomation(host, settings, repository, ::report)

    private data class Owner(val generation: Int, val connected: Boolean, val disconnected: Boolean, val cameraId: String?)
    private val owner = combine(host.camera, settings.state) { camera, options ->
        Owner(camera.generation, camera.connected && !camera.connecting, camera.manuallyDisconnected, options.selectedCameraId)
    }.distinctUntilChanged()

    val state = combine(bluetooth.state, wifi, owner, settings.state) { radio, network, active, options ->
        when {
            radio.checking || radio.transferring -> radio
            active.disconnected -> AutoDownloadState(message = "相机已断开，重新连接后恢复自动导入")
            active.connected -> network.copy(lastCheckResult = radio.lastCheckResult)
            options.sonyTransferNotifications -> AutoDownloadState(true, "等待机身选片通知")
            !options.automaticEnabled -> AutoDownloadState(lastCheckResult = radio.lastCheckResult)
            !options.sonySelected && options.autoKind == AutoDownloadKind.CAMERA_JPEG -> radio
            else -> AutoDownloadState(message = "自动导入等待 Wi-Fi 连接")
        }
    }.stateIn(scope, SharingStarted.Eagerly, AutoDownloadState())

    init {
        scope.launch {
            owner.collectLatest { active ->
                wifi.value = AutoDownloadState()
                if (!active.connected || active.disconnected) return@collectLatest
                val session = host.wifiSession()?.takeIf { it.generation == active.generation } ?: return@collectLatest
                if (!host.camera.value.matchesSelection(settings.state.value.selectedCamera)) {
                    report(false, "请先选择已连接的机身")
                    return@collectLatest
                }
                monitorSession(host, session, ::report) {
                    if (session.link.make == CameraMake.SONY) sony.run(session) else nikon.run(session)
                }
            }
        }
    }

    private fun report(watching: Boolean, message: String) {
        wifi.value = AutoDownloadState(watching, message, System.currentTimeMillis())
    }
}

/** Failures are scoped to one watcher. A foreground refresh can rearm it even after the timed retries run out. */
internal suspend fun monitorSession(
    host: AutomaticTransferHost, session: CameraBrowseSession, report: (Boolean, String) -> Unit, watch: suspend () -> Unit
) {
    val retries = CatalogRetry()
    val link = session.link
    while (link.connected && host.wifiSession()?.link === link) {
        currentCoroutineContext().ensureActive()
        val refresh = link.userRefresh
        try {
            watch()
            return
        } catch (stop: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (host.wifiSession()?.link !== link) return
        } catch (error: Exception) {
            if (!link.connected || host.wifiSession()?.link !== link) return
            if (refresh != link.userRefresh) { retries.reset(); continue }
            val observed = link.catalogSequence
            val wait = if (error is SecurityException || error is CameraOutputException) null else retries.next()
            val reason = error.message ?: "自动导入中断"
            report(wait != null, if (wait == null) "$reason，刷新目录后重新检查" else "$reason，稍后重新检查")
            link.awaitCatalogChange(observed, wait)
            if (link.userRefresh != refresh) retries.reset()
            continue
        }
        link.awaitCatalogChange(link.catalogSequence, retries.next())
    }
}
