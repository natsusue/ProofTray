package org.prooftray.app.camera

import org.prooftray.app.domain.PreviewDimensions

internal const val GET_THUMB = 0x100a
internal const val GET_LARGE_THUMB = 0x90c4
internal const val GET_FHD_PICTURE = 0x920f
internal const val GET_LSS_IMAGE = 0x9522
internal const val GET_PARTIAL_SPECIFIC_THUMB = 0x9530

internal data class PreviewCommand(val operation: Int, val size: Int? = null) {
    fun parameters(handle: Long): LongArray {
        require(operation != GET_PARTIAL_SPECIFIC_THUMB) { "分段预览需要偏移和长度" }
        return if (size == null) longArrayOf(handle) else longArrayOf(handle, size.toLong(), 0)
    }
}

internal data class CameraPreview(val bytes: ByteArray, val dimensions: PreviewDimensions, val operation: Int, val extension: String = "jpg")

/** Use advertised Nikon operations and remember explicit rejection per session. */
internal fun previewCommands(detailed: Boolean, advertised: Set<Int>, nikon: Boolean, rejected: Set<Int>): List<PreviewCommand> {
    if (!nikon) return listOf(PreviewCommand(GET_THUMB)).filterNot { it.operation in rejected }
    val size = if (detailed) 3 else 1 // FULL_HD / VGA, supplied by the camera.
    val portable = PreviewCommand(GET_LSS_IMAGE, size)
    val partial = PreviewCommand(GET_PARTIAL_SPECIFIC_THUMB, size)
    val candidates = if (detailed) listOf(portable, partial, PreviewCommand(GET_LARGE_THUMB), PreviewCommand(GET_FHD_PICTURE))
        else listOf(PreviewCommand(GET_LARGE_THUMB), portable, partial, PreviewCommand(GET_FHD_PICTURE))
    return (candidates + PreviewCommand(GET_THUMB)).filter {
        it.operation !in rejected && (it.operation == GET_THUMB || it.operation in advertised)
    }
}

internal fun nikonPortableCommands(operations: Set<Int>, preferPartial: Boolean, eightMp: Boolean = false): List<PreviewCommand> {
    val size = if (eightMp) 4 else 3
    val whole = PreviewCommand(GET_LSS_IMAGE, size)
    val partial = PreviewCommand(GET_PARTIAL_SPECIFIC_THUMB, size)
    val order = if (preferPartial) listOf(partial, whole) else listOf(whole, partial)
    return order.filter { it.operation in operations }
}

internal fun canTryAnotherPreview(response: Int): Boolean = response in setOf(0x2005, 0x200a, 0x2010, 0x201d, 0xa00f)
