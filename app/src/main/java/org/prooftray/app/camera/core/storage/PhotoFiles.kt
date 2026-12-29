package org.prooftray.app.camera.core.storage

import java.io.Closeable
import java.io.IOException
import org.prooftray.app.camera.CameraOutputException
import org.prooftray.app.camera.core.transfer.FileSink
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.jpegRepresentationKey
import org.prooftray.app.domain.representationKey

/** No row on a mounted volume. Access failures and identity mismatches must not be classified as missing. */
internal class MissingOutput : IOException("未找到原相册条目")

internal data class OutputRow(val uri: String, val stamp: String, val pending: Boolean, val bytes: Long)

/** Only a new insertion yields this single-use capability. A journal URI can never be converted to one. */
internal class NewPhoto(val row: OutputRow) {
    private var opened = false

    @Synchronized fun take(): OutputRow {
        check(!opened && row.pending && row.bytes == 0L) { "相册条目不是本次新建的空文件" }
        opened = true
        return row
    }
}

internal interface PhotoWriter : Closeable, FileSink {
    val availableBytes: Long?
}

/** A published row has no path to a writable stream. Existing files are always inspected before resume. */
internal interface PhotoFiles {
    fun create(asset: PhotoAsset): NewPhoto
    fun openNew(photo: NewPhoto): PhotoWriter
    fun inspect(task: TransferTask): OutputRow
    fun openExisting(row: OutputRow): PhotoWriter
    fun read(row: OutputRow, offset: Long, count: Int): ByteArray
    fun setOrientation(row: OutputRow, tag: Int)
    fun publish(row: OutputRow)
    fun removeConfirmed(row: OutputRow)
}

internal fun TransferTask.outputAsset(): PhotoAsset {
    val source = photo.asset
    if (variant == DownloadVariant.ORIGINAL) return source
    val size = if (variant == DownloadVariant.CAMERA_JPEG_8MP) "8M" else "2M"
    val stem = source.name.substringBeforeLast('.').replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80)
    val key = jpegRepresentationKey(source, variant)
    val format = output.format
    val extension = if (format == MediaFormat.HEIF) "heif" else "jpg"
    return source.copy(id = key, name = "${stem}_ProofTray_$size.$extension", format = format, cameraFileKey = key,
        cameraContentKey = source.cameraContentKey?.let { representationKey(it, variant) },
        inImportList = false, previewUri = null, hiddenFromLibrary = false, derivedFromId = null, companionOfId = source.id)
}

/** Some providers report no filesystem statistics. In that case the write and fsync are authoritative. */
internal fun checkSpace(available: Long?, expected: Long, existing: Long, reserve: Long) {
    require(expected > 0 && existing >= 0 && reserve >= 0)
    if (existing >= expected || available == null || available < 0) return
    if (available - (expected - existing) < reserve) {
        val detail = if (reserve >= 1024 * 1024) "，保存后需保留 ${reserve / (1024 * 1024)} MiB" else ""
        throw CameraOutputException("手机空间不足$detail，请腾出空间后重试")
    }
}

/** external and external_primary can address the same MediaStore row. */
internal fun cameraOutputId(uri: String?): Long? = uri?.substringBefore('?')?.trimEnd('/')?.substringAfterLast('/')?.toLongOrNull()

/** Older journals do not store the MediaStore generation. Accept the original name or a system collision suffix. */
internal fun matchesCameraOutputName(expected: String, actual: String): Boolean {
    val name = actual.replaceFirst(Regex("^\\.pending-[0-9]+-"), "")
    if (name == expected) return true
    val stem = Regex.escape(expected.substringBeforeLast('.'))
    val extension = Regex.escape(expected.substringAfterLast('.', ""))
    return Regex("$stem \\([0-9]+\\)\\.$extension").matches(name)
}
