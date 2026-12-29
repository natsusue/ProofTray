package org.prooftray.app.camera.core.storage

import android.net.Uri
import java.io.FileNotFoundException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.prooftray.app.camera.CameraOutputException
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.core.transfer.localFileOperation
import org.prooftray.app.camera.task.FileCheckpoint
import org.prooftray.app.camera.task.FileIssue
import org.prooftray.app.camera.task.ResumeAction
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.PhotoAsset

/** Split platform publication from the catalog transaction. Both can complete while the process is being stopped. */
internal interface ImportCatalog {
    suspend fun asset(uri: String): PhotoAsset?
    suspend fun record(template: PhotoAsset, row: OutputRow)
}

internal class LibraryImports(private val repository: PhotoRepository) : ImportCatalog {
    override suspend fun asset(uri: String): PhotoAsset? = repository.assetForUri(uri)

    override suspend fun record(template: PhotoAsset, row: OutputRow) {
        val imported = repository.readCameraDownload(template, Uri.parse(row.uri)).copy(sizeBytes = row.bytes)
        repository.mergeCameraAssets(listOf(imported))
    }
}

internal enum class OutputAction { KEEP_PENDING, REPAIR_IMPORT, PROTECT }

internal fun outputAction(task: TransferTask, row: OutputRow): OutputAction {
    val file = task.output
    if (row.bytes < 0 || (file.stamp != null && file.stamp != row.stamp)) return OutputAction.PROTECT
    if (file.uri != null && file.uri != row.uri) return OutputAction.PROTECT
    if (file.prepared > 0 && (file.prepared != row.bytes || task.expectedBytes != row.bytes)) return OutputAction.PROTECT
    if (!row.pending) {
        return if (row.bytes > 0 && task.expectedBytes == row.bytes) OutputAction.REPAIR_IMPORT else OutputAction.PROTECT
    }
    if (task.variant == DownloadVariant.ORIGINAL && (row.bytes > task.expectedBytes || file.offset > row.bytes)) {
        return OutputAction.PROTECT
    }
    return OutputAction.KEEP_PENDING
}

