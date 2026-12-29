package org.prooftray.app.camera.nikon

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.prooftray.app.camera.AutomaticTransferHost
import org.prooftray.app.camera.CameraBrowseSession
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraObjectReceiver
import org.prooftray.app.camera.PtpResponseException
import org.prooftray.app.camera.WifiImportPolicy
import org.prooftray.app.camera.originalWifiPolicy
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat

internal fun supportsNikonWmu(operations: Set<Int>): Boolean =
    0x9521 !in operations && 0x9407 in operations && 0x9408 in operations &&
        (GET_LSS_IMAGE in operations || GET_PARTIAL_SPECIFIC_THUMB in operations || GET_FHD_PICTURE in operations)

internal fun AppSettings.nikonWifiPolicy(station: Boolean, legacyForeground: Boolean = false): WifiImportPolicy? {
    if (!automaticEnabled || (selectedCamera != null && selectedCamera?.make != CameraMake.NIKON)) return null
    if (autoKind == AutoDownloadKind.CAMERA_JPEG) {
        if (!station) return if (legacyForeground) WifiImportPolicy(DownloadVariant.CAMERA_JPEG, setOf(MediaFormat.JPEG)) else null
        return WifiImportPolicy(DownloadVariant.CAMERA_JPEG, setOf(MediaFormat.JPEG, MediaFormat.HEIF))
    }
    if (!station && !nikonHotspotImport) return null
    return originalWifiPolicy()
}

internal class NikonWifiAutomation(
    private val host: AutomaticTransferHost, private val settings: AppSettingsRepository, private val repository: PhotoRepository,
    private val report: (Boolean, String) -> Unit
) {
    private val receiver = CameraObjectReceiver(host, repository, report, incrementalEvents = true)

    suspend fun receiveMarked(session: CameraBrowseSession): Int {
        fun checkActive() {
            if (!host.visible.value || host.camera.value.paused || host.wifiSession()?.link !== session.link) {
                throw CancellationException("机身待传检查已结束")
            }
        }
        checkActive()
        val handles = session.link.nikon.markedHandles()
        val policy = WifiImportPolicy(DownloadVariant.CAMERA_JPEG, setOf(MediaFormat.JPEG))
        val history = repository.importedKeys()
        var count = 0
        for (batch in handles.distinct().chunked(10)) {
            val photos = batch.mapNotNull { handle ->
                checkActive()
                val photo = try { host.photo(session, handle) }
                catch (error: PtpResponseException) { if (error.response == 0x2009) null else throw error }
                photo?.takeIf { it.asset.format in policy.formats && !policy.imported(it.asset, history) }
            }.distinctBy { policy.key(it.asset) }
            checkActive()
            if (photos.isNotEmpty()) count += host.enqueueWifi(session, photos, policy.variant)
        }
        return count
    }

    suspend fun run(session: CameraBrowseSession) {
        val station = session.link.nikon.station
        combine(settings.state, host.visible) { options, foreground ->
            val policy = options.nikonWifiPolicy(station, foreground && session.link.nikon.wmu)
            options.automaticEnabled to policy
        }.distinctUntilChanged().collectLatest { (enabled, policy) ->
            if (policy == null) {
                session.link.captureObjectEvents = false
                session.link.catalogInbox.reset(reload = false)
            }
            when {
                policy != null -> receiver.run(session, policy)
                !enabled -> report(false, "自动导入未开启")
                else -> report(false, "此连接可手动导入。局域网自动接收副本，机身热点默认不自动下载")
            }
        }
    }
}
