package org.prooftray.app.camera.core.transfer

import java.io.FileNotFoundException
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.prooftray.app.camera.CameraFileChanged
import org.prooftray.app.camera.CameraOutputException

/** Only operations on the local destination are translated. Source and session errors keep their protocol types. */
internal inline fun <T> localFileOperation(stage: String, block: () -> T): T = try {
    block()
} catch (stop: CancellationException) { throw stop }
catch (error: CameraOutputException) { throw error }
catch (error: Exception) {
    val reason = when {
        error is SecurityException -> "请检查相册访问权限"
        error.message?.contains("ENOSPC") == true -> "手机空间不足"
        error is FileNotFoundException -> "未找到对应的相册文件"
        else -> "请检查手机存储后重试"
    }
    throw CameraOutputException("${stage}失败，$reason", error)
}

internal interface FileSink {
    val stream: OutputStream
    val length: Long
    fun position(offset: Long)
    fun sync()
}

/** One bounded command at a time. A zero block size means the source can only supply a complete file. */
internal interface FileSource {
    val length: Long
    val blockSize: Int
    suspend fun verify(offset: Long, legacy: Boolean, local: (Long, Int) -> ByteArray)
    suspend fun read(offset: Long, count: Long, first: Boolean, sink: OutputStream, progress: (Long) -> Unit): Long
}

internal class BufferedImage(private val data: ByteArray) : FileSource {
    override val length = data.size.toLong()
    override val blockSize = 0
    override suspend fun verify(offset: Long, legacy: Boolean, local: (Long, Int) -> ByteArray) = Unit

    override suspend fun read(offset: Long, count: Long, first: Boolean, sink: OutputStream, progress: (Long) -> Unit): Long {
        require(offset == 0L && count == length)
        var written = 0
        while (written < data.size) {
            currentCoroutineContext().ensureActive()
            val size = minOf(128 * 1024, data.size - written)
            localFileOperation("写入便携副本") { sink.write(data, written, size) }
            written += size
            progress(written.toLong())
        }
        return length
    }
}

/** Writes a single verified file. Reads never run under a task-store or catalog lock. */
internal suspend fun transferFile(
    source: FileSource, writer: FileSink, start: Long, awaitReady: suspend () -> Unit,
    checkCancelled: () -> Unit, report: (Long) -> Unit, synced: suspend (Long) -> Unit
) {
    val size = source.length
    val partial = source.blockSize > 0
    require(partial || start == 0L)
    if (size <= 0 || start !in 0..minOf(size, writer.length)) throw CameraFileChanged("待传文件与保存的断点不匹配")
    checkCancelled()
    currentCoroutineContext().ensureActive()
    localFileOperation("定位相册写入位置") { writer.position(start) }
    var offset = start
    var first = true
    var lastProgress = 0L
    while (offset < size) {
        currentCoroutineContext().ensureActive()
        checkCancelled()
        if (partial) awaitReady()
        val count = if (partial) minOf(source.blockSize.toLong(), size - offset) else size
        val received = try {
            val actual = source.read(offset, count, first, writer.stream) { bytes ->
                checkCancelled()
                val now = System.nanoTime()
                if (now - lastProgress >= 100_000_000L) {
                    report(offset + bytes)
                    lastProgress = now
                }
            }
            if (actual !in 1..count || (!partial && actual != size) || writer.length != offset + actual) {
                throw CameraOutputException("接收长度与相机报告不一致，已保留原断点")
            }
            localFileOperation("同步照片数据") { writer.sync() }
            actual
        } catch (failure: Exception) {
            if (partial) runCatching { writer.position(offset) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        offset += received
        first = false
        if (partial) synced(offset)
    }
    if (writer.length != size) throw CameraOutputException("照片尚未写入完整")
}
