package org.prooftray.app.camera.runtime

import kotlinx.coroutines.flow.StateFlow
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.core.storage.PhotoPublication
import org.prooftray.app.camera.task.FileCheckpoint
import org.prooftray.app.camera.task.FileIssue
import org.prooftray.app.camera.task.ResumeAction
import org.prooftray.app.camera.task.TaskEdit
import org.prooftray.app.camera.task.TransferStore
import org.prooftray.app.camera.task.TransferTask

/** Local, camera-independent work. Never starts a radio, scans for a device or issues a transfer command. */
internal class TaskMaintenance(
    private val store: TransferStore, private val publication: PhotoPublication,
    private val catalog: ImportCatalogAccess, private val paused: StateFlow<Boolean>
) {
    suspend fun restore() {
        for (task in store.tasks.value) {
            if (task.status == DownloadStatus.COMPLETED) continue
            if (task.output.uri != null || task.output.offset > 0 || task.output.review) reconcile(task)
        }
    }

    suspend fun resumePublication() {
        for (task in store.tasks.value) {
            if (paused.value) return
            if (task.status == DownloadStatus.WAITING && task.needsPublication && !task.output.review) reconcile(task)
        }
    }

    suspend fun cancel(id: String) {
        val task = store.cancel(id) ?: return
        if (task.output.uri == null) catalog.settled(task) else reconcile(task, cleanup = true)
    }

    private data class Retry(val expected: TransferTask, val pending: TransferTask)

    /** Resolve local work first. Admit the remaining IDs in one transaction, rechecking every row against concurrent changes. */
    suspend fun retry(ids: Set<String>, connected: (TransferTask) -> Boolean): List<TransferTask> {
        val candidates = mutableMapOf<String, Retry>()
        for (task in store.tasks.value) {
            if (task.id !in ids || !task.canRetry) continue
            val checked = if (task.output.uri == null && !task.output.review && task.output.offset == 0L) task else reconcile(task) ?: continue
            val missing = task.output.issue == FileIssue.MISSING && checked.output.issue == FileIssue.MISSING
            if (checked.status == DownloadStatus.COMPLETED || (!missing && (checked.output.review || checked.output.prepared > 0L)) ||
                (checked.status == DownloadStatus.CANCELLED && checked.output.uri != null)) continue
            if (!checked.owner.stable || checked.onDisconnect == ResumeAction.RESELECT) continue
            val pending = checked.copy(status = DownloadStatus.WAITING, cancelRequested = false,
                output = if (missing) FileCheckpoint() else checked.output,
                missingUri = if (missing) checked.output.uri else checked.missingUri,
                variant = if (missing) checked.requested else checked.variant)
            candidates[task.id] = Retry(checked, pending)
        }
        if (candidates.isEmpty()) return emptyList()
        return catalog.admit { records ->
            val admitted = mutableListOf<TransferTask>()
            val tasks = records.map { current ->
                val candidate = candidates[current.id]?.takeIf { it.expected == current } ?: return@map current
                val pending = candidate.pending
                val ready = if (pending.onDisconnect == ResumeAction.NEW_OFFER || !connected(pending)) pending.waitForSource()
                else pending.copy(resume = ResumeAction.RECONNECT, message = "等待原机身重新确认相机文件")
                admitted += ready
                ready
            }
            TaskEdit(tasks, admitted)
        }
    }

    private suspend fun reconcile(expected: TransferTask, cleanup: Boolean = false): TransferTask? {
        val result = store.execute(expected, 0, local = true) { work ->
            val task = work.task.recoverCompletedWrite()
            val checked = when {
                cleanup -> publication.cleanupConfirmed(task)
                task.needsPublication && !paused.value -> {
                    work.preparePublication(task)
                    publication.publishPrepared(task)
                }
                else -> publication.inspect(task)
            }
            work.finish(checked)
            checked
        }
        if (result != null && !result.pending && (cleanup || expected != result)) catalog.settled(result)
        return result
    }
}
