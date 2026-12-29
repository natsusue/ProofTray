package org.prooftray.app.camera.nikon

import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.camera.nikonDeliveredSize
import org.prooftray.app.camera.runtime.ImportNotices
import org.prooftray.app.camera.runtime.TransferTimers
import org.prooftray.app.camera.runtime.WifiScheduler
import org.prooftray.app.camera.runtime.WifiTransfers
import org.prooftray.app.camera.runtime.busyBeforeData
import org.prooftray.app.camera.runtime.failed
import org.prooftray.app.camera.runtime.original
import org.prooftray.app.camera.runtime.portable
import org.prooftray.app.camera.task.ResumeAction
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.data.sourceGeometry
import org.prooftray.app.domain.DownloadVariant

internal const val NIKON_RESERVE_BYTES = 100L * 1024 * 1024

/** Manual selections, object events and station-mode deliveries use the same identified Nikon connection. */
internal class NikonWifiTransfers(override val access: WifiTransfers) : WifiScheduler {
    private val timers = TransferTimers()

    override fun wake() = timers.wake()

    override suspend fun enqueue(photos: List<RemotePhoto>, variant: DownloadVariant, automatic: Boolean): Int {
        require(photos.none { it.selectionStamp != null })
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
                    it.photo.selectionStamp == null && access.eligible(it) && timers.ready(it)
                }
                if (task == null) {
                    notices.flush()
                    timers.awaitChange()
                    continue
                }
                val result = access.receive(task, interrupted = ::interrupted) { work, photo ->
                    if (work.task.requested == DownloadVariant.ORIGINAL) {
                        check(photo.asset.sizeBytes > 0 && photo.asset.sizeBytes != 0xffff_ffffL) { "机身未提供可验证的原片大小" }
                        access.original(work, photo, NIKON_RESERVE_BYTES)
                    } else {
                        access.portable(work, photo, NIKON_RESERVE_BYTES,
                            delivered = { size, format -> nikonDeliveredSize(size, photo.asset.format, format) },
                            geometry = {
                                access.host.read(access.session) { it.protocol.photoHeader(photo) }?.sourceGeometry(photo.asset.format)
                            })
                    }
                }
                if (result?.status != DownloadStatus.QUEUED) timers.finished(task.id)
                if (result != null) notices.saved(result)
                else if (task in access.tasks && access.available) timers.awaitChange()
            }
        } finally { notices.flush() }
    }

    private fun interrupted(task: TransferTask, failure: Exception): TransferTask {
        if (failure.busyBeforeData()) timers.busy(task)?.let { return it }
        return task.failed(failure)
    }
}
