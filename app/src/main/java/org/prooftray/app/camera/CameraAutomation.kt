package org.prooftray.app.camera

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.domain.DownloadVariant

internal data class CameraObjectSnapshot(val handles: Set<Long>, val revision: String)

/** Shared catalog and queue operations. Brand-specific control channels stay with their owners. */
internal interface AutomaticTransferHost {
    val camera: StateFlow<CameraState>
    val transfers: StateFlow<List<TransferTask>>
    val visible: StateFlow<Boolean>
    fun wifiSession(): CameraBrowseSession?
    suspend fun handles(session: CameraBrowseSession): CameraObjectSnapshot
    suspend fun photo(session: CameraBrowseSession, handle: Long): RemotePhoto?
    suspend fun enqueueWifi(session: CameraBrowseSession, photos: List<RemotePhoto>, variant: DownloadVariant): Int
}

/** Combine status for the UI. Session owners launch and cancel their own import jobs. */
internal fun CameraSessionHost.automaticStatus(bluetooth: StateFlow<AutoDownloadState>): StateFlow<AutoDownloadState> =
    combine(bluetooth, wifiStatus, camera, settings.state) { bluetoothState, network, active, options ->
        val radio = if (options.selectedCamera?.make == CameraMake.NIKON) bluetoothState else AutoDownloadState()
        when {
            radio.checking || radio.transferring -> radio
            active.manuallyDisconnected -> AutoDownloadState(message = "相机已断开，重新连接后恢复自动导入")
            active.connected && !active.connecting -> network.copy(lastCheckResult = radio.lastCheckResult)
            options.sonyTransferNotifications -> AutoDownloadState(true, "等待机身选片通知")
            !options.automaticEnabled -> AutoDownloadState(lastCheckResult = radio.lastCheckResult)
            !options.sonySelected && options.autoKind == AutoDownloadKind.CAMERA_JPEG -> radio
            else -> AutoDownloadState(message = "自动导入等待 Wi-Fi 连接")
        }
    }.stateIn(scope, SharingStarted.Eagerly, AutoDownloadState())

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
