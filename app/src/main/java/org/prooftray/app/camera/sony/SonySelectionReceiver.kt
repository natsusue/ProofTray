package org.prooftray.app.camera.sony

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import org.prooftray.app.camera.CameraBrowseSession
import org.prooftray.app.camera.cameraPhoto
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.jpegRepresentationKey

/** One listener per live Sony session. A failed batch never consumes the next notification. */
internal class SonySelectionReceiver(
    private val host: SonyTransferHost, private val repository: PhotoRepository, private val report: (Boolean, String) -> Unit
) {
    suspend fun listen(session: CameraBrowseSession, once: Boolean = false) {
        val selection = session.link.sony.selectionSession()
        if (once || (host.camera.value.sonyTransferReady && selection.current.state == SonySelectionState.WAITING)) {
            session.link.sony.transferNotified()
        }
        if (once) return receive(session, selection, selection.current)

        report(true, "等待机身选片发送")
        selection.events.collect { signal ->
            when (signal.state) {
                SonySelectionState.WAITING, SonySelectionState.CLOSED -> Unit
                SonySelectionState.PAUSE -> report(true, "机身已暂停发送，请在机身继续")
                SonySelectionState.CANCEL -> report(true, "已取消本批发送，等待机身重新选片")
                SonySelectionState.START -> try {
                    receive(session, selection, signal)
                } catch (stop: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    if (host.wifiSession()?.link !== session.link) throw stop
                } catch (failure: Exception) {
                    if (!session.link.connected) throw failure
                    report(true, "${failure.message ?: "本批选片接收失败"}，等待机身重新发送")
                }
            }
        }
    }

    private suspend fun receiveVirtual(session: CameraBrowseSession, selection: SonySelectionSession, signal: SonySelectionSignal) {
        val link = session.link
        val stamp = signal.version.toLong()
        var complete = false
        var deferred = 0
        try {
            val handles = link.sony.beginVirtualSelection(signal)
            val history = repository.importedKeys().toMutableSet()
            for ((index, handle) in handles.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (!link.connected || signal != selection.current) return
                val (info, reduced) = link.sony.virtualSelectionInfo(handle, stamp)
                val remote = cameraPhoto(info, handle, session) { null } ?: continue
                val photo = remote.copy(asset = remote.asset.copy(inImportList = false), selectionStamp = stamp)
                val variant = if (reduced) DownloadVariant.CAMERA_JPEG else DownloadVariant.ORIGINAL
                val key = if (reduced) jpegRepresentationKey(photo.asset) else photo.asset.cameraFileKey
                if (key in history) continue
                if (photo.asset.sizeBytes == 0L) { deferred++; continue }
                report(true, "机身选片 · ${index + 1} / ${handles.size}")
                val status = host.schedulerFor(session).offer(photo, variant, selection, signal)
                if (signal != selection.current || !link.connected) return
                when (status) {
                    SonyOffer.SAVED -> if (key != null) history.add(key)
                    SonyOffer.CANCELLED -> Unit
                    SonyOffer.DEFERRED -> deferred++
                    SonyOffer.INTERRUPTED -> error("机身选片导入中断")
                }
            }
            check(deferred == 0) { "本批有 $deferred 张尚未保存，请查看任务或重新发送" }
            complete = true
            report(true, "本批机身选片接收完成")
        } finally {
            if (link.connected) link.sony.endVirtualSelection(cancelled = !complete)
        }
    }

    private suspend fun receive(session: CameraBrowseSession, selection: SonySelectionSession, signal: SonySelectionSignal) {
        val link = session.link
        while (selection.current == signal && host.wifiSession()?.link === link) {
            report(true, when {
                !host.visible.value -> "机身已有选片，回到前台后接收"
                host.camera.value.paused -> "机身已有选片，恢复队列后接收"
                else -> "等待手机选片收尾，再接收机身选片"
            })
            combine(host.camera, selection.events, host.visible) { camera, event, visible ->
                (visible && !camera.paused) || !camera.connected || camera.generation != session.generation || event != signal
            }.first { it }
            if (selection.current != signal || host.wifiSession()?.link !== link) return
            // The app can leave the foreground while a phone-initiated transfer still owns the mode.
            val started = link.sony.transferGate.push {
                currentCoroutineContext().ensureActive()
                if (selection.current != signal || host.wifiSession()?.link !== link) return@push false
                if (!host.visible.value || host.camera.value.paused) return@push false
                host.selectionBatch(session.generation, signal.version)
                try { receiveBatch(session, selection, signal) }
                finally {
                    try { if (link.connected) selection.disable() }
                    finally { host.selectionBatch(session.generation, null) }
                }
                true
            }
            if (started) return
        }
    }

    private suspend fun receiveBatch(session: CameraBrowseSession, selection: SonySelectionSession, signal: SonySelectionSignal) {
        if (session.link.sony.virtualSelection) {
            receiveVirtual(session, selection, signal)
            return
        }
        report(true, "等待机身准备选片列表")
        if (!selection.enable(signal)) return
        val history = repository.importedKeys().toMutableSet()
        val processed = hashSetOf<SonyFileRef>()
        var deferred = 0
        do {
            val entries = selection.begin(signal)
            for ((index, entry) in entries.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (!session.link.connected || selection.current != signal) return
                val file = entry.file
                if (!processed.add(file.ref)) continue
                val photo = cameraPhoto(file.info(), file.ref.id, session) { null }?.copy(selectionStamp = file.modifiedUtc)
                val variant = if (entry.reduced) DownloadVariant.CAMERA_JPEG else DownloadVariant.ORIGINAL
                val key = photo?.let { if (entry.reduced) jpegRepresentationKey(it.asset) else it.asset.cameraFileKey }
                if (file.size == 0L) { deferred++; continue }
                if (photo == null || key in history) {
                    selection.skip(file)
                    continue
                }
                report(true, "机身选片发送 · ${index + 1} / ${entries.size}")
                val status = host.schedulerFor(session).offer(photo, variant, selection, signal)
                if (!session.link.connected || selection.current != signal) return
                when (status) {
                    SonyOffer.SAVED -> if (key != null) history.add(key)
                    SonyOffer.CANCELLED -> selection.skip(file)
                    // A local failure does not grant permission to mark this entry as skipped on the camera.
                    SonyOffer.DEFERRED -> deferred++
                    SonyOffer.INTERRUPTED -> error("本批选片传输中断，请在机身重新发送")
                }
            }
        } while (selection.takeAppend(signal))
        check(deferred == 0) { "本批有 $deferred 张尚未保存，请查看任务或重新发送" }
        report(true, "本批机身选片接收完成，等待下一批")
    }
}
