package org.prooftray.app.camera.nikon

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.prooftray.app.camera.CameraFileChanged
import org.prooftray.app.camera.CameraOutputException
import org.prooftray.app.camera.PtpResponseException
import org.prooftray.app.camera.UnsupportedCameraImage
import org.prooftray.app.camera.cameraPhoto
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.camera.validateCameraFile
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.jpegRepresentationKey

internal class NikonTransferPaused : Exception("导入队列已暂停，请先恢复队列")

internal data class NikonBatchEntry(val handle: Long, val waiting: TransferTask?)

/** A selective retry reads the current list for context but never expands the user's selection. */
internal fun nikonBatchEntries(marked: Set<Long>, waiting: List<TransferTask>, retryIds: Set<String>?): List<NikonBatchEntry> {
    if (retryIds != null) return waiting.filter { it.id in retryIds }.map { NikonBatchEntry(it.photo.handle, it) }
    val byHandle = waiting.associateBy { it.photo.handle }
    return (marked + byHandle.keys).map { NikonBatchEntry(it, byHandle[it]) }
}

/** Owns marked-file processing for one identified RFCOMM session, independently of radio handoff and idle timing. */
internal class NikonBluetoothReceiver(
    private val host: NikonTransferHost, private val radio: NikonClassicControl, private val link: BluetoothLssLink,
    private val address: String, private val source: String, private val model: String, private val history: MutableSet<String>,
    private val transfers: NikonBluetoothTransfers, private val retryIds: Set<String>?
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
        val waiting = transfers.waiting(marked, retryIds)
        val entries = nikonBatchEntries(marked, waiting, retryIds)
        val coversList = retryIds == null || entries.mapTo(hashSetOf()) { it.handle }.containsAll(marked)
        var complete = coversList && !selection.hasUnsupportedEntries && selection.movies == 0
        for ((index, entry) in entries.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (link.transferStopped) { complete = false; break }
            if (host.camera.value.paused) throw NikonTransferPaused()
            val (handle, queued) = entry
            try {
                val photo = cameraPhoto(link.objectInfo(handle), handle, source, model, queued?.photo)
                if (photo == null || photo.asset.sizeBytes == 0L) {
                    transfers.unavailable(queued, "机身文件尚未就绪，请等待写卡完成后重试")
                    complete = false
                    continue
                }
                val task = if (retryIds != null || handle !in marked) queued else {
                    val matching = waiting.filter { it.photo.asset.id == photo.asset.id }
                    matching.firstOrNull { it.requested == preferred } ?: matching.firstOrNull()
                }
                if (task != null) validateCameraFile(task.photo, photo, recovering = task.output.uri != null || handle !in marked)
                val requested = task?.requested ?: preferred
                val variant = link.imageSize(photo, requested)
                val key = jpegRepresentationKey(photo.asset, variant)
                if (key in history || jpegRepresentationKey(photo.asset, requested) in history) {
                    transfers.unavailable(task, "已有该规格的导入记录，请在图库中核对")
                    continue
                }
                if (transfers.blocked(photo, requested, variant)) { complete = false; continue }
                progress("蓝牙便携图 · ${index + 1} / ${entries.size}")
                val imported = transfers.receive(photo, requested, task) {
                    host.ble.receiveImage(address) { partial -> link.receiveImage(photo, partial, variant) }
                }
                history += key
                history += jpegRepresentationKey(photo.asset, requested)
                received = true
                saved(imported)
            } catch (changed: CameraFileChanged) {
                transfers.unavailable(queued, changed.message ?: "原文件已发生变化，请重新选择照片")
                complete = false
            } catch (_: CameraOutputException) {
                complete = false
            } catch (_: UnsupportedCameraImage) {
                complete = false
            } catch (error: PtpResponseException) {
                if (error.receivedBytes > 0) throw error
                transfers.unavailable(queued, error.message ?: "相机暂时无法提供这张照片")
                when (error.response) {
                    0x2013, 0x2019, 0xa20c -> busy = error
                    0x2006, 0x2009, 0x200a, 0x2010, 0xa20d -> Unit
                    else -> throw error
                }
                complete = false
            }
        }
        // Do not acknowledge a stale snapshot. A repeated START with no new files gets only one extra scan.
        val appended = !link.transferStopped && link.takeListChange()
        if (retryIds != null && appended) complete = false
        val changed = retryIds == null && appended && (received || !recheckedWithoutProgress)
        recheckedWithoutProgress = changed && !received
        if (!changed) {
            if (complete || link.transferStopped) link.finishAutomatic()
            if (retryIds == null || complete) host.ble.acknowledgeTransferRequest(radio, revision)
        }
        return Batch(complete, entries.isEmpty(), changed, busy)
    }
}
