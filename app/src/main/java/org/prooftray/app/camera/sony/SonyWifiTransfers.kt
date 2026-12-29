package org.prooftray.app.camera.sony

import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.camera.CatalogRetry
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.camera.SonyCatalogNotReady
import org.prooftray.app.camera.SonySelectionSession
import org.prooftray.app.camera.SonySelectionSignal
import org.prooftray.app.camera.SonySelectionState
import org.prooftray.app.camera.matchesOffer
import org.prooftray.app.camera.runtime.Admission
import org.prooftray.app.camera.runtime.ImportNotices
import org.prooftray.app.camera.runtime.TransferTimers
import org.prooftray.app.camera.runtime.WifiScheduler
import org.prooftray.app.camera.runtime.WifiTransfers
import org.prooftray.app.camera.runtime.busyBeforeData
import org.prooftray.app.camera.runtime.failed
import org.prooftray.app.camera.runtime.original
import org.prooftray.app.camera.runtime.portable
import org.prooftray.app.camera.sony
import org.prooftray.app.camera.task.ResumeAction
import org.prooftray.app.camera.task.TaskEdit
import org.prooftray.app.camera.task.TransferExecution
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.domain.DownloadVariant

internal fun sonyResumeAction(photo: RemotePhoto, automatic: Boolean) = when {
    photo.selectionStamp != null -> ResumeAction.NEW_OFFER
    !automatic && photo.catalogVersion != null -> ResumeAction.CONFIRM_BATCH
    else -> ResumeAction.RECONNECT
}

/** Sony owns the mode lease, including retry delays, from the first to the last file of a phone batch. */
internal class SonyWifiTransfers(override val access: WifiTransfers) : WifiScheduler {
    private val sony = access.session.link.sony
    private val gate = sony.transferGate
    private val timers = TransferTimers()
    private val notices = ImportNotices(access.imports)

    init { gate.wakeDownloads = ::wake }

    override fun wake() = timers.wake()

    private suspend fun admit(
        photos: List<RemotePhoto>, size: DownloadVariant, automatic: Boolean, batch: String = UUID.randomUUID().toString()
    ) = access.admit(photos, size, automatic, onDisconnect = { sonyResumeAction(it, automatic) },
        keepCancelled = automatic, batch = batch) { previous, photo ->
        automatic && previous.automatic && previous.photo.matchesOffer(photo)
    }

    private suspend fun pull(photos: List<RemotePhoto>, size: DownloadVariant, automatic: Boolean): Admission {
        require(photos.none { it.selectionStamp != null })
        return try { admit(photos, size, automatic) } finally { wake() }
    }

    override suspend fun enqueue(photos: List<RemotePhoto>, variant: DownloadVariant, automatic: Boolean) =
        pull(photos, variant, automatic).added.size

    /** Never advance a difference watermark on the strength of a similarly named file or a UI progress value. */
    suspend fun difference(photos: List<RemotePhoto>, size: DownloadVariant) {
        val ids = pull(photos, size, true).accepted.mapTo(hashSetOf()) { it.id }
        access.imports.store.tasks.first { tasks ->
            !access.live || tasks.none { it.id in ids && (it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING) }
        }
    }

    suspend fun resumeBatch(generation: Int, batch: String) {
        access.imports.awaitReady()
        access.imports.catalog.admit { tasks ->
            if (access.session.generation != generation || !access.live) return@admit TaskEdit(tasks, Unit)
            val confirmed = tasks.map {
                if (it.batchId != batch || !access.owns(it) || !it.canTransfer || it.status != DownloadStatus.WAITING ||
                    it.resume != ResumeAction.CONFIRM_BATCH || it.automatic || it.photo.selectionStamp != null) it
                else it.copy(resume = ResumeAction.RECONNECT, message = "正在复核上次的存储卡与照片")
            }
            TaskEdit(confirmed, Unit)
        }
        wake()
    }

    private fun phone(task: TransferTask) = task.photo.selectionStamp == null && access.eligible(task)

    override suspend fun run() {
        access.imports.awaitReady()
        try {
            while (access.live) {
                val pendingPush = sony.virtualSelection && sony.signals.value.state == SonySelectionState.START
                val batch = if (!access.available || pendingPush) null else access.tasks.firstOrNull {
                    phone(it) && timers.ready(it)
                }?.batchId
                if (batch == null || !gate.tryPull(batch)) {
                    notices.flush()
                    timers.awaitChange()
                    continue
                }
                try { phoneBatch(batch) } finally { gate.endPull(batch) }
            }
        } finally { notices.flush() }
    }

