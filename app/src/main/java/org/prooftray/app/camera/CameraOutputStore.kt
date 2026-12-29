package org.prooftray.app.camera

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.system.ErrnoException
import android.system.Os
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import org.prooftray.app.data.GalleryPublisher
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.jpegRepresentationKey
import org.prooftray.app.domain.photoMimeType
import org.prooftray.app.domain.representationKey

internal class CameraOutputException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Only a fresh pending row can be opened for a new write. Existing checkpoints need non-truncating access. */
internal enum class CameraOutputAccess {
    INSPECT, CREATE, RESUME;

    fun mode(pending: Boolean): String {
        if (this == INSPECT) return "r"
        if (!pending) throw CameraOutputException("相册已发布该文件，仅允许核对导入记录")
        return if (this == CREATE) "w" else "rw"
    }
}

private const val NIKON_FREE_BYTES = 100L * 1024 * 1024

internal fun checkCameraOutputSpace(make: CameraMake, available: Long, expected: Long, existing: Long) {
    if (existing >= expected || available < 0) return
    val remaining = expected - existing
    if (make == CameraMake.NIKON && available - remaining < NIKON_FREE_BYTES) {
        throw CameraOutputException("手机空间不足，尼康照片保存后需保留 100 MiB，请腾出空间后重试")
    }
    if (available <= remaining) throw CameraOutputException("手机空间不足，请腾出空间后重试")
}

internal fun CameraDownload.outputAsset(): PhotoAsset {
    val source = photo.asset
    if (variant == DownloadVariant.ORIGINAL) return source
    val size = if (variant == DownloadVariant.CAMERA_JPEG_8MP) "8M" else "2M"
    val stem = source.name.substringBeforeLast('.').replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80)
    val key = jpegRepresentationKey(source, variant)
    val extension = if (portableFormat == MediaFormat.HEIF) "heif" else "jpg"
    return source.copy(id = key, name = "${stem}_ProofTray_$size.$extension", format = portableFormat, cameraFileKey = key,
        cameraContentKey = source.cameraContentKey?.let { representationKey(it, variant) },
        inImportList = false, previewUri = null, hiddenFromLibrary = false, derivedFromId = null, companionOfId = source.id)
}

internal data class CameraOutput(val uri: Uri, val stamp: String, val pending: Boolean, val bytes: Long)

/** The older external collection URI and external_primary may address the same MediaStore row. */
internal fun cameraOutputId(uri: String?): Long? = uri?.substringBefore('?')?.trimEnd('/')?.substringAfterLast('/')?.toLongOrNull()

/** The journal is an address book, never proof that a MediaStore row is writable. */
internal class CameraOutputStore(context: Context, private val gallery: GalleryPublisher) {
    private val resolver = context.applicationContext.contentResolver
    private val owner = context.packageName
    private val projection = buildList {
        add(MediaColumns.IS_PENDING)
        add(MediaColumns.OWNER_PACKAGE_NAME)
        add(MediaColumns.RELATIVE_PATH)
        add(MediaColumns.DISPLAY_NAME)
        add(MediaColumns.DATE_ADDED)
        if (Build.VERSION.SDK_INT >= 30) add(MediaColumns.GENERATION_ADDED)
        add(MediaColumns.SIZE)
    }.toTypedArray()

