package org.prooftray.app.camera

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.sync.Mutex
import org.prooftray.app.domain.DownloadVariant

/** One lease per phone selection. A pending camera push waits through busy replies and the last file of that batch. */
internal class SonyTransferGate {
    private val mode = Mutex()
    private val queuedPull = AtomicBoolean()
    @Volatile var selecting = false
        private set
    @Volatile private var pulling: String? = null
    private data class Offer(val photo: RemotePhoto, val size: DownloadVariant)
    @Volatile private var offer: Offer? = null
    @Volatile var wakeDownloads: () -> Unit = {}

    fun tryPull(batchId: String): Boolean {
        queuedPull.set(true)
        if (!mode.tryLock()) return false
        queuedPull.set(false)
        pulling = batchId
        return true
    }

    fun endPull(batchId: String) {
        check(pulling == batchId)
        pulling = null
        release()
    }

    private fun release() {
        mode.unlock()
        if (queuedPull.getAndSet(false)) wakeDownloads()
    }

    fun accepts(task: CameraDownload): Boolean {
        if (task.photo.selectionStamp == null) return !selecting && (pulling == null || pulling == task.batchId)
        val current = offer ?: return false
        return selecting && current.size == task.variant && current.photo.asset.id == task.photo.asset.id &&
            current.photo.selectionStamp == task.photo.selectionStamp && current.photo.handle == task.photo.handle
    }

    /** Only the entry just read from this live camera list can be claimed by the shared download worker. */
    suspend fun <T> offer(photo: RemotePhoto, variant: DownloadVariant, receive: suspend () -> T): T {
        check(selecting && offer == null && photo.selectionStamp != null)
        offer = Offer(photo, variant)
        try { return receive() } finally { offer = null }
    }

    suspend fun <T> browse(block: suspend () -> T): T {
        mode.lock()
        try { return block() } finally { release() }
    }

    suspend fun <T> push(block: suspend () -> T): T {
        mode.lock()
        selecting = true
        try { return block() }
        finally {
            selecting = false
            mode.unlock()
            wakeDownloads()
        }
    }
}
