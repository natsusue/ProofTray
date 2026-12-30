package org.prooftray.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.Closeable
import java.io.IOException
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.prooftray.app.domain.DetailWindow
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PreviewDimensions

/** A decoder belongs to one visible photo. Rendered bitmaps may still be referenced by Compose after this is closed. */
internal class PhotoDetailSource private constructor(
    val size: PreviewDimensions, val bitmap: Bitmap?, private val decoder: BitmapRegionDecoder?,
    private val orientation: Int = 1, private val adobeRgb: Boolean = false, private val platform: ImageDecoder.Source? = null
) : Closeable {
    fun read(window: DetailWindow): Bitmap {
        if (platform != null) return readHeif(platform, window)
        val reader = checkNotNull(decoder)
        val area = window.area.encoded(PreviewDimensions(reader.width, reader.height), orientation)
        val options = BitmapFactory.Options().apply {
            inSampleSize = window.sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val image = reader.decodeRegion(Rect(area.left, area.top, area.right, area.bottom), options)
            ?: throw IOException("无法读取原片细节")
        if (adobeRgb && image.colorSpace?.isSrgb == true) image.setColorSpace(ColorSpace.get(ColorSpace.Named.ADOBE_RGB))
        if (orientation == 1) return image
        val matrix = PreviewBitmapDecoder.orientationMatrix(orientation)
        val oriented = Bitmap.createBitmap(image, 0, 0, image.width, image.height, matrix, true)
        if (oriented !== image) image.recycle()
        return oriented
    }

    private fun readHeif(input: ImageDecoder.Source, window: DetailWindow): Bitmap = ImageDecoder.decodeBitmap(input) { decoder, info, _ ->
        // ImageDecoder applies the container's orientation and expects crop coordinates after sampling.
        check(info.size.width == size.width && info.size.height == size.height)
        val sample = window.sample
        fun end(value: Int) = (value + sample - 1) / sample
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        if (sample > 1) decoder.setTargetSize(end(size.width), end(size.height))
        val area = window.area
        decoder.setCrop(Rect(area.left / sample, area.top / sample, end(area.right), end(area.bottom)))
    }

    override fun close() { decoder?.recycle() }

    companion object {
        private val fullDecode = Mutex()

        suspend fun open(context: Context, asset: PhotoAsset, temporary: Boolean, panels: Int): PhotoDetailSource {
            val uri = Uri.parse(asset.uri)
            val raw = asset.format == MediaFormat.RAW
            if (raw && !temporary && localRawUri(context, asset) == null) throw IOException("原片暂不可用")
            val geometry = if (raw) localRawGeometry(context, uri) else null
            val candidate = if (raw) {
                RawPreviewExtractor.load(context, asset, PhotoPreviewLoader.sourceIdentity(context, asset), cache = !temporary)
            } else PreviewCandidate.fromUri(context, asset.uri, PreviewOrigin.ORIGINAL)
            currentCoroutineContext().ensureActive()
            if (candidate != null && candidate.info.mimeType.startsWith("image/hei")) {
                val display = try { HeifBitmapDecoder.probe(context, uri)?.dimensions } catch (_: IOException) { null }
                return PhotoDetailSource(display ?: candidate.info.dimensions, null, null,
                    platform = ImageDecoder.createSource(context.contentResolver, uri))
            }
            val source = candidate?.let { regions(context, it, asset, geometry) }
            // Many RAW files already contain a camera-rendered, full-resolution JPEG. Preserve its look when possible.
            val originalEdge = maxOf(geometry?.displayWidth ?: 0, geometry?.displayHeight ?: 0, asset.width ?: 0, asset.height ?: 0)
            if (source != null && (!raw || source.size.longestEdge >= fallbackEdge(panels) ||
                    (originalEdge > 3072 && source.size.longestEdge >= originalEdge * 0.95f))) return source

            return try {
                val full = fallback(context, asset, panels)
                if (source != null && !full.size.improves(source.size)) {
                    full.bitmap?.recycle()
                    source
                } else {
                    source?.close()
                    full
                }
            } catch (stop: CancellationException) {
                source?.close()
                throw stop
            } catch (error: Exception) {
                source ?: throw error
            } catch (error: OutOfMemoryError) {
                source ?: throw error
            }
        }

        // Some formats require a full development. Divide the output budget across all visible comparison panels.
        private fun fallbackEdge(panels: Int): Int {
            val pixels = minOf(22_000_000L, Runtime.getRuntime().maxMemory() / 10) / panels.coerceIn(1, 4)
            return sqrt(pixels.toDouble()).toInt()
        }

        suspend fun fallback(context: Context, asset: PhotoAsset, panels: Int): PhotoDetailSource = fullDecode.withLock {
            currentCoroutineContext().ensureActive()
            val bitmap = PhotoRenderer.decode(context, asset, fallbackEdge(panels), mutable = false)
            PhotoDetailSource(PreviewDimensions(bitmap.width, bitmap.height), bitmap, null)
        }

        @Suppress("DEPRECATION") // The two-argument factory is also available on Android 10 and 11.
        private fun regions(
            context: Context, candidate: PreviewCandidate, asset: PhotoAsset, geometry: SourceOrientation?
        ): PhotoDetailSource? {
            val data = candidate.input
            val resolver = context.contentResolver
            val reader = try {
                when (data) {
                    is PreviewInput.ImageUri -> resolver.openInputStream(data.uri)?.use { BitmapRegionDecoder.newInstance(it, false) }
                    is PreviewInput.Thumbnail -> if (data.compressed) BitmapRegionDecoder.newInstance(data.bytes, 0, data.bytes.size, false) else null
                }
            } catch (_: IOException) { null } ?: return null
            try {
                val own = when (data) {
                    is PreviewInput.ImageUri -> readImageExif(context, data.uri)?.orientationTag()
                    is PreviewInput.Thumbnail -> data.orientation ?: readImageExif(data.bytes)?.orientationTag()
                }
                val tag = if (candidate.origin == PreviewOrigin.ORIGINAL) own ?: asset.sourceOrientation ?: 1
                else previewOrientation(own, geometry?.tag ?: asset.sourceOrientation, reader.width, reader.height,
                    geometry?.displayWidth ?: asset.width, geometry?.displayHeight ?: asset.height)
                val size = if (tag >= 5) PreviewDimensions(reader.height, reader.width) else PreviewDimensions(reader.width, reader.height)
                val adobe = candidate.info.cameraColorSpace == 2 && when (data) {
                    is PreviewInput.ImageUri -> resolver.openInputStream(data.uri)?.use(::jpegHasIccProfile) == false
                    is PreviewInput.Thumbnail -> jpegHasIccProfile(data.bytes.inputStream()) == false
                }
                return PhotoDetailSource(size, null, reader, tag, adobe)
            } catch (error: Throwable) {
                reader.recycle()
                throw error
            }
        }
    }
}