    fun create(task: CameraDownload): CameraOutput {
        check(task.outputUri == null)
        val file = task.outputAsset()
        val uri = resolver.insert(GalleryPublisher.collection, ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, file.name)
            put(MediaColumns.MIME_TYPE, requireNotNull(photoMimeType(file.name)) { "无法确定机身文件格式" })
            put(MediaColumns.RELATIVE_PATH, GalleryPublisher.relativePath)
            put(MediaColumns.IS_PENDING, 1)
        }) ?: throw CameraOutputException("无法创建相册待写入文件")
        // The pending row can exist before its file. The transfer itself owns the first open.
        val row = metadata(task, uri)
        if (!row.pending || row.bytes > 0L) unverified()
        return row
    }

    private fun metadata(task: CameraDownload, inserted: Uri? = null): CameraOutput {
        val uri = inserted ?: Uri.parse(requireNotNull(task.outputUri))
        val collection = uri.buildUpon().path(uri.path?.substringBeforeLast('/')).build()
        if ((collection != GalleryPublisher.collection && collection != MediaStore.Images.Media.EXTERNAL_CONTENT_URI) ||
            uri.lastPathSegment?.toLongOrNull()?.let { it > 0 } != true) unverified()
        return resolver.query(uri, projection, null, null, null)?.use { cursor ->
            // SIZE may be null until a pending file is closed. Only the descriptor proves how many bytes exist.
            val sizeIndex = projection.lastIndex
            if (!cursor.moveToFirst() || (0 until sizeIndex).any { cursor.isNull(it) }) unverified()
            if (cursor.getString(1) != owner || cursor.getString(2).trimEnd('/') != GalleryPublisher.relativePath) unverified()
            val added = cursor.getLong(4)
            val generation = if (Build.VERSION.SDK_INT >= 30) cursor.getLong(5) else 0L
            val stamp = "$added/$generation"
            if (task.outputStamp != null && task.outputStamp != stamp) unverified()
            if (inserted == null && task.outputStamp == null && !matchesCameraOutputName(task.outputAsset().name, cursor.getString(3))) unverified()
            val pending = when (cursor.getInt(0)) { 1 -> true; 0 -> false; else -> unverified() }
            CameraOutput(uri, stamp, pending, if (cursor.isNull(sizeIndex)) 0L else cursor.getLong(sizeIndex))
        } ?: unverified()
    }

    fun inspect(task: CameraDownload): CameraOutput {
        val row = metadata(task)
        val length = open(row, CameraOutputAccess.INSPECT).use { it.statSize }
        if (length < 0) unverified()
        return row.copy(bytes = length)
    }

    private fun open(row: CameraOutput, access: CameraOutputAccess): ParcelFileDescriptor = try {
        resolver.openFileDescriptor(row.uri, access.mode(row.pending)) ?: unverified()
    } catch (error: FileNotFoundException) {
        throw CameraOutputException("无法打开手机相册中的导入文件，请检查存储状态后重试", error)
    }

    fun pending(task: CameraDownload): CameraOutput {
        val output = inspect(task)
        if (!output.pending) throw CameraOutputException("相册已发布该文件，仅允许核对导入记录")
        return output
    }

    fun openPending(task: CameraDownload, creating: Boolean = false): ParcelFileDescriptor {
        val row = metadata(task)
        if (creating && (row.bytes > 0L || task.syncedBytes != 0L || task.preparedBytes != 0L)) unverified()
        val descriptor = open(row, if (creating) CameraOutputAccess.CREATE else CameraOutputAccess.RESUME)
        return try {
            val current = metadata(task)
            if (!current.pending || current.stamp != row.stamp) unverified()
            if (creating && descriptor.statSize > 0L) unverified()
            descriptor
        } catch (failure: Exception) {
            descriptor.close()
            throw failure
        }
    }

    /** Use the actual output volume. Providers without filesystem statistics still report errors during write or sync. */
    fun checkSpace(output: FileOutputStream, task: CameraDownload, make: CameraMake) {
        val stat = try { Os.fstatvfs(output.fd) } catch (_: ErrnoException) { return }
        if (stat.f_blocks <= 0 || stat.f_bavail < 0 || stat.f_bsize <= 0 || stat.f_bavail > Long.MAX_VALUE / stat.f_bsize) return
        checkCameraOutputSpace(make, stat.f_bavail * stat.f_bsize, task.expectedBytes, output.channel.size())
    }

    fun readPending(task: CameraDownload): ParcelFileDescriptor {
        val row = metadata(task)
        if (!row.pending) unverified()
        return open(row, CameraOutputAccess.INSPECT)
    }

    private fun condition(row: CameraOutput): Pair<String, Array<String>> {
        val where = "${MediaColumns.IS_PENDING} = 1 AND ${MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaColumns.DATE_ADDED} = ?"
        val args = arrayOf(owner, row.stamp.substringBefore('/'))
        return if (Build.VERSION.SDK_INT >= 30) "$where AND ${MediaColumns.GENERATION_ADDED} = ?" to (args + row.stamp.substringAfter('/'))
        else where to args
    }

    fun publish(task: CameraDownload, row: CameraOutput) {
        check(row.pending && task.outputUri == row.uri.toString() && (task.outputStamp == null || task.outputStamp == row.stamp))
        if (row.bytes <= 0 || row.bytes != task.preparedBytes) throw CameraOutputException("待发布照片长度已变化，已保留文件")
        val (where, args) = condition(row)
        gallery.publish(row.uri, where, args)
    }

    /** Called only from an explicit cancellation confirmed in the task UI. */
    fun removeConfirmedPending(task: CameraDownload) {
        check(task.cancelRequested && task.status == DownloadStatus.CANCELLED)
        val row = pending(task)
        val (where, args) = condition(row)
        if (resolver.delete(row.uri, where, args) != 1) unverified()
    }

    private fun unverified(): Nothing = throw CameraOutputException("无法确认相册文件仍属于此任务，已保留原文件")
}

/** Older journals do not store the MediaStore generation. Accept the original name or a system collision suffix. */
internal fun matchesCameraOutputName(expected: String, actual: String): Boolean {
    val name = actual.replaceFirst(Regex("^\\.pending-[0-9]+-"), "")
    if (name == expected) return true
    val stem = Regex.escape(expected.substringBeforeLast('.'))
    val extension = Regex.escape(expected.substringAfterLast('.', ""))
    return Regex("$stem \\([0-9]+\\)\\.$extension").matches(name)
}
