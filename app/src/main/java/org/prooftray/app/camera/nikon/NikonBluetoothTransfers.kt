package org.prooftray.app.camera.nikon

import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.prooftray.app.camera.CameraOutputException
import org.prooftray.app.camera.DownloadChannel
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.camera.core.storage.outputAsset
import org.prooftray.app.camera.core.transfer.localFileOperation
import org.prooftray.app.camera.core.transfer.portableFormat
import org.prooftray.app.camera.runtime.CameraImports
import org.prooftray.app.camera.runtime.failed
import org.prooftray.app.camera.task.ResumeAction
import org.prooftray.app.camera.task.TaskEdit
import org.prooftray.app.camera.task.TransferOwner
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.jpegRepresentationKey

/** Bound to the authenticated data socket. A cancellation can never close a later Bluetooth connection. */
internal class NikonBluetoothTransfers(
    private val imports: CameraImports, private val owner: TransferOwner, private val generation: Int,
    private val current: () -> Boolean, private val cancelInput: () -> Unit
) {
    private fun owns(task: TransferTask) = task.channel == DownloadChannel.BLUETOOTH && task.owner.accepts(owner)
    private val tasks get() = imports.store.tasks.value.filter(::owns)

    fun includeDeliveredFallbacks(history: MutableSet<String>) {
        for (task in tasks) {
            if (task.status == DownloadStatus.COMPLETED && task.variant != task.requested && task.outputAsset().cameraFileKey in history) {
                history += jpegRepresentationKey(task.photo.asset, task.requested)
            }
        }
    }

    fun waiting(marked: Set<Long>, retryIds: Set<String>?) = tasks.filter {
        it.status == DownloadStatus.WAITING && it.canTransfer &&
            (it.id in retryIds.orEmpty() || it.resume == ResumeAction.RECONNECT || it.photo.handle in marked)
    }

    /** A rejected handle or a busy metadata lookup can fail before a file is claimed. Only change that exact waiting record. */
    suspend fun unavailable(task: TransferTask?, message: String) {
        if (task == null || !owns(task) || task.status != DownloadStatus.WAITING || !current()) return
        imports.catalog.admit { records ->
            val updated = records.map {
                if (it == task) task.copy(resume = ResumeAction.RETRY, message = message) else it
            }
            TaskEdit(updated, Unit)
        }
    }

    fun blocked(photo: RemotePhoto, requested: DownloadVariant, size: DownloadVariant): Boolean {
        val keys = setOf(jpegRepresentationKey(photo.asset, requested), jpegRepresentationKey(photo.asset, size))
        return tasks.any {
            (it.status == DownloadStatus.CANCELLED || (it.pending && !it.canTransfer)) &&
                (jpegRepresentationKey(it.photo.asset, it.requested) in keys || jpegRepresentationKey(it.photo.asset, it.variant) in keys)
        }
    }

    suspend fun receive(
        photo: RemotePhoto, requested: DownloadVariant, previous: TransferTask?, receive: () -> NikonReceivedImage
    ): String {
        check(photo.cameraIdentity == owner.sourceId && owner.stable)
        val task = imports.catalog.admit { tasks ->
            if (!current()) throw CancellationException("本次蓝牙传输已结束")
            if (imports.paused.value) throw NikonTransferPaused()
            if (previous != null) {
                check(owns(previous) && previous in tasks && previous.status == DownloadStatus.WAITING && previous.canTransfer &&
                    previous.photo.asset.id == photo.asset.id && previous.requested == requested) { "蓝牙任务已变化，请重新确认" }
                TaskEdit(tasks, previous)
            } else {
                check(tasks.none {
                    owns(it) && it.photo.asset.id == photo.asset.id && it.requested == requested &&
                        (it.pending || it.status == DownloadStatus.CANCELLED)
                }) { "该照片已有蓝牙导入记录，请先确认原任务" }
                val fresh = TransferTask(UUID.randomUUID().toString(), photo, owner, DownloadChannel.BLUETOOTH, requested,
                    automatic = true, status = DownloadStatus.WAITING, resume = ResumeAction.RECONNECT)
                TaskEdit(tasks + fresh, fresh)
            }
        }
        val claim = task.copy(owner = owner, photo = photo, message = "蓝牙正在接收便携副本")
        val result = imports.execution.run(task, claim, generation, allowed = { current() && !imports.paused.value },
            cancelInput = cancelInput, interrupted = { active, error ->
                if (error is BluetoothLinkFailure || (error is CancellationException && !current())) active.waitForSource()
                else active.failed(error)
            }) { work ->
            localFileOperation("更新图库待传记录") { imports.catalog.queued(listOf(work.task)) }
            work.checkCancelled()
            val image = receive()
            work.checkCancelled()
            val format = portableFormat(image.bytes)
            val size = nikonDeliveredSize(image.variant, photo.asset.format, format)
            val copy = imports.portable.delivery(work.task, image.bytes, size, format, NIKON_RESERVE_BYTES)
            imports.writer.save(work, copy)
        } ?: if (imports.paused.value) throw NikonTransferPaused() else throw CancellationException("本次蓝牙任务已结束")
        return when (result.task.status) {
            DownloadStatus.COMPLETED -> result.task.outputAsset().id
            DownloadStatus.CANCELLED -> throw CancellationException("蓝牙导入已取消")
            else -> throw result.failure ?: CameraOutputException(result.task.message)
        }
    }
}
