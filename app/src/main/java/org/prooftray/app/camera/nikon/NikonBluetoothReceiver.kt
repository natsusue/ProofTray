package org.prooftray.app.camera.nikon

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.prooftray.app.camera.CameraFileChanged
import org.prooftray.app.camera.CameraOutputException
import org.prooftray.app.camera.PtpResponseException
import org.prooftray.app.camera.UnsupportedCameraImage
import org.prooftray.app.camera.cameraPhoto
import org.prooftray.app.camera.validateCameraFile
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.jpegRepresentationKey

internal class NikonTransferPaused : Exception("导入队列已暂停，请先恢复队列")

/** Owns marked-file processing for one identified RFCOMM session, independently of radio handoff and idle timing. */
internal class NikonBluetoothReceiver(
    private val host: NikonTransferHost, private val radio: NikonClassicControl, private val link: BluetoothLssLink,
    private val address: String, private val source: String, private val model: String, private val history: MutableSet<String>,
    private val transfers: NikonBluetoothTransfers, private val retryId: String?
) {
    data class Batch(val complete: Boolean, val empty: Boolean, val changed: Boolean, val busy: PtpResponseException?)
    private var recheckedWithoutProgress = false

    init { transfers.includeDeliveredFallbacks(history) }

    suspend fun receive(preferred: DownloadVariant, progress: (String) -> Unit, saved: (String) -> Unit): Batch {
        val revision = host.ble.transferRequest(radio)
        link.startAutomatic()
        val selection = link.pendingImages()
        val marked = selection.handles.toSet()
        var busy: PtpResponseException? = null
        var received = false
        var complete = !selection.hasUnsupportedEntries && selection.movies == 0
        val waiting = transfers.waiting(marked, retryId)
        val byHandle = waiting.associateBy { it.photo.handle }
        val handles = marked + byHandle.keys
        for ((index, handle) in handles.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (link.transferStopped) { complete = false; break }
            if (host.camera.value.paused) throw NikonTransferPaused()
            try {
                val queued = byHandle[handle]
                val photo = cameraPhoto(link.objectInfo(handle), handle, source, model, queued?.photo)
                if (photo == null || photo.asset.sizeBytes == 0L) { complete = false; continue }
                if (handle !in marked && queued != null) validateCameraFile(queued.photo, photo, recovering = true)
                val matching = waiting.filter { it.photo.asset.id == photo.asset.id }
                val task = matching.firstOrNull { it.id == retryId } ?: matching.firstOrNull { it.requested == preferred }
                    ?: matching.firstOrNull()
                if (task != null) validateCameraFile(task.photo, photo, recovering = true)
                val requested = task?.requested ?: preferred
                val variant = link.imageSize(photo, requested)
                val key = jpegRepresentationKey(photo.asset, variant)
                if (key in history || jpegRepresentationKey(photo.asset, requested) in history) continue
                if (transfers.blocked(photo, requested, variant)) { complete = false; continue }
                progress("蓝牙便携图 · ${index + 1} / ${handles.size}")
                val imported = transfers.receive(photo, requested, task) {
                    host.ble.receiveImage(address) { partial -> link.receiveImage(photo, partial, variant) }
                }
                history += key
                history += jpegRepresentationKey(photo.asset, requested)
                received = true
                saved(imported)
            } catch (_: CameraFileChanged) {
                complete = false
            } catch (_: CameraOutputException) {
                complete = false
            } catch (_: UnsupportedCameraImage) {
                complete = false
            } catch (error: PtpResponseException) {
                if (error.receivedBytes > 0) throw error
                when (error.response) {
                    0x2013, 0x2019, 0xa20c -> busy = error
                    0x2006, 0x2009, 0x200a, 0x2010, 0xa20d -> Unit
                    else -> throw error
                }
                complete = false
            }
        }
        // Do not acknowledge a stale snapshot. A repeated START with no new files gets only one extra scan.
        val changed = !link.transferStopped && link.takeListChange() && (received || !recheckedWithoutProgress)
        recheckedWithoutProgress = changed && !received
        if (!changed) {
            if (complete || link.transferStopped) link.finishAutomatic()
            host.ble.acknowledgeTransferRequest(radio, revision)
        }
        return Batch(complete, handles.isEmpty(), changed, busy)
    }
}
