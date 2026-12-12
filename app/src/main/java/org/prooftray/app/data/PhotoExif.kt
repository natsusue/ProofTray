package org.prooftray.app.data

import android.content.Context
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset

internal val basicExifTags = listOf(
    ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_LENS_MAKE, ExifInterface.TAG_LENS_MODEL,
    ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
    ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
    ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
    ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
    ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT
)

internal fun readImageExif(context: Context, uri: Uri): ExifInterface? = try {
    context.contentResolver.openInputStream(uri)?.use { ExifInterface(it) }
} catch (_: Exception) { null }

internal fun readImageExif(bytes: ByteArray): ExifInterface? = try { ExifInterface(bytes.inputStream()) } catch (_: Exception) { null }

internal fun readCaptureExif(context: Context, uri: Uri, format: MediaFormat,
    fallback: () -> ExifInterface? = { readImageExif(context, uri) }): ExifInterface? {
    if (format == MediaFormat.HEIF) {
        val embedded = try {
            withSeekablePhotoFile(context, uri) { NativeHeif.readExif(it) }?.let {
                ExifInterface(it.inputStream(), ExifInterface.STREAM_TYPE_EXIF_DATA_ONLY)
            }
        } catch (_: LinkageError) { null } catch (_: Exception) { null }
        if (embedded != null && (basicExifTags.any(embedded::hasAttribute) || embedded.hasAttribute(ExifInterface.TAG_GPS_LATITUDE))) return embedded
    }
    return fallback()
}

internal fun ExifInterface.positiveInt(tag: String): Int? = getAttributeInt(tag, -1).takeIf { it > 0 }
private fun ExifInterface.positiveDouble(tag: String): Double? = getAttributeDouble(tag, Double.NaN).takeIf { it.isFinite() && it > 0 }

/** Fill shooting fields only. A parser that returned just image geometry has no capture data to contribute. */
internal fun PhotoAsset.withCaptureExif(exif: ExifInterface?): PhotoAsset {
    if (exif == null) return this
    val make = exif.getAttribute(ExifInterface.TAG_MAKE)?.trim().orEmpty()
    val model = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim().orEmpty()
    val cameraName = if (model.startsWith(make, ignoreCase = true)) model else listOf(make, model).filter(String::isNotBlank).joinToString(" ")
    val lensName = exif.getAttribute(ExifInterface.TAG_LENS_MODEL)?.trim().orEmpty()
    val captured = exif.captureTime()
    val sensitivity = exif.positiveInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)
    val fNumber = exif.positiveDouble(ExifInterface.TAG_F_NUMBER)
    val shutter = exif.positiveDouble(ExifInterface.TAG_EXPOSURE_TIME)
    val focal = exif.positiveDouble(ExifInterface.TAG_FOCAL_LENGTH)
    if (cameraName.isBlank() && lensName.isBlank() && captured == null && sensitivity == null &&
        fNumber == null && shutter == null && focal == null) {
        return this
    }
    return copy(camera = camera.ifBlank { cameraName }, lens = lens.ifBlank { lensName }, capturedAtMillis = capturedAtMillis ?: captured,
        iso = iso ?: sensitivity, aperture = aperture ?: fNumber, exposureSeconds = exposureSeconds ?: shutter,
        focalLengthMm = focalLengthMm ?: focal, metadataComplete = true)
}

private fun ExifInterface.captureTime(): Long? {
    val original = getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.trim() ?: return null
    return runCatching {
        var date = LocalDateTime.parse(original, DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT))
        val subseconds = getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL)?.trim()?.takeWhile(Char::isDigit).orEmpty()
        if (subseconds.isNotEmpty()) date = date.withNano(subseconds.take(9).padEnd(9, '0').toInt())
        val offset = getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)?.trim()?.let { runCatching { ZoneOffset.of(it) }.getOrNull() }
        // EXIF without an offset is a floating camera time; interpret it in the phone's current zone, never use file mtime.
        if (offset != null) date.toInstant(offset).toEpochMilli() else date.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrNull()
}
