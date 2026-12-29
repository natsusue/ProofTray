package org.prooftray.app.camera.core.storage

import androidx.exifinterface.media.ExifInterface
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.prooftray.app.camera.core.transfer.BufferedImage
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.data.PreviewImageInfo
import org.prooftray.app.data.SourceOrientation
import org.prooftray.app.data.orientationTag
import org.prooftray.app.data.previewOrientation
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat

/** The producer has already resolved the delivered size and format. Optional remote geometry is supplied by the owner. */
internal class PortablePhotos(private val repository: PhotoRepository, private val files: PhotoFiles) {
    fun delivery(
        task: TransferTask, bytes: ByteArray, variant: DownloadVariant, format: MediaFormat, reserveBytes: Long,
        geometry: (suspend () -> SourceOrientation?)? = null
    ): Delivery {
        val delivery = Delivery(BufferedImage(bytes), variant, format, reserveBytes)
        if (variant == DownloadVariant.ORIGINAL || format == MediaFormat.HEIF) return delivery
        return delivery.copy(afterClose = finish@{ row ->
            val dimensions = checkNotNull(PreviewImageInfo.read(bytes)).dimensions
            var source = repository.recoverSourceOrientation(task.photo.asset)
            val own = runCatching { ExifInterface(bytes.inputStream()).orientationTag() }.getOrNull()
            if (source.sourceOrientation == null && (own ?: 0) !in 2..4 && geometry != null) {
                val header = try { geometry() } catch (_: IOException) { null } catch (_: CancellationException) { null }
                if (header != null) source = header.applyTo(source)
            }
            if (source.sourceOrientation != null && source.sourceOrientation != ExifInterface.ORIENTATION_NORMAL) {
                val tag = previewOrientation(own, source.sourceOrientation, dimensions.width, dimensions.height, source.width, source.height)
                if (tag != (own ?: ExifInterface.ORIENTATION_NORMAL)) {
                    files.setOrientation(row, tag)
                    return@finish files.inspect(task.copy(output = task.output.copy(uri = row.uri, stamp = row.stamp))).bytes
                }
            }
            row.bytes
        })
    }
}
