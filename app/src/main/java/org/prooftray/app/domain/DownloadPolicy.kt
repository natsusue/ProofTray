package org.prooftray.app.domain

import org.prooftray.app.util.sha256Hex

enum class DownloadVariant { ORIGINAL, CAMERA_JPEG, CAMERA_JPEG_8MP }
enum class AutoDownloadKind { CAMERA_JPEG, JPEG, RAW, BOTH, SONY_SELECTED }

fun representationKey(originalKey: String, variant: DownloadVariant): String {
    if (variant == DownloadVariant.ORIGINAL) return originalKey
    if (variant == DownloadVariant.CAMERA_JPEG_8MP) return "$originalKey:camera-jpeg-8mp-v1".toByteArray().sha256Hex()
    return "$originalKey:camera-jpeg-v1".toByteArray().sha256Hex()
}

fun jpegRepresentationKey(asset: PhotoAsset): String = jpegRepresentationKey(asset, DownloadVariant.CAMERA_JPEG)

fun jpegRepresentationKey(asset: PhotoAsset, variant: DownloadVariant): String =
    representationKey(asset.cameraCaptureKey ?: asset.cameraFileKey ?: asset.id, variant)

/** Handles are only compared inside one live PTP session. A new connection always establishes a new baseline. */
class NewObjectTracker {
    private var known: MutableSet<Long>? = null
    private var revision: String? = null
    private val pending = linkedSetOf<Long>()
    val hasPending: Boolean get() = pending.isNotEmpty()
    fun nextBatch(limit: Int): List<Long> = pending.take(limit)
    var baselineReset: Boolean = false
        private set

    fun observe(handles: Set<Long>, sourceRevision: String = ""): List<Long> {
        val previous = known
        val replaced = sourceRevision.isEmpty() && !previous.isNullOrEmpty() && handles.isNotEmpty() && handles.none { it in previous }
        baselineReset = previous == null || revision != sourceRevision || replaced
        if (baselineReset) pending.clear() else {
            pending.retainAll(handles)
            pending.addAll(handles - previous.orEmpty())
        }
        known = handles.toMutableSet()
        revision = sourceRevision
        return pending.toList()
    }

    fun added(handle: Long, duringBaseline: Boolean = false) {
        if (known?.add(handle) == true || duringBaseline) pending.add(handle)
    }

    fun removed(handle: Long) {
        known?.remove(handle)
        pending.remove(handle)
    }

    fun acknowledge(handle: Long) { pending.remove(handle) }
}

fun acceptsAutoFormat(format: MediaFormat, kind: AutoDownloadKind): Boolean = when (kind) {
    AutoDownloadKind.JPEG -> format == MediaFormat.JPEG
    AutoDownloadKind.RAW -> format == MediaFormat.RAW
    AutoDownloadKind.SONY_SELECTED -> false // Only the camera's selection list determines membership.
    AutoDownloadKind.BOTH, AutoDownloadKind.CAMERA_JPEG -> format == MediaFormat.JPEG || format == MediaFormat.RAW
}
