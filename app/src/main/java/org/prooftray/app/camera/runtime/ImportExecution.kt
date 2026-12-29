package org.prooftray.app.camera.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.core.storage.PhotoPublication
import org.prooftray.app.camera.task.JournalFailure
import org.prooftray.app.camera.task.ResumeAction
import org.prooftray.app.camera.task.TransferExecution
import org.prooftray.app.camera.task.TransferStore
import org.prooftray.app.camera.task.TransferTask

internal data class AttemptResult(val task: TransferTask, val failure: Exception? = null)

/** Holds exactly one file attempt. The source owner decides whether and when failed work can be offered again. */
internal class ImportExecution(
    private val store: TransferStore, private val publication: PhotoPublication, private val catalog: ImportCatalogAccess
) {
    suspend fun run(
        expected: TransferTask, claim: TransferTask, generation: Int, allowed: () -> Boolean,
        cancelInput: (() -> Unit)? = null, interrupted: (TransferTask, Exception) -> TransferTask,
        receive: suspend (TransferExecution) -> TransferTask
    ): AttemptResult? {
        val result = store.execute(expected, generation, claim, allowed = allowed, cancelInput = cancelInput) { work ->
            try {
                work.checkCancelled()
                AttemptResult(receive(work))
            } catch (failure: JournalFailure) { throw failure }
            catch (error: Exception) {
                val saved = withContext(NonCancellable) {
                    if (work.finished) work.task else settle(work, error, interrupted)
                }
                AttemptResult(saved, error)
            }
        }
        if (result != null && !result.task.pending) withContext(NonCancellable) { catalog.settled(result.task) }
        return result
    }

    private suspend fun settle(
        work: TransferExecution, error: Exception, interrupted: (TransferTask, Exception) -> TransferTask
    ): TransferTask {
        if (!work.task.cancelRequested) {
            try {
                val waiting = interrupted(work.task, error)
                val result = publication.inspect(waiting)
                work.finish(result)
                return result
            } catch (cancel: CancellationException) {
                if (!work.task.cancelRequested) throw cancel
            }
        }
        val stopped = work.task.copy(status = DownloadStatus.CANCELLED, resume = ResumeAction.RETRY, message = "已取消")
        work.checkpoint(stopped)
        val result = publication.cleanupConfirmed(stopped)
        work.finish(result)
        return result
    }
}
