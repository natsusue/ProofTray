package org.prooftray.app.camera.core.storage

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.prooftray.app.camera.CameraOutputException
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.core.transfer.FileSource
import org.prooftray.app.camera.core.transfer.localFileOperation
import org.prooftray.app.camera.core.transfer.transferFile
import org.prooftray.app.camera.task.TransferExecution
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat

/** The producer decides the delivered representation and space policy before storage sees the request. */
internal data class Delivery(
    val source: FileSource, val variant: DownloadVariant, val format: MediaFormat, val reserveBytes: Long,
    val afterClose: (suspend (OutputRow) -> Long)? = null
)

/** Owns the output from its first open through publication. Local recovery never calls the producer. */
internal class SingleFileImport(private val files: PhotoFiles, private val publication: PhotoPublication) {
    suspend fun save(execution: TransferExecution, delivery: Delivery, awaitReady: suspend () -> Unit = {}): TransferTask {
        val task = execution.task
        execution.checkCancelled()
        val original = delivery.variant == DownloadVariant.ORIGINAL
        val size = delivery.source.length
        if (original && (size != task.photo.asset.sizeBytes || delivery.format != task.photo.asset.format)) {
            throw CameraOutputException("原片格式或长度已变化")
        }
        val file = task.output
        check(task.status == DownloadStatus.RUNNING && !file.review && file.prepared == 0L)
        if (file.uri != null && (task.variant != delivery.variant || (!original && file.format != delivery.format))) {
            throw CameraOutputException("相机返回的副本格式已变化，请确认上次未完成的副本")
        }
        val planned = task.copy(variant = delivery.variant, output = file.copy(format = delivery.format, payload = if (original) 0 else size))
        if (file.uri == null) create(execution, planned, delivery, awaitReady)
        else resume(execution, planned, delivery, awaitReady)

        // The bytes are complete and the stream has closed. Preserve this result if the camera disappears now.
        return withContext(NonCancellable) {
            execution.checkCancelled()
            val writer = execution.task
            val actual = if (delivery.afterClose == null) size else localFileOperation("核对副本及方向") {
                delivery.afterClose.invoke(publication.requirePending(writer))
            }
            if (actual <= 0) throw CameraOutputException("照片尚未写入完整")
            val prepared = writer.copy(message = "正在完成保存", output = writer.output.copy(
                synced = actual, prepared = actual, candidate = 0, payload = if (original) 0 else actual))
            execution.preparePublication(prepared)
            val saved = publication.publishPrepared(prepared)
            execution.finish(saved)
            saved
        }
    }

    private suspend fun create(execution: TransferExecution, task: TransferTask, delivery: Delivery, awaitReady: suspend () -> Unit) {
        if (task.output.offset != 0L) throw CameraOutputException("未找到断点所属的相册文件，已保留任务")
        currentCoroutineContext().ensureActive()
        val fresh = localFileOperation("创建相册条目") { files.create(task.outputAsset()) }
        withContext(NonCancellable) { publication.requireUnclaimed(task, fresh.row) }
        // Own the descriptor before suspending. A cancelled parent must still associate this exact pending row with the task.
        localFileOperation("首次打开相册文件") { files.openNew(fresh) }.use { writer ->
            val reserved = task.copy(output = task.output.copy(uri = fresh.row.uri, stamp = fresh.row.stamp))
            write(execution, reserved, writer, delivery, awaitReady)
        }
    }

    private suspend fun resume(execution: TransferExecution, task: TransferTask, delivery: Delivery, awaitReady: suspend () -> Unit) {
        val row = publication.requirePending(task)
        val file = task.output
        if (file.offset > 0L) {
            if (delivery.source.blockSize <= 0) throw CameraOutputException("断点无法核实，已保留文件。确认取消该任务后可重新接收")
            delivery.source.verify(file.offset, file.candidate > 0L) { offset, count -> files.read(row, offset, count) }
        }
        currentCoroutineContext().ensureActive()
        execution.checkCancelled()
        localFileOperation("重新打开未完成的副本") { files.openExisting(row) }.use { writer ->
            if (file.candidate > 0L) localFileOperation("同步已核实的旧断点") { writer.sync() }
            write(execution, task.copy(output = file.copy(stamp = row.stamp)), writer, delivery, awaitReady)
        }
    }

    private suspend fun write(
        execution: TransferExecution, task: TransferTask, writer: PhotoWriter,
        delivery: Delivery, awaitReady: suspend () -> Unit
    ) {
        val partial = delivery.source.blockSize > 0
        val next = task.output.copy(synced = if (partial) task.output.offset else 0, candidate = 0)
        val message = when {
            task.variant != DownloadVariant.ORIGINAL -> "正在保存便携副本"
            !partial -> "本张需整文件传输，暂停将在本张传完后生效"
            else -> "正在接收原片"
        }
        val bound = task.copy(output = next, message = message)
        if (execution.task.output.uri == null) withContext(NonCancellable) { execution.attachOutput(bound) }
        else execution.checkpoint(bound)
        execution.checkCancelled()
        currentCoroutineContext().ensureActive()
        localFileOperation("核对手机剩余空间") {
            checkSpace(writer.availableBytes, delivery.source.length, writer.length, delivery.reserveBytes)
        }
        transferFile(delivery.source, writer, next.synced, awaitReady, execution::checkCancelled, execution::report) { offset ->
            val current = execution.task
            execution.checkpoint(current.copy(output = current.output.copy(synced = offset, candidate = 0),
                message = if (offset == delivery.source.length) "正在完成保存" else "正在接收原片"))
        }
    }
}