    private suspend fun phoneBatch(batch: String) {
        while (access.available) {
            val group = access.tasks.filter { it.batchId == batch && phone(it) && gate.accepts(it) }
            if (group.isEmpty()) return
            val task = group.firstOrNull(timers::ready)
            if (task == null) {
                timers.awaitChange()
                continue
            }
            val result = access.receive(task, allowed = { gate.accepts(task) }, interrupted = { current, error ->
                val retry = if (error.busyBeforeData() || error is SonyCatalogNotReady) timers.busy(current) else null
                retry ?: current.failed(error)
            }) { work, photo -> receive(work, photo) { access.awaitReady(work) } }
            if (result?.status != DownloadStatus.QUEUED) timers.finished(task.id)
            if (result != null) notices.saved(result)
            else if (task in access.tasks && access.available) timers.awaitChange()
        }
    }

    /** Runs inside the selection receiver's push lease. No other consumer may claim a camera-offered task. */
    suspend fun offer(
        photo: RemotePhoto, size: DownloadVariant, selection: SonySelectionSession, signal: SonySelectionSignal
    ): DownloadStatus? = gate.offer(photo, size) receiving@{
        val batch = UUID.randomUUID().toString()
        try {
            if (selection.current != signal || !access.live) return@receiving null
            val task = admit(listOf(photo), size, true, batch).accepted.single()
            if (task.cancelRequested || task.status == DownloadStatus.CANCELLED) return@receiving DownloadStatus.CANCELLED
            if (task.batchId != batch || !task.canTransfer || !gate.accepts(task)) return@receiving DownloadStatus.WAITING
            receiveOffer(task, selection, signal)
        } finally {
            // The coroutine can be cancelled after the journal commit and before admission returns the ID.
            withContext(NonCancellable) { access.releaseQueued(batch) }
        }
    }

    private suspend fun receiveOffer(
        first: TransferTask, selection: SonySelectionSession, signal: SonySelectionSignal
    ): DownloadStatus? {
        fun current() = access.live && selection.current == signal && gate.accepts(first)
        val retries = CatalogRetry()
        val changes = combine(access.imports.store.tasks, selection.events, access.imports.paused) { tasks, _, paused ->
            val task = tasks.firstOrNull { it.id == first.id && it.batchId == first.batchId }
            task to paused
        }
        while (current()) {
            val (task, _) = changes.first { (task, paused) -> !paused || !current() || task?.status != DownloadStatus.QUEUED }
            if (!current() || task == null) return null
            if (task.status != DownloadStatus.QUEUED) return task.status
            var wait: Long? = null
            val result = access.receive(task, allowed = ::current, interrupted = { active, error ->
                val timeout = if (current() && (error.busyBeforeData() || error is SonyCatalogNotReady)) retries.next() else null
                wait = timeout
                if (timeout != null) active.copy(status = DownloadStatus.QUEUED, message = "机身忙，${timeout / 1000} 秒后重试")
                else active.waitForSource()
            }) { work, photo ->
                receive(work, photo) { access.awaitReady(work, selection.events, ::current) }
            }
            if (result == null) {
                if (access.imports.paused.value || task !in access.tasks) continue
                return null
            }
            if (result.status != DownloadStatus.QUEUED) {
                notices.saved(result)
                return result.status
            }
            val timeout = wait ?: return DownloadStatus.WAITING
            withTimeoutOrNull(timeout) {
                changes.first { (next, _) -> !current() || next?.status != DownloadStatus.QUEUED }
            }
        }
        return null
    }

    private suspend fun receive(work: TransferExecution, photo: RemotePhoto, await: suspend () -> Unit): TransferTask {
        if (work.task.requested != DownloadVariant.ORIGINAL) return access.portable(work, photo, reserveBytes = 1, await = await)
        check(photo.asset.sizeBytes > 0) { "机身未提供可验证的原片大小" }
        // Earlier MTP cameras issue a fixed 0x9211 block. Contents sessions can instead validate the material and media IDs.
        val trusted = sony.hasMediaIdentity && (photo.selectionStamp == null || photo.asset.cameraContentKey != null)
        return access.original(work, photo, reserveBytes = 1, verifyPrefix = !trusted, fixedProbe = !sony.hasMediaIdentity, await = await)
    }
}