/** Reconciliation owns no camera resources. It can run offline, including after a process restart. */
internal class PhotoPublication(
    private val files: PhotoFiles, private val catalog: ImportCatalog,
    private val shared: (String, String) -> Boolean
) {
    private enum class Intent { INSPECT, PUBLISH, CLEANUP }

    suspend fun inspect(task: TransferTask) = reconcile(task, Intent.INSPECT)

    suspend fun publishPrepared(task: TransferTask): TransferTask {
        check(task.needsPublication)
        return reconcile(task, Intent.PUBLISH)
    }

    suspend fun cleanupConfirmed(task: TransferTask): TransferTask {
        check(task.cancelRequested && task.status == DownloadStatus.CANCELLED)
        return reconcile(task, Intent.CLEANUP)
    }

    suspend fun requireUnclaimed(task: TransferTask, row: OutputRow) {
        if (!row.pending || shared(task.id, row.uri) || localFileOperation("核对图库文件关联") { catalog.asset(row.uri) } != null) {
            throw CameraOutputException("相册文件已经发布或关联其他记录，已保留文件")
        }
    }

    suspend fun requirePending(task: TransferTask): OutputRow {
        val row = files.inspect(task)
        requireUnclaimed(task, row)
        if (outputAction(task, row) != OutputAction.KEEP_PENDING) {
            throw CameraOutputException("照片大小或身份与任务不符，已保留原文件")
        }
        return row
    }

    private suspend fun reconcile(task: TransferTask, intent: Intent): TransferTask {
        if (task.status == DownloadStatus.COMPLETED) return task
        val file = task.output
        if (file.uri == null) {
            if (file.offset > 0 || file.prepared > 0 || file.review) return protect(task, "未找到断点所属的相册文件，已保留任务")
            return task
        }
        return try {
            if (shared(task.id, file.uri)) return protect(task, "多条任务引用同一文件，已保留")
            val row = files.inspect(task)
            when (outputAction(task, row)) {
                OutputAction.PROTECT -> protect(task, "照片大小与任务不符，文件已保留")
                OutputAction.REPAIR_IMPORT -> record(task, row)
                OutputAction.KEEP_PENDING -> {
                    requireUnclaimed(task, row)
                    val checked = task.copy(output = file.copy(stamp = row.stamp, issue = null))
                    when (intent) {
                        Intent.CLEANUP -> {
                            localFileOperation("清理已确认的未完成副本") { files.removeConfirmed(row) }
                            checked.copy(output = FileCheckpoint(), message = "已取消")
                        }
                        Intent.PUBLISH -> {
                            localFileOperation("发布到系统相册") { files.publish(row) }
                            record(checked, publishedOutput(checked))
                        }
                        Intent.INSPECT -> if (checked.needsPublication) {
                            checked.copy(status = DownloadStatus.WAITING, resume = ResumeAction.RETRY,
                                message = "副本已写完，恢复队列后完成相册保存")
                        } else checked
                    }
                }
            }
        } catch (stop: CancellationException) { throw stop }
        catch (_: MissingOutput) {
            // Never detach a catalogued photo. A second check on explicit retry is required to start a new output.
            val absent = try { catalog.asset(file.uri) == null }
            catch (stop: CancellationException) { throw stop }
            catch (_: Exception) { false }
            when {
                !absent -> protect(task, "图库已有记录或无法核实，已保留文件关联")
                intent == Intent.CLEANUP -> task.copy(output = FileCheckpoint(), missingUri = file.uri, message = "已取消，原相册条目已不存在")
                else -> protect(task, "未找到原相册条目，重试会再次核对，确认缺失后重新接收")
                    .copy(output = file.copy(issue = FileIssue.MISSING))
            }
        } catch (failure: Exception) {
            protect(task, (failure as? CameraOutputException)?.message ?: "相册状态或导入记录暂时无法确认，文件已保留")
        }
    }

    private suspend fun publishedOutput(task: TransferTask): OutputRow {
        try {
            val row = files.inspect(task)
            if (!row.pending && row.bytes > 0L) return row
        } catch (_: MissingOutput) {
            // Some providers briefly return an empty cursor while renaming the pending entry.
        } catch (failure: CameraOutputException) {
            if (failure.cause !is FileNotFoundException) throw failure
        }
        delay(100)
        return files.inspect(task)
    }

    private fun protect(task: TransferTask, message: String) = task.copy(
        status = if (task.cancelRequested) DownloadStatus.CANCELLED else DownloadStatus.WAITING,
        output = task.output.copy(issue = FileIssue.UNVERIFIED), resume = ResumeAction.RETRY, message = message
    )

    private suspend fun record(task: TransferTask, row: OutputRow): TransferTask {
        if (outputAction(task, row) != OutputAction.REPAIR_IMPORT) throw CameraOutputException("相册尚未完成发布")
        val template = task.outputAsset()
        val recorded = catalog.asset(row.uri)
        if (recorded != null && (recorded.id != template.id || recorded.cameraFileKey != template.cameraFileKey)) {
            throw CameraOutputException("这条相册记录已关联其他照片，已保留文件")
        }
        if (recorded?.downloadState != DownloadState.DOWNLOADED) {
            try { catalog.record(template, row) }
            catch (stop: CancellationException) { throw stop }
            catch (error: Exception) { throw CameraOutputException("照片已发布，图库登记失败。重试时将先核对已保存的照片", error) }
        }
        val message = when {
            task.variant == task.requested -> if (task.variant == DownloadVariant.ORIGINAL) "原片已保存" else "机身便携副本已保存"
            task.variant == DownloadVariant.ORIGINAL -> "机身未提供便携副本，已保存原片"
            else -> "机身未提供 8MP，已保存 2MP 副本"
        }
        return task.copy(status = DownloadStatus.COMPLETED, resume = ResumeAction.RETRY, cancelRequested = false, message = message,
            output = task.output.copy(stamp = row.stamp, synced = row.bytes, prepared = row.bytes, candidate = 0, issue = null))
    }
}
