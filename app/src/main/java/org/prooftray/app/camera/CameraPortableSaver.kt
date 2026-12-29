package org.prooftray.app.camera

import android.content.Context
import androidx.exifinterface.media.ExifInterface
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.data.PreviewImageInfo
import org.prooftray.app.data.SourceOrientation
import org.prooftray.app.data.orientationTag
import org.prooftray.app.data.previewOrientation
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat

internal class UnsupportedCameraImage(message: String) : IOException(message)

internal fun portableFormat(bytes: ByteArray): MediaFormat {
    if (bytes.size !in 4..(16 * 1024 * 1024)) throw UnsupportedCameraImage("便携副本大小异常")
    return when (PreviewImageInfo.read(bytes)?.mimeType) {
        "image/jpeg" -> MediaFormat.JPEG
        "image/heic", "image/heif" -> MediaFormat.HEIF
        else -> throw UnsupportedCameraImage("相机未提供可识别的 JPEG 或 HEIF 副本")
    }
}

/** Write only the pending copy. The queue owns publication and import history for both transports. */
internal class CameraPortableSaver(context: Context, private val outputs: CameraOutputStore) {
    private val repository = PhotoRepository.get(context)

    suspend fun write(stream: FileOutputStream, bytes: ByteArray, cancelled: () -> Boolean) {
        currentCoroutineContext().ensureActive()
        if (cancelled()) throw CancellationException("已取消照片导入")
        if (stream.channel.size() > 0) stream.channel.truncate(0)
        var offset = 0
        while (offset < bytes.size) {
            currentCoroutineContext().ensureActive()
            if (cancelled()) throw CancellationException("已取消照片导入")
            val count = minOf(128 * 1024, bytes.size - offset)
            stream.write(bytes, offset, count)
            offset += count
        }
        stream.fd.sync()
        check(stream.channel.size() == bytes.size.toLong()) { "照片尚未写入完整" }
    }

    suspend fun finish(task: CameraDownload, bytes: ByteArray, cancelled: () -> Boolean,
        readSourceGeometry: (suspend () -> SourceOrientation?)? = null): Long {
        currentCoroutineContext().ensureActive()
        if (cancelled()) throw CancellationException("已取消照片导入")
        if (task.variant == DownloadVariant.ORIGINAL || task.portableFormat == MediaFormat.HEIF) return bytes.size.toLong()
        val dimensions = checkNotNull(PreviewImageInfo.read(bytes)).dimensions
        var source = repository.recoverSourceOrientation(task.photo.asset)
        val own = runCatching { ExifInterface(bytes.inputStream()).orientationTag() }.getOrNull()
        if (source.sourceOrientation == null && (own ?: 0) !in 2..4 && readSourceGeometry != null) {
            // The JPEG is complete. A disconnect during the optional metadata read must not discard it.
            val geometry = try { readSourceGeometry() } catch (_: IOException) { null }
            if (geometry != null) source = geometry.applyTo(source)
        }
        if (source.sourceOrientation != null && source.sourceOrientation != ExifInterface.ORIENTATION_NORMAL) {
            val tag = previewOrientation(own, source.sourceOrientation, dimensions.width, dimensions.height, source.width, source.height)
            if (tag != (own ?: ExifInterface.ORIENTATION_NORMAL)) {
                val output = outputs.openPending(task)
                output.use { descriptor ->
                    ExifInterface(descriptor.fileDescriptor).apply {
                        setAttribute(ExifInterface.TAG_ORIENTATION, tag.toString())
                        saveAttributes()
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        if (cancelled()) throw CancellationException("已取消照片导入")
        return outputs.pending(task).bytes.also { check(it > 0L) { "便携副本尚未写入" } }
    }
}
