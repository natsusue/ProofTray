package org.prooftray.app.camera

import org.prooftray.app.domain.PreviewDimensions

internal const val GET_THUMB = 0x100a

internal fun thumbnailRequest(handle: Long) = GET_THUMB to longArrayOf(handle)

internal data class CameraPreview(val bytes: ByteArray, val dimensions: PreviewDimensions, val operation: Int, val extension: String = "jpg")

internal data class PreviewPolicy(val interleaved: Boolean = false, val recoverOrientation: Boolean = false)

internal fun canTryAnotherPreview(response: Int): Boolean = response in setOf(0x2005, 0x200a, 0x2010, 0x201d, 0xa00f)
