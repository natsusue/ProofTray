package org.prooftray.app.camera.sony

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.sync.Mutex
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.camera.task.TransferTask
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

    fun accepts(task: TransferTask) = accepts(task.photo, task.requested, task.batchId)

    private fun accepts(photo: RemotePhoto, size: DownloadVariant, batch: String): Boolean {
        if (photo.selectionStamp == null) return !selecting && (pulling == null || pulling == batch)
        val current = offer ?: return false
        return selecting && current.size == size && current.photo.asset.id == photo.asset.id &&
            current.photo.selectionStamp == photo.selectionStamp && current.photo.handle == photo.handle
    }

    /** Only the entry just read from this live camera list can claim the push transfer. */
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

/** A newly enumerated file must not replace the identity saved with the previous checkpoint. */
internal fun RemotePhoto.matchesOffer(other: RemotePhoto): Boolean {
    if (cameraIdentity != other.cameraIdentity || storage != other.storage || captured != other.captured ||
        asset.id != other.asset.id || asset.cameraFileKey != other.asset.cameraFileKey || asset.sizeBytes != other.asset.sizeBytes ||
        asset.name != other.asset.name || catalogVersion != other.catalogVersion ||
        (asset.cameraContentKey != null && asset.cameraContentKey != other.asset.cameraContentKey)) return false
    if (selectionStamp == other.selectionStamp) return true
    return selectionStamp != null && other.selectionStamp != null && (asset.cameraContentKey != null || captured.isNotBlank())
}
