package org.prooftray.app.camera.runtime

import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.camera.busyBeforeData
import org.prooftray.app.camera.task.ResumeAction
import org.prooftray.app.domain.DownloadVariant

/** An unidentified standard PTP endpoint can only serve originals. */
internal class StandardWifiTransfers(override val access: WifiTransfers) : WifiScheduler {
    private val timers = TransferTimers()

    override fun wake() = timers.wake()

    override suspend fun enqueue(photos: List<RemotePhoto>, variant: DownloadVariant, automatic: Boolean): Int {
        require(variant == DownloadVariant.ORIGINAL && photos.none { it.selectionStamp != null })
        return try {
            access.admit(photos, variant, automatic, onDisconnect = { ResumeAction.RECONNECT }).added.size
        } finally { wake() }
    }

    override suspend fun run() {
        access.imports.awaitReady()
        val notices = ImportNotices(access.imports)
        try {
            while (access.live) {
                val task = if (!access.available) null else access.tasks.firstOrNull {
                    it.requested == DownloadVariant.ORIGINAL && it.photo.selectionStamp == null &&
                        access.eligible(it) && timers.ready(it)
                }
                if (task == null) {
                    notices.flush()
                    timers.awaitChange()
                    continue
                }
                val result = access.receive(task, interrupted = { current, error ->
                    val retry = if (error.busyBeforeData()) timers.busy(current) else null
                    retry ?: current.failed(error)
                }) { work, photo ->
                    check(photo.asset.sizeBytes > 0 && photo.asset.sizeBytes != 0xffff_ffffL) { "机身未提供可验证的原片大小" }
                    access.original(work, photo, reserveBytes = 1)
                }
                if (result?.status != DownloadStatus.QUEUED) timers.finished(task.id)
                if (result != null) notices.saved(result)
                else if (task in access.tasks && access.available) timers.awaitChange()
            }
        } finally { notices.flush() }
    }
}
