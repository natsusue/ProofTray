package org.prooftray.app.camera.core.transfer

import org.prooftray.app.camera.UnsupportedCameraImage
import org.prooftray.app.data.PreviewImageInfo
import org.prooftray.app.domain.MediaFormat

internal fun portableFormat(bytes: ByteArray): MediaFormat {
    if (bytes.size !in 4..(16 * 1024 * 1024)) throw UnsupportedCameraImage("便携副本大小异常")
    return when (PreviewImageInfo.read(bytes)?.mimeType) {
        "image/jpeg" -> MediaFormat.JPEG
        "image/heic", "image/heif" -> MediaFormat.HEIF
        else -> throw UnsupportedCameraImage("相机未提供可识别的 JPEG 或 HEIF 副本")
    }
}
