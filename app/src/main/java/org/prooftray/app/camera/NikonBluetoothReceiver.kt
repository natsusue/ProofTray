package org.prooftray.app.camera

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.jpegRepresentationKey

internal class NikonTransferPaused : Exception("导入队列已暂停，请先恢复队列")

/** Owns marked-file processing for one identified RFCOMM session, independently of radio handoff and idle timing. */
internal class NikonBluetoothReceiver(
    private val host: NikonTransferHost, private val link: BluetoothLssLink, private val address: String, private val source: String,
    private val model: String, private val history: MutableSet<String>, private val retry: Boolean
) {
    data class Batch(val complete: Boolean, val empty: Boolean, val changed: Boolean, val busy: PtpResponseException?)
    private var recheckedWithoutProgress = false

    init {
        // Honor a delivered fallback in this request without claiming an 8MP file exists in the photo library.
        for (task in host.camera.value.tasks) {
            if (task.channel == DownloadChannel.BLUETOOTH && task.photo.cameraIdentity == source && task.status == DownloadStatus.COMPLETED &&
                task.variant != task.requestedVariant && task.outputAsset().cameraFileKey in history) {
                history += jpegRepresentationKey(task.photo.asset, task.requestedVariant)
            }
        }
    }

    suspend fun receive(preferred: DownloadVariant, progress: (String) -> Unit, saved: (String) -> Unit): Batch {
        link.startAutomatic()
        val selection = link.pendingImages()
        val marked = selection.handles.toSet()
        var busy: PtpResponseException? = null
        var received = false
        var complete = !selection.hasUnsupportedEntries && selection.movies == 0
        val waiting = host.camera.value.tasks.filter {
            it.channel == DownloadChannel.BLUETOOTH && it.status == DownloadStatus.WAITING && it.photo.cameraIdentity == source &&
                !it.cancelRequested && !it.protectedOutput && it.preparedBytes == 0L && (it.resumeOnConnect || retry || it.photo.handle in marked)
        }.associateBy { it.photo.handle }
        val handles = marked + waiting.keys
        for ((index, handle) in handles.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (link.transferStopped) { complete = false; break }
            if (host.camera.value.paused) throw NikonTransferPaused()
            try {
                val queued = waiting[handle]
                val photo = cameraPhoto(link.objectInfo(handle), handle, source, model, queued?.photo)
                if (photo == null || photo.asset.sizeBytes == 0L) { complete = false; continue }
                if (handle !in marked && queued != null) validateCameraFile(queued.photo, photo, recovering = true)
                val task = queued?.takeIf { it.photo.asset.id == photo.asset.id }
                val requested = if (handle in marked && !retry) preferred else task?.requestedVariant ?: preferred
                val variant = link.imageSize(photo, requested)
                val key = jpegRepresentationKey(photo.asset, variant)
                if (key in history || jpegRepresentationKey(photo.asset, requested) in history) continue
                if (blocked(key)) { complete = false; continue }
                progress("蓝牙便携图 · ${index + 1} / ${handles.size}")
                val imported = host.receiveBluetooth(photo, variant) {
                    host.ble.receiveImage(address) { partial -> link.receiveImage(photo, partial, variant) }
                }
                history += key
                received = true
                saved(imported)
            } catch (_: CameraFileChanged) {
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
            host.ble.acknowledgeTransferRequest()
        }
        return Batch(complete, handles.isEmpty(), changed, busy)
    }

    private fun blocked(key: String) = host.camera.value.tasks.any {
        it.channel == DownloadChannel.BLUETOOTH && (it.status == DownloadStatus.CANCELLED || it.cancelRequested ||
            it.protectedOutput || (it.pending && it.preparedBytes > 0)) && jpegRepresentationKey(it.photo.asset, it.requestedVariant) == key
    }
}
