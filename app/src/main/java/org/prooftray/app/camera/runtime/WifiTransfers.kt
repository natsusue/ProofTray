package org.prooftray.app.camera.runtime

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import org.prooftray.app.camera.CameraBrowseSession
import org.prooftray.app.camera.CameraFileChanged
import org.prooftray.app.camera.CameraOutputException
import org.prooftray.app.camera.CameraSessionHost
import org.prooftray.app.camera.DownloadChannel
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.camera.UnsupportedCameraImage
import org.prooftray.app.camera.task.ResumeAction
import org.prooftray.app.camera.task.TaskEdit
import org.prooftray.app.camera.task.TransferExecution
import org.prooftray.app.camera.task.TransferOwner
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.jpegRepresentationKey
import org.prooftray.app.domain.representationKey

/** Exactly one scheduler is attached to a published Wi-Fi session. It owns its own wakeups and scheduling policy. */
internal interface WifiScheduler {
    val access: WifiTransfers
    suspend fun run()
    suspend fun enqueue(photos: List<RemotePhoto>, variant: DownloadVariant, automatic: Boolean): Int
    fun wake()
}

internal data class Admission(val added: List<TransferTask>, val accepted: List<TransferTask>)

/** A transient selection and the persistent catalog can identify one material with different local photo IDs. */
internal fun RemotePhoto.transferKeys(size: DownloadVariant): Set<String> = buildSet {
    add(if (size == DownloadVariant.ORIGINAL) asset.id else jpegRepresentationKey(asset, size))
    asset.cameraContentKey?.let { add(representationKey(it, size)) }
}

