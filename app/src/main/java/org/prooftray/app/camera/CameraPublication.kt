package org.prooftray.app.camera

import android.content.Context
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.DownloadVariant

internal enum class CameraOutputAction { KEEP_PENDING, REPAIR_IMPORT, PROTECT }

/** A completed byte count alone never authorizes a write or deletion. The caller has already established row ownership. */
internal fun cameraOutputAction(task: CameraDownload, pending: Boolean, size: Long): CameraOutputAction {
    val expected = if (task.variant == DownloadVariant.ORIGINAL) task.photo.asset.sizeBytes else task.expectedBytes
    if (pending) {
        if (task.preparedBytes > 0 && (task.preparedBytes != size || expected != size)) return CameraOutputAction.PROTECT
        if (task.variant == DownloadVariant.ORIGINAL && (size > expected || task.syncedBytes !in 0..size)) return CameraOutputAction.PROTECT
        return CameraOutputAction.KEEP_PENDING
    }
    if (size <= 0 || size != expected || (task.preparedBytes > 0 && size != task.preparedBytes)) return CameraOutputAction.PROTECT
    return CameraOutputAction.REPAIR_IMPORT
}

/** Reconcile MediaStore, the local catalog and the transfer journal without ever reopening a published file for writing. */
internal class CameraPublication(context: Context, private val outputs: CameraOutputStore) {
    private val repository = PhotoRepository.get(context)

    suspend fun reconcile(task: CameraDownload, allowPublish: Boolean = false, cleanup: Boolean = false): CameraDownload {
        if (task.status == DownloadStatus.COMPLETED) return task
        if (task.outputUri == null) {
            if (task.syncedBytes > 0 || task.preparedBytes > 0) return protected(task, "未找到断点所属的相册文件，已保留任务")
            return task
        }
        return try {
            val row = outputs.inspect(task)
            if (row.pending && repository.assetForUri(row.uri.toString()) != null) {
                return protected(task, "相册文件已有图库记录，文件已保留")
            }
            when (cameraOutputAction(task, row.pending, row.bytes)) {
                CameraOutputAction.PROTECT -> protected(task, "照片大小与任务不符，文件已保留")
                CameraOutputAction.KEEP_PENDING -> when {
                    cleanup -> {
                        check(task.cancelRequested)
                        outputs.removeConfirmedPending(task.copy(outputStamp = row.stamp))
                        task.copy(outputUri = null, outputStamp = null, preparedBytes = 0, received = 0, syncedBytes = 0, payloadBytes = 0,
                            protectedOutput = false, message = "已取消")
                    }
                    allowPublish && task.preparedBytes > 0 && !task.cancelRequested -> {
                        outputs.publish(task, row)
                        record(task, publishedOutput(task.copy(outputStamp = row.stamp)))
                    }
                    task.preparedBytes > 0 && !task.cancelRequested -> task.copy(status = DownloadStatus.WAITING, outputStamp = row.stamp,
                        protectedOutput = false, resumeOnConnect = false, message = "副本已写完，恢复队列后完成相册保存")
                    else -> task.copy(outputStamp = row.stamp, protectedOutput = false)
                }
                CameraOutputAction.REPAIR_IMPORT -> record(task, row)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            protected(task, if (error is CameraOutputException) error.message.orEmpty() else "相册状态或导入记录暂时无法确认，文件已保留")
        }
    }

    /** Some providers expose the new name slightly after IS_PENDING was cleared. Retry only the read. */
    private suspend fun publishedOutput(task: CameraDownload): CameraOutput {
        try {
            val row = outputs.inspect(task)
            if (!row.pending && row.bytes != 0L) return row
        } catch (failure: CameraOutputException) {
            if (failure.cause !is FileNotFoundException) throw failure
        }
        delay(100)
        return outputs.inspect(task)
    }

    private fun protected(task: CameraDownload, message: String): CameraDownload = task.copy(
        status = if (task.cancelRequested) DownloadStatus.CANCELLED else DownloadStatus.WAITING,
        resumeOnConnect = false, protectedOutput = true, message = message
    )

    private suspend fun record(task: CameraDownload, row: CameraOutput): CameraDownload {
        if (row.pending || cameraOutputAction(task, false, row.bytes) != CameraOutputAction.REPAIR_IMPORT) {
            throw IOException("相册尚未完成发布")
        }
        val template = task.outputAsset()
        val recorded = repository.assetForUri(row.uri.toString())
        if (recorded != null && (recorded.id != template.id || recorded.cameraFileKey != template.cameraFileKey)) {
            throw CameraOutputException("这条相册记录已关联其他照片，已保留文件")
        }
        if (recorded?.downloadState != DownloadState.DOWNLOADED) {
            val imported = repository.readCameraDownload(template, row.uri).copy(sizeBytes = row.bytes)
            repository.mergeCameraAssets(listOf(imported))
        }
        val message = when {
            task.variant == task.requestedVariant -> if (task.variant == DownloadVariant.ORIGINAL) "原片已保存" else "机身便携副本已保存"
            task.variant == DownloadVariant.ORIGINAL -> "机身未提供便携副本，已保存原片"
            else -> "机身未提供 8MP，已保存 2MP 副本"
        }
        return task.copy(status = DownloadStatus.COMPLETED, received = row.bytes, syncedBytes = row.bytes, preparedBytes = row.bytes,
            outputStamp = row.stamp, resumeOnConnect = false, confirmResume = false, cancelRequested = false, protectedOutput = false,
            message = message)
    }
}
