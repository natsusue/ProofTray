package org.prooftray.app.camera.runtime

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.prooftray.app.camera.AutoDownloadState
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.task.TaskEdit
import org.prooftray.app.camera.task.TransferStore
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.PhotoAsset

/** Serializes catalog membership changes against admission without holding the task lock across a gallery operation. */
internal class ImportCatalogAccess(
    private val store: TransferStore, private val repository: PhotoRepository, private val changed: suspend () -> Unit
) {
    private val membership = Mutex()

    suspend fun <T> admit(change: (List<TransferTask>) -> TaskEdit<T>): T = membership.withLock { store.edit(change) }

    suspend fun queued(added: List<TransferTask>) {
        if (added.isEmpty()) return
        merge(added.map {
            val status = if (it.variant == DownloadVariant.ORIGINAL) DownloadState.QUEUED else DownloadState.REMOTE
            it.photo.asset.copy(downloadState = status)
        })
    }

    suspend fun settled(task: TransferTask) {
        when {
            task.status == DownloadStatus.COMPLETED -> changed()
            task.status == DownloadStatus.CANCELLED && task.variant == DownloadVariant.ORIGINAL -> restoreRemote(listOf(task))
        }
    }

    suspend fun clearFinished() = membership.withLock {
        val removed = store.edit { records ->
            val (ended, remaining) = records.partition { it.canClearHistory }
            TaskEdit(remaining, ended)
        }
        restoreRemote(removed.filter { it.status == DownloadStatus.WAITING && it.variant == DownloadVariant.ORIGINAL })
    }

    suspend fun clearHistory(automatic: () -> AutoDownloadState) = membership.withLock {
        repository.clearImportHistory {
            val running = automatic()
            running.checking || running.transferring || store.tasks.value.any {
                it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING
            }
        }
        changed()
    }

    suspend fun <T> whenIdle(source: String?, ids: Set<String>?, block: suspend () -> T): T = membership.withLock {
        check(store.tasks.value.none {
            it.pending && (source == null || it.owner.sourceId == source) && (ids == null || it.photo.asset.id in ids)
        }) { "请先完成或取消待传输任务，再修改选片列表" }
        block()
    }

    suspend fun hide(source: String?, ids: Set<String>) = whenIdle(source, ids) { repository.hideImportSelection(source, ids) }

    private suspend fun restoreRemote(tasks: List<TransferTask>) {
        if (tasks.isNotEmpty()) merge(tasks.map { it.photo.asset.copy(downloadState = DownloadState.REMOTE) }, resetQueued = true)
    }

    private suspend fun merge(photos: List<PhotoAsset>, resetQueued: Boolean = false) {
        repository.mergeCameraAssets(photos, resetQueued)
        changed()
    }
}
