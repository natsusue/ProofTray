package org.prooftray.app.camera.runtime

import android.os.SystemClock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.camera.CatalogRetry
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.PtpResponseException
import org.prooftray.app.camera.core.storage.outputAsset
import org.prooftray.app.camera.task.ResumeAction
import org.prooftray.app.camera.task.TransferTask

/** Confined to one session's scheduler. Signals may come from any thread. */
internal class TransferTimers {
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val attempts = mutableMapOf<String, CatalogRetry>()
    private val notBefore = mutableMapOf<String, Long>()

    fun wake() { changes.trySend(Unit) }

    fun ready(task: TransferTask): Boolean = (notBefore[task.id] ?: 0) <= SystemClock.elapsedRealtime()

    suspend fun awaitChange() {
        val now = SystemClock.elapsedRealtime()
        if (notBefore.entries.removeAll { it.value <= now }) return
        val next = notBefore.values.minOrNull()
        if (next == null) changes.receive() else withTimeoutOrNull(next - now) { changes.receive() }
    }

    fun busy(task: TransferTask): TransferTask? {
        val wait = attempts.getOrPut(task.id) { CatalogRetry() }.next() ?: return null
        notBefore[task.id] = SystemClock.elapsedRealtime() + wait
        return task.copy(status = DownloadStatus.QUEUED, message = "机身忙，${wait / 1000} 秒后重试")
    }

    fun finished(id: String) {
        attempts.remove(id)
        notBefore.remove(id)
    }
}

internal fun Exception.busyBeforeData() = this is PtpResponseException && receivedBytes == 0L && response in setOf(0x2013, 0x2019)

internal fun TransferTask.failed(error: Exception) = copy(
    status = DownloadStatus.WAITING, resume = ResumeAction.RETRY, message = error.message ?: "传输中断，请重试"
)

/** Aggregate manual results while the scheduler drains ready work. Automatic copies are reported individually. */
internal class ImportNotices(private val imports: CameraImports) {
    private var count = 0
    private var lastId: String? = null

    fun saved(task: TransferTask) {
        if (task.status != DownloadStatus.COMPLETED) return
        val id = task.outputAsset().id
        if (task.automatic) imports.announce(1, id, automatic = true)
        else { count++; lastId = id }
    }

    fun flush() {
        lastId?.let { imports.announce(count, it, automatic = false) }
        count = 0
        lastId = null
    }
}
