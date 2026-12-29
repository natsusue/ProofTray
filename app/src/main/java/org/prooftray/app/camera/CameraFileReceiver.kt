package org.prooftray.app.camera

import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Queue policy is supplied by the controller; this receiver owns only file I/O and validated checkpoints. */
internal interface CameraTransferProgress {
    fun checkCancelled()
    fun received(bytes: Long)
    suspend fun checkpoint(bytes: Long, message: String)
    suspend fun awaitResume()
}

internal class CameraFileReceiver(private val outputs: CameraOutputStore, private val requests: Mutex, private val active: () -> PtpLink) {
    /** A reused handle and identical file name are not enough to resume a standard PTP object on a different card. */
    suspend fun confirmCheckpoint(task: CameraDownload, link: PtpLink, checkCancelled: () -> Unit) {
        val photo = task.photo
        if (!link.supportsPartial(photo.asset.sizeBytes)) return
        if (link.protocol.hasMediaIdentity && (photo.sonySelection == null || photo.asset.cameraContentKey != null)) return
        // Legacy Sony 9211 always requests a 3 MiB block. Its receive limit must allow the entire reply.
        val legacySony = link.make == CameraMake.SONY && !link.protocol.hasMediaIdentity
        val count = minOf(if (legacySony) link.chunkSize.toLong() else 32768L, task.syncedBytes).toInt()
        if (count <= 0 || task.syncedBytes > photo.asset.sizeBytes) throw CameraFileChanged("原片断点无效")
        ParcelFileDescriptor.AutoCloseInputStream(outputs.readPending(task)).use { local ->
            for (position in setOf(0L, task.syncedBytes - count)) {
                currentCoroutineContext().ensureActive()
                checkCancelled()
                val expected = ByteBuffer.allocate(count)
                local.channel.position(position)
                while (expected.hasRemaining()) {
                    if (local.channel.read(expected) <= 0) throw CameraFileChanged("未完成副本比记录的断点短")
                }
                val limit = if (legacySony) minOf(link.chunkSize.toLong(), photo.asset.sizeBytes - position).toInt() else count
                val actual = ByteArrayOutputStream(limit)
                requests.withLock {
                    check(active() === link) { "相机会话已更换" }
                    link.partial(photo.handle, position, limit, actual, firstRead = false)
                }
                expected.flip()
                if (actual.size() < count || ByteBuffer.wrap(actual.toByteArray(), 0, count) != expected) {
                    throw CameraFileChanged("原片与已接收的数据不符，已保留原断点")
                }
            }
        }
    }

    suspend fun receive(task: CameraDownload, transferSession: PtpLink, progress: CameraTransferProgress) {
        val photo = task.photo
        val checkpoint = task.syncedBytes
        val descriptor = outputs.openPending(task)
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { stream ->
            val partial = transferSession.supportsPartial(photo.asset.sizeBytes)
            check(checkpoint in 0..minOf(stream.channel.size(), photo.asset.sizeBytes)) { "待传文件与保存的断点不匹配，已保留文件" }
            var offset = if (partial) checkpoint else 0L
            stream.channel.truncate(offset)
            stream.channel.position(offset)
            if (!partial) {
                progress.checkpoint(0, "相机不支持分段读取；中断后会重传此文件")
                var lastProgress = 0L
                requests.withLock {
                    check(active() === transferSession) { "相机会话已更换" }
                    transferSession.original(photo.handle, stream, photo.asset.sizeBytes) { received ->
                        progress.checkCancelled()
                        val now = System.nanoTime()
                        if (now - lastProgress > 100_000_000) {
                            progress.received(received)
                            lastProgress = now
                        }
                    }
                }
                offset = stream.channel.position()
                stream.fd.sync()
            } else {
                var firstRead = true
                while (offset < photo.asset.sizeBytes) {
                    currentCoroutineContext().ensureActive()
                    progress.checkCancelled()
                    progress.awaitResume()
                    val start = offset
                    val count = minOf(transferSession.chunkSize.toLong(), photo.asset.sizeBytes - offset).toInt()
                    try {
                        val received = requests.withLock {
                            check(active() === transferSession) { "相机会话已更换" }
                            transferSession.partial(photo.handle, start, count, stream, firstRead)
                        }
                        check(received > 0 && received <= count) { "相机返回了无效的分块长度" }
                        offset += received
                        firstRead = false
                        stream.fd.sync()
                    } catch (error: Exception) { stream.channel.truncate(start); stream.channel.position(start); throw error }
                    progress.checkpoint(offset, "正在接收原片")
                }
            }
            check(offset == photo.asset.sizeBytes && stream.channel.size() == offset) { "原片长度与相机报告不一致" }
            progress.checkpoint(offset, "正在完成保存")
        }
    }
}
