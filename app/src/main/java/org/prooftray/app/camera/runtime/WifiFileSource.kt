package org.prooftray.app.camera.runtime

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import org.prooftray.app.camera.CameraFileChanged
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.camera.core.storage.Delivery
import org.prooftray.app.camera.core.transfer.FileSource
import org.prooftray.app.camera.core.transfer.portableFormat
import org.prooftray.app.camera.task.TransferExecution
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.data.SourceOrientation
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat

/** The protocol decides command sizes. Only untrusted legacy offsets require comparing the entire prefix. */
private class WifiFileSource(
    private val access: WifiTransfers, private val photo: RemotePhoto, private val work: TransferExecution,
    private val verifyPrefix: Boolean, private val fixedProbe: Boolean, private val awaitReady: suspend () -> Unit
) : FileSource {
    private val link = access.session.link
    override val length = photo.asset.sizeBytes
    override val blockSize = if (link.supportsPartial(length)) link.chunkSize else 0

    override suspend fun verify(offset: Long, legacy: Boolean, local: (Long, Int) -> ByteArray) {
        if (offset !in 1..length || blockSize <= 0) throw CameraFileChanged("原片断点无效")
        if (!legacy && !verifyPrefix) return
        val sample = minOf(offset, if (fixedProbe || legacy) blockSize.toLong() else 32768L)
        suspend fun compare(position: Long, bytes: Long) {
            awaitReady()
            val count = if (fixedProbe) minOf(blockSize.toLong(), length - position) else bytes
            val actual = object : ByteArrayOutputStream(count.toInt()) {
                fun matches(expected: ByteArray) = size() >= expected.size && ByteBuffer.wrap(buf, 0, expected.size) == ByteBuffer.wrap(expected)
            }
            val received = read(position, count, false, actual) {}
            if (received < bytes || !actual.matches(local(position, bytes.toInt()))) {
                throw CameraFileChanged("原片与已接收的数据不符，已保留原断点")
            }
        }
        if (legacy) {
            var position = 0L
            while (position < offset) {
                val count = minOf(sample, offset - position)
                compare(position, count)
                position += count
            }
        } else {
            compare(0, sample)
            if (offset > sample) compare(offset - sample, sample)
        }
    }

    override suspend fun read(offset: Long, count: Long, first: Boolean, sink: OutputStream, progress: (Long) -> Unit): Long =
        access.host.read(access.session) {
            work.checkCancelled()
            if (blockSize == 0) it.original(photo.handle, sink, count, progress)
            else it.partial(photo.handle, offset, count.toInt(), sink, first)
        }
}

internal suspend fun WifiTransfers.original(
    work: TransferExecution, photo: RemotePhoto, reserveBytes: Long, verifyPrefix: Boolean = true, fixedProbe: Boolean = false,
    await: suspend () -> Unit = { awaitReady(work) }
): TransferTask {
    val input = WifiFileSource(this, photo, work, verifyPrefix, fixedProbe, await)
    val delivery = Delivery(input, DownloadVariant.ORIGINAL, photo.asset.format, reserveBytes)
    await()
    return imports.writer.save(work, delivery, await)
}

internal suspend fun WifiTransfers.portable(
    work: TransferExecution, photo: RemotePhoto, reserveBytes: Long,
    delivered: (DownloadVariant, MediaFormat) -> DownloadVariant = { size, _ -> size },
    geometry: (suspend () -> SourceOrientation?)? = null, await: suspend () -> Unit = { awaitReady(work) }
): TransferTask {
    await()
    work.checkpoint(work.task.copy(message = "正在通过 Wi-Fi 获取机内便携副本"))
    val (variant, bytes) = host.read(session) { link ->
        val size = link.portableSize(photo, work.task.requested, work.task.batchId)
        val data = link.portableImage(photo.handle, photo.selectionStamp, size == DownloadVariant.CAMERA_JPEG_8MP) {
            work.checkCancelled()
            if (!live) throw CancellationException("机身传图会话已变化")
        }
        size to data
    }
    work.checkCancelled()
    val format = portableFormat(bytes)
    val copy = imports.portable.delivery(work.task, bytes, delivered(variant, format), format, reserveBytes, geometry)
    return imports.writer.save(work, copy)
}
