package org.prooftray.app.data

import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.PhotoAsset

/** Camera listings, previews and originals may each supply a different subset of the shooting fields. */
internal fun PhotoAsset.withMissingCaptureFrom(other: PhotoAsset): PhotoAsset = copy(
    camera = camera.ifBlank { other.camera }, lens = lens.ifBlank { other.lens }, capturedAtMillis = capturedAtMillis ?: other.capturedAtMillis,
    iso = iso ?: other.iso, aperture = aperture ?: other.aperture, exposureSeconds = exposureSeconds ?: other.exposureSeconds,
    focalLengthMm = focalLengthMm ?: other.focalLengthMm, metadataComplete = metadataComplete || other.metadataComplete
)

/** A preview can finish after a candidate was hidden or its list was cleared. */
internal fun mergeCameraPreview(previous: PhotoAsset?, preview: PhotoAsset): PhotoAsset? =
    previous?.let { mergeCameraAsset(it, preview.copy(inImportList = it.inImportList), resetQueued = false) }

/** Camera refreshes keep local files and user marks; only an explicit queue reset drops a queued marker. */
internal fun mergeCameraAsset(previous: PhotoAsset?, incoming: PhotoAsset, resetQueued: Boolean): PhotoAsset {
    if (previous == null) return incoming
    if (previous.downloadState == DownloadState.DOWNLOADED && incoming.downloadState != DownloadState.DOWNLOADED) {
        return previous.withMissingCaptureFrom(incoming).copy(inImportList = incoming.inImportList,
            cameraContentKey = previous.cameraContentKey ?: incoming.cameraContentKey,
            previewUri = incoming.previewUri ?: previous.previewUri, previewRevision = incoming.previewRevision ?: previous.previewRevision,
            sourceOrientation = previous.sourceOrientation ?: incoming.sourceOrientation)
    }
    val queued = previous.downloadState == DownloadState.QUEUED && incoming.downloadState == DownloadState.REMOTE && !resetQueued
    val keepGeometry = incoming.sourceOrientation == null && previous.sourceOrientation != null
    return incoming.withMissingCaptureFrom(previous).copy(rating = previous.rating, pickState = previous.pickState,
        tags = previous.tags, stackId = previous.stackId,
        sourceOrientation = incoming.sourceOrientation ?: previous.sourceOrientation,
        width = if (keepGeometry) previous.width ?: incoming.width else incoming.width,
        height = if (keepGeometry) previous.height ?: incoming.height else incoming.height,
        derivedFromId = if (previous.downloadState == DownloadState.DOWNLOADED) previous.derivedFromId else incoming.derivedFromId,
        companionOfId = if (previous.downloadState == DownloadState.DOWNLOADED) {
            previous.companionOfId ?: incoming.companionOfId
        } else incoming.companionOfId,
        downloadState = if (queued) DownloadState.QUEUED else incoming.downloadState,
        hiddenFromLibrary = previous.hiddenFromLibrary && incoming.downloadState != DownloadState.DOWNLOADED,
        previewUri = incoming.previewUri ?: previous.previewUri, previewRevision = incoming.previewRevision ?: previous.previewRevision)
}
