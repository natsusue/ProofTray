package org.prooftray.app.camera

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A PTP handle is valid only in its current session. The card directory may not have reached the user's page yet. */
internal class CameraFileChanged(message: String) : IOException(message)

/** Waiting for a live selection or a known source is distinct from a file that the user needs to choose again. */
internal fun CameraDownload.awaitSource(): CameraDownload {
    val selection = photo.sonySelection != null
    val identifiable = !photo.cameraIdentity.startsWith("session:") && photo.cameraIdentity.isNotBlank()
    val confirm = identifiable && !selection && !automatic && photo.sonyVersion != null && preparedBytes == 0L
    val reason = when {
        !identifiable -> "机身没有提供可复核的标识，请在新连接的目录中重新选择"
        selection -> "等待机身重新发送本批选片"
        confirm -> "重连后请确认继续本批手机选片"
        else -> "连接已断开，等待原机身和文件复核"
    }
    return copy(status = DownloadStatus.WAITING, received = syncedBytes, resumeOnConnect = identifiable && !selection && !confirm,
        confirmResume = confirm, message = reason)
}

/** Keep only the last durable byte count. A retry must reconcile any output before writing again. */
internal fun CameraDownload.afterJournalFailure(cancelled: Boolean): CameraDownload = copy(
    status = if (cancelled) DownloadStatus.CANCELLED else DownloadStatus.WAITING,
    received = syncedBytes, cancelRequested = cancelled, resumeOnConnect = false, protectedOutput = outputUri != null,
    message = "未能保存导入进度，请检查手机剩余空间后重试"
)

internal fun validateCameraFile(recorded: RemotePhoto, current: RemotePhoto, recovering: Boolean) {
    val before = recorded.asset
    val after = current.asset
    if (recorded.sonyVersion != null && recorded.sonyVersion != current.sonyVersion) {
        throw CameraFileChanged("索尼目录管理版本已变化，请重新选择照片")
    }
    if (recorded.cameraIdentity != current.cameraIdentity || recorded.storage != current.storage ||
        before.id != after.id || before.name != after.name || before.sizeBytes != after.sizeBytes ||
        before.cameraFileKey != after.cameraFileKey || recorded.captured != current.captured ||
        (before.cameraContentKey != null && before.cameraContentKey != after.cameraContentKey) ||
        recorded.sonySelection != current.sonySelection || (recorded.volume != null && recorded.volume != current.volume)) {
        throw CameraFileChanged("相机、存储卡或原文件已变化，未使用原断点")
    }
    if (recovering && (current.cameraIdentity.startsWith("session:") ||
            (recorded.sonySelection == null && (before.cameraFileKey == null || recorded.captured.isBlank())))) {
        throw CameraFileChanged("缺少可复核的机身或拍摄信息，请在当前目录重新确认文件")
    }
}

/** A newly enumerated file must not replace the identity saved with the previous checkpoint. */
internal fun RemotePhoto.matchesOffer(other: RemotePhoto): Boolean {
    if (cameraIdentity != other.cameraIdentity || storage != other.storage || captured != other.captured ||
        asset.id != other.asset.id || asset.cameraFileKey != other.asset.cameraFileKey || asset.sizeBytes != other.asset.sizeBytes ||
        asset.name != other.asset.name || sonyVersion != other.sonyVersion ||
        (asset.cameraContentKey != null && asset.cameraContentKey != other.asset.cameraContentKey)) return false
    if (sonySelection == other.sonySelection) return true
    return sonySelection != null && other.sonySelection != null && (asset.cameraContentKey != null || captured.isNotBlank())
}

/** Only the volume label is relevant. Free capacity and the number of remaining shots change during a transfer. */
internal fun ptpVolumeLabel(bytes: ByteArray): String? {
    if (bytes.size < 28) return null
    val source = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    source.position(26)
    fun string(): String? {
        if (!source.hasRemaining()) return null
        val length = (source.get().toInt() and 255) * 2
        if (length > source.remaining()) return null
        return ByteArray(length).also { source.get(it) }.toString(Charsets.UTF_16LE).trimEnd('\u0000').trim()
    }
    string() ?: return null
    return string()?.takeIf { it.isNotBlank() }
}