/** Statically bound to a single camera and generation. No consumer loop, vendor modes or retry timers live here. */
internal class WifiTransfers(
    val host: CameraSessionHost, val imports: CameraImports, val session: CameraBrowseSession, cameraId: String?
) {
    val owner = TransferOwner(session.link.make, cameraId, session.sourceId)
    val live: Boolean get() = session.link.connected && host.wifiSession()?.let {
        it.link === session.link && it.generation == session.generation && it.sourceId == session.sourceId
    } == true
    val available: Boolean get() = live && !imports.paused.value && !host.changingSelection

    val tasks: List<TransferTask> get() = imports.store.tasks.value
    fun owns(task: TransferTask) = task.channel == DownloadChannel.WIFI && task.owner.accepts(owner)

    fun eligible(task: TransferTask): Boolean = owns(task) && task.canTransfer &&
        (task.status == DownloadStatus.QUEUED || (task.status == DownloadStatus.WAITING && task.resume == ResumeAction.RECONNECT))

    suspend fun releaseQueued(batch: String? = null) {
        imports.catalog.admit { tasks ->
            val waiting = tasks.map {
                if ((it.status == DownloadStatus.QUEUED || it.sessionApproved) && owns(it) && (batch == null || it.batchId == batch)) {
                    it.waitForSource()
                } else it
            }
            TaskEdit(waiting, Unit)
        }
    }

    suspend fun admit(
        photos: List<RemotePhoto>, variant: DownloadVariant, automatic: Boolean,
        onDisconnect: (RemotePhoto) -> ResumeAction, keepCancelled: Boolean = false, batch: String = UUID.randomUUID().toString(),
        reuse: (TransferTask, RemotePhoto) -> Boolean = { _, _ -> false }
    ): Admission {
        imports.awaitReady()
        val result = imports.catalog.admit { tasks ->
            if (!live || photos.any { it.cameraIdentity != owner.sourceId }) throw CancellationException("传输所属的机身已变化")
            if (!automatic) check(photos.all {
                it.selectionStamp == null && host.browser.photos[it.asset.id]?.cameraIdentity == session.sourceId
            }) {
                "选片列表已更新，请刷新目录后再添加导入"
            }
            val next = tasks.toMutableList()
            val byKey = mutableMapOf<String, Int>()
            for ((index, task) in tasks.withIndex()) {
                if (!task.pending && !(keepCancelled && task.status == DownloadStatus.CANCELLED)) continue
                if (!owns(task) || (!automatic && task.onDisconnect == ResumeAction.RESELECT)) continue
                for (key in task.photo.transferKeys(task.requested)) {
                    if (task.pending || key !in byKey) byKey[key] = index
                }
            }
            val added = mutableListOf<TransferTask>()
            val accepted = mutableListOf<TransferTask>()
            for (photo in photos) {
                val keys = photo.transferKeys(variant)
                val matching = keys.mapNotNull(byKey::get)
                val index = matching.firstOrNull { next[it].pending } ?: matching.firstOrNull()
                if (index == null) {
                    val task = TransferTask(UUID.randomUUID().toString(), photo, owner, requested = variant, automatic = automatic,
                        batchId = batch, onDisconnect = onDisconnect(photo))
                    for (key in keys) byKey[key] = next.size
                    next += task
                    added += task
                    accepted += task
                } else {
                    val previous = next[index]
                    if (owns(previous) && previous.status == DownloadStatus.WAITING && previous.canTransfer && reuse(previous, photo)) {
                        next[index] = previous.copy(owner = owner, photo = photo.copy(volume = previous.photo.volume ?: photo.volume),
                            batchId = batch, status = DownloadStatus.QUEUED, resume = ResumeAction.RETRY,
                            onDisconnect = onDisconnect(photo), message = "已重新确认机身文件，等待续传")
                    }
                    accepted += next[index]
                }
            }
            TaskEdit(next, Admission(added, accepted))
        }
        if (automatic && live) photos.filter { it.selectionStamp == null }.forEach { host.browser.photos[it.asset.id] = it }
        imports.catalog.queued(result.added)
        return result
    }

    suspend fun receive(
        task: TransferTask, allowed: () -> Boolean = { true },
        interrupted: (TransferTask, Exception) -> TransferTask,
        receive: suspend (TransferExecution, RemotePhoto) -> TransferTask
    ): AttemptResult? {
        check(owns(task))
        val cached = if (task.photo.selectionStamp == null) host.browser.photos[task.photo.asset.id] else task.photo
        val recovering = task.status == DownloadStatus.WAITING || task.output.offset > 0 || cached == null
        val claim = task.copy(owner = owner, message = if (recovering) "正在复核相机、存储卡和断点" else "正在确认相机文件")
        val result = imports.execution.run(task, claim, session.generation, allowed = { available && allowed() }, interrupted = { current, error ->
            when {
                error is CameraOutputException || error is CameraFileChanged || error is UnsupportedCameraImage -> interrupted(current, error)
                !live -> current.waitForSource()
                else -> interrupted(current, error)
            }
        }) { work ->
            val current = cached ?: task.photo
            check(current.cameraIdentity == owner.sourceId) { "相机与任务不一致" }
            val verified = host.read(session) {
                it.confirmDownload(current, task.photo, session, recovering, hasCheckpoint = task.output.offset > 0)
            }
            work.checkCancelled()
            if (!live || !allowed()) throw CancellationException("机身传图会话已变化")
            if (verified.selectionStamp == null) host.browser.photos[verified.asset.id] = verified
            work.checkpoint(work.task.copy(photo = verified))
            receive(work, verified)
        }
        // When a user checks the same waiting file, release its inspection before re-evaluating the batch.
        if (result == null) imports.store.awaitInspection(task.id)
        return result
    }

    suspend fun awaitReady(work: TransferExecution, signal: StateFlow<*>? = null, valid: () -> Boolean = { true }) {
        currentCoroutineContext().ensureActive()
        work.checkCancelled()
        if (!live || !valid()) throw CancellationException("本次传输已结束")
        if (!imports.paused.value) return
        host.state.update { if (it.generation == session.generation) it.copy(transmissionPaused = true) else it }
        try {
            work.checkpoint(work.task.copy(message = "已暂停，保留断点"))
            combine(imports.paused, imports.store.tasks, signal ?: host.camera) { paused, _, _ ->
                !paused || work.task.cancelRequested || !live || !valid()
            }.first { it }
        } finally {
            host.state.update { if (it.generation == session.generation) it.copy(transmissionPaused = false) else it }
        }
        work.checkCancelled()
        if (!live || !valid()) throw CancellationException("本次传输已结束")
    }
}
