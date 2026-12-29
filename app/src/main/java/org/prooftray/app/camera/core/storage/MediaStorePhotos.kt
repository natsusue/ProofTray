package org.prooftray.app.camera.core.storage

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.system.ErrnoException
import android.system.Os
import androidx.exifinterface.media.ExifInterface
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import org.prooftray.app.camera.CameraOutputException
import org.prooftray.app.camera.core.transfer.localFileOperation
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.data.GalleryPublisher
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.photoMimeType

internal class MediaStorePhotos(context: Context, private val gallery: GalleryPublisher) : PhotoFiles {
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

    override fun create(asset: PhotoAsset): NewPhoto {
        val uri = resolver.insert(GalleryPublisher.collection, ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, asset.name)
            put(MediaColumns.MIME_TYPE, requireNotNull(photoMimeType(asset.name)) { "无法确定机身文件格式" })
            put(MediaColumns.RELATIVE_PATH, GalleryPublisher.relativePath)
            put(MediaColumns.IS_PENDING, 1)
        }) ?: throw CameraOutputException("无法创建相册待写入文件")
        // On some devices only the row exists until openNew writes the first byte.
        val row = metadata(uri)
        if (!row.pending || row.bytes > 0) unverified()
        return NewPhoto(row)
    }

    override fun openNew(photo: NewPhoto): PhotoWriter = Writer(writable(photo.take(), "w"))

    override fun openExisting(row: OutputRow): PhotoWriter = Writer(writable(row, "rw"))

    override fun inspect(task: TransferTask): OutputRow {
        val uri = Uri.parse(requireNotNull(task.output.uri))
        val expectedName = if (task.output.stamp == null) task.outputAsset().name else null
        val row = metadata(uri, task.output.stamp, expectedName)
        val length = open(uri, "r").use { it.statSize }
        if (length < 0) unverified()
        return row.copy(bytes = length)
    }

    private fun metadata(uri: Uri, expectedStamp: String? = null, expectedName: String? = null): OutputRow {
        val collection = uri.buildUpon().path(uri.path?.substringBeforeLast('/')).build()
        if ((collection != GalleryPublisher.collection && collection != MediaStore.Images.Media.EXTERNAL_CONTENT_URI) ||
            uri.lastPathSegment?.toLongOrNull()?.let { it > 0 } != true) unverified()
        return resolver.query(uri, projection, null, null, null)?.use { cursor ->
            val sizeIndex = projection.lastIndex
            if (!cursor.moveToFirst()) {
                if (collection == GalleryPublisher.collection && Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED) {
                    throw MissingOutput()
                }
                unverified()
            }
            if ((0 until sizeIndex).any { cursor.isNull(it) }) unverified()
            if (cursor.getString(1) != owner || cursor.getString(2).trimEnd('/') != GalleryPublisher.relativePath) unverified()
            val added = cursor.getLong(4)
            val generation = if (Build.VERSION.SDK_INT >= 30) cursor.getLong(5) else 0L
            val stamp = "$added/$generation"
            if (expectedStamp != null && expectedStamp != stamp) unverified()
            if (expectedName != null && !matchesCameraOutputName(expectedName, cursor.getString(3))) unverified()
            val pending = when (cursor.getInt(0)) { 1 -> true; 0 -> false; else -> unverified() }
            val reported = if (cursor.isNull(sizeIndex)) 0L else cursor.getLong(sizeIndex).coerceAtLeast(0)
            OutputRow(uri.toString(), stamp, pending, reported)
        } ?: unverified()
    }

    private fun open(uri: Uri, mode: String): ParcelFileDescriptor = try {
        resolver.openFileDescriptor(uri, mode) ?: unverified()
    } catch (error: FileNotFoundException) {
        throw CameraOutputException("无法打开手机相册中的导入文件，请检查存储状态后重试", error)
    }

    private fun pending(row: OutputRow): Uri {
        val uri = Uri.parse(row.uri)
        if (!row.pending || !metadata(uri, row.stamp).pending) unverified()
        return uri
    }

    private fun writable(row: OutputRow, mode: String): ParcelFileDescriptor {
        val uri = pending(row)
        val fd = open(uri, mode)
        return try {
            pending(row)
            val actual = fd.statSize
            if (actual != row.bytes && !(mode == "w" && actual < 0L)) unverified()
            fd
        } catch (failure: Exception) {
            fd.close()
            throw failure
        }
    }

    override fun read(row: OutputRow, offset: Long, count: Int): ByteArray {
        require(count > 0 && offset >= 0 && count <= row.bytes - offset)
        return ParcelFileDescriptor.AutoCloseInputStream(open(pending(row), "r")).use { local ->
            val data = ByteBuffer.allocate(count)
            local.channel.position(offset)
            while (data.hasRemaining()) {
                if (local.channel.read(data) <= 0) throw CameraOutputException("未完成副本比记录的断点短")
            }
            data.array()
        }
    }

    override fun setOrientation(row: OutputRow, tag: Int) {
        writable(row, "rw").use { descriptor ->
            ExifInterface(descriptor.fileDescriptor).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, tag.toString())
                saveAttributes()
            }
            // EXIF can rewrite the JPEG after the payload stream's fsync.
            descriptor.fileDescriptor.sync()
        }
    }

    private fun condition(row: OutputRow): Pair<String, Array<String>> {
        val where = "${MediaColumns.IS_PENDING} = 1 AND ${MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaColumns.DATE_ADDED} = ?"
        val args = arrayOf(owner, row.stamp.substringBefore('/'))
        return if (Build.VERSION.SDK_INT >= 30) "$where AND ${MediaColumns.GENERATION_ADDED} = ?" to (args + row.stamp.substringAfter('/'))
        else where to args
    }

    override fun publish(row: OutputRow) {
        val (where, args) = condition(row)
        gallery.publish(pending(row), where, args)
    }

    override fun removeConfirmed(row: OutputRow) {
        val (where, args) = condition(row)
        if (resolver.delete(pending(row), where, args) != 1) unverified()
    }

    private fun unverified(): Nothing = throw CameraOutputException("无法确认相册文件仍属于此任务，已保留原文件")

    private class Writer(fd: ParcelFileDescriptor) : PhotoWriter {
        override val stream = ParcelFileDescriptor.AutoCloseOutputStream(fd)
        override val length: Long get() = localFileOperation("读取已写入字节数") { stream.channel.size() }
        override val availableBytes: Long? get() {
            val stat = try { Os.fstatvfs(stream.fd) } catch (_: ErrnoException) { return null }
            if (stat.f_blocks <= 0 || stat.f_bavail < 0 || stat.f_bsize <= 0 || stat.f_bavail > Long.MAX_VALUE / stat.f_bsize) return null
            return stat.f_bavail * stat.f_bsize
        }

        override fun position(offset: Long) {
            if (offset !in 0..length) throw IOException("断点超出已保存的文件长度")
            if (length > offset) stream.channel.truncate(offset)
            if (stream.channel.position() != offset) stream.channel.position(offset)
        }

        override fun sync() = stream.fd.sync()
        override fun close() = localFileOperation("关闭已写入的照片") { stream.close() }
    }
}
