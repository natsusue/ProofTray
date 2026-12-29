package org.prooftray.app.camera

import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.SavedCamera
import org.prooftray.app.domain.SonyImportOptions

/** A manual Wi-Fi route may lead to a different camera from the one selected for Bluetooth. */
internal fun CameraState.matchesSelection(target: SavedCamera?): Boolean {
    if (!connected) return true
    if (activeCameraId != null) return target != null && target.id == activeCameraId && target.make == make
    if (target == null) return true
    // A manual address and the brand alone cannot authorize automatic imports or location updates.
    return target.make == make && target.wifiSourceId.isNotBlank() && target.wifiSourceId == sourceId
}

/** Bind the request to what the photographer saw. A manual connection must not edit another body's preferences. */
internal data class ManualImportChoice(val make: CameraMake?, val variant: DownloadVariant, val temporary: Boolean = false)

internal fun CameraState.manualImportChoice(options: AppSettings, temporary: DownloadVariant? = null): ManualImportChoice {
    val selected = options.selectedCamera
    if (!connected) return ManualImportChoice(selected?.make, options.effectiveManualVariant)
    if (make == CameraMake.OTHER) return ManualImportChoice(make, DownloadVariant.ORIGINAL, true)
    if (selected != null && matchesSelection(selected)) return ManualImportChoice(make, options.effectiveManualVariant)
    if (make == CameraMake.NIKON) return ManualImportChoice(make, temporary ?: options.manualVariant, true)
    val saved = options.cameras.singleOrNull {
        it.make == make && if (activeCameraId != null) it.id == activeCameraId else sourceId.isNotBlank() && it.wifiSourceId == sourceId
    }
    val size = temporary?.takeUnless { it == DownloadVariant.CAMERA_JPEG_8MP } ?: saved?.sonyImports?.phoneSize ?: SonyImportOptions().phoneSize
    return ManualImportChoice(make, size, true)
}

internal data class BrowseProgress(
    val generation: Int, val indexed: Int, val total: Int, val busy: Boolean, val hasMore: Boolean,
    val photoIds: Set<String>, val message: String? = null, val stopped: Boolean = false, val readId: Long = 0,
    val dates: List<CameraCaptureDay> = emptyList(), val startDay: CameraCaptureDay? = null
)

/** Disconnecting releases UI work flags; download tasks and user pause choices remain intact. */
internal fun CameraState.disconnected(nextGeneration: Int, reason: String? = null): CameraState = copy(
    connected = false, connecting = false, busy = false, transmissionPaused = false, generation = nextGeneration,
    connectionTrail = if (reason == null) emptyList() else connectionTrail,
    connectionPhase = if (reason == null) ConnectionPhase.IDLE else ConnectionPhase.FAILED,
    stage = if (reason == null) "相机未连接" else "连接已断开", message = reason, prompt = null,
    sourceId = "", activeCameraId = null, sonySelectionOnce = false, hasMore = false,
    wifiMode = null, recovering = false, sonyBatch = null, sessionDetails = null, sonyPtpReady = false, nikonWmu = false,
    catalogIds = emptySet(), catalogError = null, catalogStopped = false,
    catalogDates = emptyList(), catalogStartDay = null, make = CameraMake.OTHER, pairingTarget = null,
    protocolDiagnostic = if (reason == null) null else protocolDiagnostic
)

internal fun CameraState.withCatalogProgress(progress: BrowseProgress): CameraState {
    if (!connected || connecting || progress.generation != generation) return this
    return copy(busy = progress.busy, indexed = progress.indexed, total = progress.total, hasMore = progress.hasMore,
        catalogStopped = progress.stopped, catalogError = progress.message, catalogReadId = progress.readId,
        catalogDates = progress.dates, catalogStartDay = progress.startDay,
        catalogIds = progress.photoIds, message = progress.message, stage = when {
            progress.message != null -> "目录读取中断"
            progress.stopped -> if (progress.busy) "正在停止读取" else "已停止读取"
            progress.busy -> "读取本批照片信息"
            progress.hasMore -> "本批已加载，可继续加载"
            else -> "目录已更新"
        })
}
