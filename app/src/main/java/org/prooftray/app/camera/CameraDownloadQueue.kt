package org.prooftray.app.camera

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.prooftray.app.ImportFeedback
import org.prooftray.app.camera.core.transfer.portableFormat
import org.prooftray.app.data.GalleryPublisher
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.data.sourceGeometry
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.jpegRepresentationKey

/** The Wi-Fi session that queued downloads read from. Connection lifecycle stays with [CameraController]. */
internal interface DownloadSource {
    val identity: String
    fun photo(id: String): RemotePhoto?
    fun remember(photo: RemotePhoto)
    fun session(): CameraBrowseSession?
    fun active(): PtpLink
    fun isLive(link: PtpLink): Boolean
}

/** Persistent import queue for Wi-Fi originals, portable copies and Bluetooth transfers. */
internal class CameraDownloadQueue(
    private val context: Context, private val scope: CoroutineScope, private val state: MutableStateFlow<CameraState>,
    private val requests: Mutex, private val source: DownloadSource, private val published: suspend () -> Unit
) {
    private val repository = PhotoRepository.get(context)
    private val gallery = GalleryPublisher(context)
    private val journal = CameraJournal(context)
    private val outputs = CameraOutputStore(context, gallery)
    private val publication = CameraPublication(context, outputs)
    private val portableSaver = CameraPortableSaver(context, outputs)
    private val fileReceiver = CameraFileReceiver(outputs, requests, source::active)
    private val taskLock = Mutex()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val signals = Channel<Unit>(Channel.CONFLATED)
    private var restored = false

    init {
        wake()
        scope.launch {
            for (signal in signals) {
                var completed = 0
                var lastPhoto: String? = null
                try {
                    resumePublication()
                    while (true) {
                        val first = nextWifiTask() ?: break
                        try {
                            var work: Work? = first
                            while (work != null) {
                                val next = work
                                download(next)?.let { id ->
                                    if (next.task.automatic) announceImports(1, id, automatic = true)
                                    else { completed++; lastPhoto = id }
                                }
                                work = if (first.pull) nextInBatch(first) else null
                            }
                        } finally { if (first.pull) first.session.link.sony.transferGate.endPull(first.task.batchId) }
                    }
                } catch (stop: CancellationException) {
                    throw stop
                } catch (error: Exception) {
                    state.update { it.copy(paused = true, message = "导入任务记录读写失败，队列已暂停：${error.message}") }
                } finally { lastPhoto?.let { announceImports(completed, it, automatic = false) } }
            }
        }
    }

    fun announceImports(count: Int, photoId: String, automatic: Boolean) = ImportFeedback.report(context, count, photoId, automatic)

    fun wake() { signals.trySend(Unit) }

    fun pause(paused: Boolean) {
        state.update { it.copy(paused = paused) }
        wake()
    }

    fun sessionEnded(sourceId: String, generation: Int) {
        scope.launch {
            withTasks { tasks ->
                attempted.entries.removeAll { it.value.generation == generation }
                val camera = state.value
                if (camera.connected && camera.sourceId == sourceId && camera.generation != generation) return@withTasks
                // An active writer owns its final fsync, publication or cancellation. Only move unclaimed work here.
                val waiting = tasks.map {
                    if (it.channel == DownloadChannel.WIFI && it.photo.cameraIdentity == sourceId &&
                        it.status == DownloadStatus.QUEUED && !it.cancelRequested && it.id !in cancelled) it.awaitSource() else it
                }
                if (waiting != tasks) saveTasks(waiting)
            }
            wake()
        }
    }

    /** The queue has one consumer. Only this consumer may continue a lease between files. */
    private data class Work(val task: CameraDownload, val session: CameraBrowseSession, val pull: Boolean, val recovering: Boolean)
    private class WifiAttempt(val generation: Int) {
        val busy = CatalogRetry()
        var delayed = false
    }
    private val attempted = mutableMapOf<String, WifiAttempt>()

    private suspend fun nextInBatch(first: Work): Work? {
        val session = first.session
        while (source.isLive(session.link)) {
            nextWifiTask(first)?.let { return it }
            val camera = state.value
            if (camera.paused || !camera.connected || camera.connecting || camera.generation != session.generation) return null
            // A delayed busy retry still owns this batch. Cancellation, pause, disconnect and the timer all wake us.
            if (camera.tasks.none { it.batchId == first.task.batchId && it.status == DownloadStatus.QUEUED &&
                    it.id !in cancelled && !it.cancelRequested && !it.protectedOutput }) return null
            signals.receive()
        }
        return null
    }

    private suspend fun nextWifiTask(owner: Work? = null): Work? = withTasks { tasks ->
        val camera = state.value
        val session = source.session() ?: return@withTasks null
        if (!camera.connected || camera.connecting || camera.paused || (owner != null && owner.session.link !== session.link)) {
            return@withTasks null
        }
        val sony = session.link.protocol as? SonyPtpSession
        val gate = sony?.transferGate
        if (owner == null && sony != null && !sony.transferGate.selecting && sony.virtualSelection &&
            sony.signals.value.state == SonySelectionState.START) return@withTasks null
        val task = tasks.firstOrNull {
            val previous = attempted[it.id]?.takeIf { attempt -> attempt.generation == session.generation }
            (owner == null || it.batchId == owner.task.batchId) &&
                it.channel == DownloadChannel.WIFI && it.photo.cameraIdentity == session.sourceId && it.id !in cancelled &&
                !it.cancelRequested && !it.protectedOutput && !it.confirmResume && it.preparedBytes == 0L &&
                (gate?.accepts(it) ?: (it.photo.selectionStamp == null)) &&
                previous?.delayed != true &&
                (it.status == DownloadStatus.QUEUED || (it.status == DownloadStatus.WAITING && it.resumeOnConnect &&
                    it.photo.selectionStamp == null && previous == null))
        } ?: return@withTasks null
        val pull = task.photo.selectionStamp == null && gate != null
        if (pull && owner == null && gate?.tryPull(task.batchId) != true) return@withTasks null
        try {
            val recovery = task.status == DownloadStatus.WAITING || task.syncedBytes != 0L ||
                (task.photo.selectionStamp == null && source.photo(task.photo.asset.id) == null)
            val active = task.copy(status = DownloadStatus.RUNNING, resumeOnConnect = false,
                message = if (recovery) "正在复核相机、存储卡和断点" else "正在确认相机文件")
            replaceTask(tasks, active)
            if (attempted[task.id]?.generation != session.generation) attempted[task.id] = WifiAttempt(session.generation)
            Work(active, session, pull, recovery)
        } catch (error: Throwable) {
            if (pull && owner == null) gate?.endPull(task.batchId)
            throw error
        }
    }

    /** A busy file releases the command lock while the batch retains its position. */
    private fun deferBusy(task: CameraDownload, session: CameraBrowseSession): CameraDownload {
        val attempt = attempted[task.id] ?: return task
        if (attempt.generation != session.generation || !source.isLive(session.link)) return task
        val wait = attempt.busy.next() ?: return task
        attempt.delayed = true
        scope.launch {
            delay(wait)
            taskLock.withLock {
                if (attempted[task.id] !== attempt) return@launch
                attempt.delayed = false
            }
            wake()
        }
        return task.copy(status = DownloadStatus.QUEUED, message = "机身忙，${wait / 1000} 秒后重试")
    }

    /** A complete, synced copy needs no camera connection even if the app was previously paused. */
    private suspend fun resumePublication() {
        val changed = withTasks { tasks ->
            if (state.value.paused) return@withTasks false
            val updated = tasks.map { task ->
                if (task.status != DownloadStatus.WAITING || task.preparedBytes <= 0 || task.protectedOutput ||
                    task.id in cancelled || task.cancelRequested || state.value.paused) task
                else publication.reconcile(task, allowPublish = true)
            }
            if (updated != tasks) saveTasks(updated)
            updated != tasks
        }
        if (changed) published()
    }

    suspend fun enqueue(photos: List<RemotePhoto>, variant: DownloadVariant, automaticSession: CameraBrowseSession? = null): Int =
        enqueueBatch(photos, variant, automaticSession).added.size

    private data class Enqueued(val added: List<CameraDownload>, val selection: CameraDownload?)

    private suspend fun enqueueBatch(
        photos: List<RemotePhoto>, variant: DownloadVariant, automaticSession: CameraBrowseSession?, batchId: String = UUID.randomUUID().toString()
    ): Enqueued {
        val result = withTasks { tasks ->
            if (automaticSession != null) {
                val camera = state.value
                if (!camera.connected || camera.connecting || camera.generation != automaticSession.generation ||
                    !source.isLive(automaticSession.link) || camera.sourceId != automaticSession.sourceId ||
                    photos.any { it.cameraIdentity != camera.sourceId }) throw CancellationException("自动导入所属会话已结束")
                photos.filter { it.selectionStamp == null }.forEach(source::remember)
            } else check(photos.all { it.selectionStamp == null && source.photo(it.asset.id)?.cameraIdentity == it.cameraIdentity }) {
                "选片列表已更新，请刷新目录后重新选择照片"
            }
            val sony = automaticSession?.link?.make == CameraMake.SONY
            val available = if (sony) photos.associateBy { it.asset.id } else emptyMap()
            val resumed = tasks.map { task ->
                val current = available[task.photo.asset.id]
                if (current != null && task.preparedBytes == 0L && !task.protectedOutput && !task.cancelRequested && task.id !in cancelled &&
                    task.automatic && task.variant == variant && task.status == DownloadStatus.WAITING &&
                    task.photo.matchesOffer(current)) {
                    task.copy(photo = current.copy(volume = task.photo.volume ?: current.volume), batchId = batchId,
                        status = DownloadStatus.QUEUED, message = "已重新确认机身文件，等待续传")
                } else task
            }
            fun identity(photo: RemotePhoto, size: DownloadVariant) =
                if (size == DownloadVariant.ORIGINAL) photo.asset.id else jpegRepresentationKey(photo.asset, size)
            val existing = resumed.filter { it.pending || (sony && it.status == DownloadStatus.CANCELLED) }
                .associateBy { identity(it.photo, it.variant) }
            val open = existing.keys.toMutableSet()
            val fresh = photos.filter { open.add(identity(it, variant)) }
                .map { CameraDownload(UUID.randomUUID().toString(), it, variant = variant, automatic = automaticSession != null, batchId = batchId) }
            if (fresh.isNotEmpty() || resumed != tasks) saveTasks(resumed + fresh)
            val offered = photos.singleOrNull()?.takeIf { it.selectionStamp != null }
            Enqueued(fresh, offered?.let { fresh.singleOrNull() ?: existing[identity(it, variant)] })
        }
        try {
            val queued = if (variant == DownloadVariant.ORIGINAL) DownloadState.QUEUED else DownloadState.REMOTE
            if (result.added.isNotEmpty()) publish(result.added.map { it.photo.asset.copy(downloadState = queued) })
        } finally { wake() }
        return result
    }

    suspend fun receiveSelection(session: CameraBrowseSession, photo: RemotePhoto, variant: DownloadVariant,
        selection: SonySelectionSession, signal: SonySelectionSignal): DownloadStatus? {
        val batchId = UUID.randomUUID().toString()
        val gate = session.link.sony.transferGate
        try {
            return gate.offer(photo, variant) {
                val offered = enqueueBatch(listOf(photo), variant, session, batchId).selection ?: return@offer null
                // Deduplication may find an earlier cancelled selection with the same material but a different list timestamp.
                if (offered.status == DownloadStatus.CANCELLED || offered.cancelRequested) return@offer DownloadStatus.CANCELLED
                if (!gate.accepts(offered)) return@offer DownloadStatus.WAITING
                val camera = combine(state, selection.events) { value, event -> value to event }.first { (value, event) ->
                    event != signal || !value.connected || value.generation != session.generation || value.tasks.none {
                        it.id == offered.id && (it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING)
                    }
                }.first
                if (selection.current != signal || !camera.connected || camera.generation != session.generation) null
                else camera.tasks.firstOrNull { it.id == offered.id }?.status
            }
        } finally {
            // Cancellation can arrive between queue persistence and enqueueBatch returning the assigned task ID.
            withContext(NonCancellable) {
                withTasks { tasks ->
                    val queued = tasks.firstOrNull { it.batchId == batchId && it.status == DownloadStatus.QUEUED }
                    if (queued != null) replaceTask(tasks, queued.copy(status = DownloadStatus.WAITING, resumeOnConnect = false,
                        message = "本批选片已结束，请在机身重新发送"))
                }
            }
        }
    }

    suspend fun clearHistory() {
        val removed = withTasks { tasks ->
            val (ended, remaining) = tasks.partition { it.canClearHistory }
            saveTasks(remaining)
            ended.forEach { cancelled.remove(it.id); attempted.remove(it.id) }
            ended
        }
        publishRemote(removed.filter { it.status == DownloadStatus.WAITING && it.variant == DownloadVariant.ORIGINAL })
    }

    suspend fun clearImportHistory(automatic: () -> AutoDownloadState) {
        // Queue transitions cannot pass the guard while the shared repository mutex and database transaction clear history.
        withTasks { tasks -> repository.clearImportHistory { importHistoryBlockReason(tasks, automatic()) != null } }
        published()
    }

    private fun List<CameraDownload>.containsPending(sourceId: String?, ids: Set<String>?) = any { task ->
        task.pending && (sourceId == null || task.photo.cameraIdentity == sourceId) && (ids == null || task.photo.asset.id in ids)
    }

    suspend fun clearImportListWhenIdle(sourceId: String?, ids: Set<String>?, clear: suspend () -> Unit) = withTasks { tasks ->
        check(!tasks.containsPending(sourceId, ids)) { "请先完成或取消待传输任务，再清空选片列表" }
        clear()
    }

    suspend fun hideImportSelection(sourceId: String?, ids: Set<String>) = withTasks { tasks ->
        check(!tasks.containsPending(sourceId, ids)) { "请先完成或取消待传输任务，再移出列表" }
        repository.hideImportSelection(sourceId, ids)
    }

    /** Called after the task confirmation dialog. A writer already publishing wins over a late cancellation. */
    fun cancel(id: String, cancelBluetooth: () -> Unit) {
        val entry = state.value.tasks.firstOrNull { it.id == id } ?: return
        if (entry.status == DownloadStatus.COMPLETED) return
        cancelled += id
        if (entry.channel == DownloadChannel.BLUETOOTH && entry.status == DownloadStatus.RUNNING) cancelBluetooth()
        scope.launch {
            val stopped = withTasks { tasks ->
                val task = tasks.firstOrNull { it.id == id } ?: return@withTasks null
                if (task.status == DownloadStatus.COMPLETED) return@withTasks null
                val stopping = task.copy(cancelRequested = true, resumeOnConnect = false, message = "正在取消导入")
                if (task.status == DownloadStatus.RUNNING) {
                    replaceTask(tasks, stopping)
                    null
                } else cancelConfirmed(tasks, stopping)
            }
            wake()
            stopped?.let { notifyCancelled(it) }
        }
    }

    suspend fun resumeSonyBatch(generation: Int, batch: String) {
        withTasks { tasks ->
            val session = source.session() ?: return@withTasks
            if (session.generation != generation || session.link.make != CameraMake.SONY) return@withTasks
            val resumed = tasks.map { task ->
                if (task.batchId != batch || task.photo.cameraIdentity != session.sourceId || !task.confirmResume ||
                    task.status != DownloadStatus.WAITING || task.cancelRequested || task.protectedOutput || task.id in cancelled) task
                else {
                    attempted.remove(task.id)
                    task.copy(confirmResume = false, resumeOnConnect = true, message = "正在复核上次的存储卡与照片")
                }
            }
            if (resumed != tasks) saveTasks(resumed)
        }
        wake()
    }

    fun retry(id: String, retryBluetooth: (String) -> Unit) {
        scope.launch {
            val task = withTasks { tasks ->
                val old = tasks.firstOrNull { it.id == id } ?: return@withTasks null
                if (old.status != DownloadStatus.WAITING && old.status != DownloadStatus.CANCELLED) return@withTasks null
                if (tasks.sharedOutput(old)) {
                    replaceTask(tasks, old.copy(protectedOutput = true, resumeOnConnect = false, message = "多条任务引用同一文件，已保留"))
                    return@withTasks null
                }
                val checked = publication.reconcile(old, allowPublish = !state.value.paused)
                if (checked.status == DownloadStatus.COMPLETED || checked.protectedOutput || checked.preparedBytes > 0 ||
                    (checked.status == DownloadStatus.CANCELLED && checked.outputUri != null)) {
                    replaceTask(tasks, checked)
                    return@withTasks null
                }
                cancelled -= id
                attempted.remove(id)
                val selection = checked.photo.selectionStamp != null
                val retry = checked.copy(status = DownloadStatus.WAITING, cancelRequested = false, confirmResume = false,
                    resumeOnConnect = !selection, message = if (selection) "请在机身重新发送本批选片" else "等待重新确认相机文件")
                replaceTask(tasks, retry)
                retry
            }
            if (task == null) { published(); return@launch }
            if (task.channel == DownloadChannel.BLUETOOTH) retryBluetooth(task.photo.cameraIdentity)
            else wake()
        }
    }

    suspend fun receiveBluetooth(photo: RemotePhoto, variant: DownloadVariant, receive: () -> NikonReceivedImage): String {
        val task = withTasks { tasks ->
            val previous = tasks.firstOrNull {
                val sameFile = it.photo.asset.id == photo.asset.id ||
                    (photo.asset.cameraFileKey != null && it.photo.asset.cameraFileKey == photo.asset.cameraFileKey)
                it.channel == DownloadChannel.BLUETOOTH && it.requestedVariant == variant && sameFile && it.status == DownloadStatus.WAITING
            }
            check(previous == null || (!previous.cancelRequested && !previous.protectedOutput && previous.id !in cancelled &&
                previous.preparedBytes == 0L)) {
                "上次保存的相册文件需要先核对"
            }
            val message = "蓝牙正在接收便携副本"
            val next = previous?.copy(photo = photo, status = DownloadStatus.RUNNING, message = message, resumeOnConnect = false)
                ?: CameraDownload(UUID.randomUUID().toString(), photo, DownloadStatus.RUNNING, message = message,
                    variant = variant, automatic = true, channel = DownloadChannel.BLUETOOTH)
            saveTasks(tasks.filterNot { it.id == next.id } + next)
            next
        }
        try {
            currentCoroutineContext().ensureActive()
            checkNotCancelled(task.id)
            publish(listOf(photo.asset))
            val image = receive()
            return saveCameraImage(task.copy(variant = image.variant), image.bytes)
        } catch (error: Exception) {
            val final = interrupted(task.id, error, recoverable = error is BluetoothLinkFailure)
            if (final?.status == DownloadStatus.COMPLETED) return final.outputAsset().id
            throw error
        }
    }

    /** The first queue operation loads and migrates the journal before it can inspect or change the tasks. */
    private suspend fun <T> withTasks(block: suspend (List<CameraDownload>) -> T): T = withContext(Dispatchers.IO) {
        taskLock.withLock {
            if (!restored) restore()
            block(state.value.tasks)
        }
    }

    private suspend fun restore() {
        val stored = journal.load()
        val duplicate = stored.mapNotNull { cameraOutputId(it.outputUri) }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        val recovered = stored.map { old ->
            if (old.status == DownloadStatus.COMPLETED) return@map old
            val task = when {
                old.cancelRequested || old.status == DownloadStatus.CANCELLED -> old.copy(status = DownloadStatus.CANCELLED,
                    cancelRequested = true, resumeOnConnect = false, message = if (old.outputUri == null) "已取消" else "已取消，待确认是否清理副本")
                old.status == DownloadStatus.RUNNING || old.status == DownloadStatus.QUEUED -> old.awaitSource()
                else -> old
            }
            if (cameraOutputId(task.outputUri) in duplicate) task.copy(protectedOutput = true, resumeOnConnect = false,
                message = "多条任务引用同一文件，已保留")
            else publication.reconcile(task, allowPublish = !state.value.paused)
        }
        saveTasks(recovered)
        restored = true
        val originals = recovered.filter { it.status == DownloadStatus.COMPLETED && it.variant == DownloadVariant.ORIGINAL }
            .mapNotNull { it.outputUri?.let(Uri::parse) }
        scope.launch {
            if (recovered != stored) published()
            gallery.restoreIndexOnce("camera-originals-v1", originals)
        }
    }

    /** Own the stream even if cancellation interrupts the dispatcher handoff after the journal update. */
    private suspend fun writeOutput(
        task: CameraDownload, make: CameraMake, payload: Long = 0L, write: suspend (CameraDownload, FileOutputStream) -> Unit
    ): CameraDownload {
        var output: FileOutputStream? = null
        try {
            val writer = withTasks { tasks ->
                val current = tasks.first { it.id == task.id }
                val reserved = reserve(tasks, current, task, payload)
                val descriptor = outputs.openPending(reserved, creating = current.outputUri == null)
                output = ParcelFileDescriptor.AutoCloseOutputStream(descriptor)
                replaceTask(tasks, reserved)
                reserved
            }
            currentCoroutineContext().ensureActive()
            checkNotCancelled(writer.id)
            val stream = checkNotNull(output)
            outputs.checkSpace(stream, writer, make)
            write(writer, stream)
            return writer
        } finally { output?.close() }
    }

    private suspend fun reserve(tasks: List<CameraDownload>, current: CameraDownload, task: CameraDownload, payload: Long): CameraDownload {
        checkNotCancelled(task.id)
        check(current.status == DownloadStatus.RUNNING && !current.cancelRequested && !current.protectedOutput)
        if (current.outputUri != null && (task.portableFormat != current.portableFormat || task.variant != current.variant)) {
            throw CameraOutputException("相机返回的副本格式已变化，请确认上次未完成的副本")
        }
        val row = if (current.outputUri == null) outputs.create(task) else outputs.pending(current)
        check(!tasks.sharedOutput(current.copy(outputUri = row.uri.toString()))) { "该相册文件已关联其他任务" }
        if (repository.assetForUri(row.uri.toString()) != null) throw CameraOutputException("该相册文件已有图库记录，文件已保留")
        if (current.preparedBytes > 0 || cameraOutputAction(current, true, row.bytes) != CameraOutputAction.KEEP_PENDING) {
            throw CameraOutputException("待写入文件与断点记录不一致，文件已保留")
        }
        return current.copy(photo = task.photo, outputUri = row.uri.toString(), outputStamp = row.stamp,
            variant = task.variant, portableFormat = task.portableFormat,
            preparedBytes = 0, payloadBytes = payload, message = if (payload == 0L) "正在接收原片" else "正在保存便携副本")
    }

    private suspend fun saveCameraImage(task: CameraDownload, bytes: ByteArray, link: PtpLink? = null): String {
        val format = portableFormat(bytes)
        val variant = when {
            task.variant == DownloadVariant.ORIGINAL -> {
                check(format == task.photo.asset.format && bytes.size.toLong() == task.photo.asset.sizeBytes) { "原片格式或长度已变化" }
                DownloadVariant.ORIGINAL
            }
            else -> nikonDeliveredSize(task.variant, task.photo.asset.format, format)
        }
        val make = link?.make ?: CameraMake.NIKON
        val writer = writeOutput(task.copy(portableFormat = format, variant = variant), make, bytes.size.toLong()) { _, output ->
            portableSaver.write(output, bytes) { task.id in cancelled }
        }
        val size = portableSaver.finish(writer, bytes, { task.id in cancelled }) {
            requests.withLock {
                if (link != null && link.make == CameraMake.NIKON && source.isLive(link)) link.protocol.photoHeader(task.photo)
                else null
            }?.sourceGeometry(task.photo.asset.format)
        }
        return finishWriting(writer.id, size)
    }

    private suspend fun finishWriting(id: String, size: Long): String = withContext(NonCancellable) {
        val final = withTasks { tasks ->
            val current = tasks.first { it.id == id }
            checkNotCancelled(id)
            check(current.status == DownloadStatus.RUNNING && !current.cancelRequested)
            val prepared = current.copy(received = size, syncedBytes = size, preparedBytes = size, message = "正在完成保存",
                payloadBytes = if (current.variant == DownloadVariant.ORIGINAL) 0 else size)
            // This journal commit must precede clearing IS_PENDING, including after an EXIF rewrite.
            replaceTask(tasks, prepared)
            val saved = publication.reconcile(prepared, allowPublish = true)
            replaceTask(state.value.tasks, saved)
            saved
        }
        check(final.status == DownloadStatus.COMPLETED) { final.message }
        published()
        final.outputAsset().id
    }

    private suspend fun download(work: Work): String? {
        val task = work.task
        val link = work.session.link
        try {
            checkNotCancelled(task.id)
            val current = if (task.photo.selectionStamp != null) task.photo else source.photo(task.photo.asset.id) ?: task.photo
            check(current.cameraIdentity == source.identity && task.photo.cameraIdentity == source.identity) { "已连接的相机与任务不一致" }
            val photo = request(link) { session ->
                session.confirmDownload(current, task.photo, work.session, work.recovering, hasCheckpoint = task.syncedBytes > 0)
            }
            checkNotCancelled(task.id)
            check(source.isLive(link)) { "相机连接已更换" }
            if (photo.selectionStamp == null) source.remember(photo)
            val verified = task.copy(photo = photo)
            if (task.variant != DownloadVariant.ORIGINAL) {
                updateTask(task.id) { it.copy(message = "正在通过 Wi-Fi 获取机内便携副本") }
                val variant = link.portableSize(photo, task.variant, task.batchId)
                val bytes = link.portableImage(photo.handle, photo.selectionStamp, variant == DownloadVariant.CAMERA_JPEG_8MP) {
                    checkNotCancelled(task.id)
                    check(source.isLive(link)) { "机身传图会话已变化" }
                }
                return saveCameraImage(verified.copy(variant = variant), bytes, link)
            }
            check(photo.asset.sizeBytes > 0 && (link.make == CameraMake.SONY || photo.asset.sizeBytes != 0xffff_ffffL)) {
                "机身未提供可验证的文件大小，暂不导入此文件"
            }
            if (work.recovering && verified.syncedBytes > 0L && link.supportsPartial(photo.asset.sizeBytes)) {
                fileReceiver.confirmCheckpoint(verified, link) { checkNotCancelled(task.id) }
            }
            val progress = object : CameraTransferProgress {
                override fun checkCancelled() = checkNotCancelled(task.id)
                override fun received(bytes: Long) {
                    state.update { value -> value.copy(tasks = value.tasks.map { if (it.id == task.id) it.copy(received = bytes) else it }) }
                }
                override suspend fun checkpoint(bytes: Long, message: String) {
                    updateTask(task.id) { it.copy(received = bytes, syncedBytes = bytes, message = message) }
                }
                override suspend fun awaitResume() = awaitUnpaused(task.id, photo, link)
            }
            writeOutput(verified, link.make) { writer, output -> fileReceiver.receive(writer, output, link, progress) }
            return finishWriting(task.id, photo.asset.sizeBytes)
        } catch (error: Exception) {
            val lost = !source.isLive(link) || !state.value.connected || state.value.connecting || state.value.generation != work.session.generation
            Log.w("ProofTray.Camera", "download interrupted; session=${work.session.generation} lost=$lost cancelled=${task.id in cancelled}")
            val busy = retryableCatalogError(error)
            val final = interrupted(task.id, error, recoverable = lost || busy, retry = work.session.takeIf { !lost && busy }, lost = lost)
            return if (final?.status == DownloadStatus.COMPLETED) final.outputAsset().id else null
        }
    }

    private suspend fun <T> request(link: PtpLink, read: (PtpLink) -> T): T = requests.withLock {
        check(source.active() === link) { "相机会话已更换" }
        read(link)
    }

    private suspend fun awaitUnpaused(id: String, photo: RemotePhoto, link: PtpLink) {
        if (!state.value.paused) return
        state.update { it.copy(transmissionPaused = true) }
        try {
            updateTask(id) { it.copy(message = "已暂停，保留断点") }
            fun released(camera: CameraState) = !camera.paused || !camera.connected || id in cancelled || !source.isLive(link)
            if (photo.selectionStamp == null) state.first(::released)
            else {
                val selection = link.sony.selectionSession()
                val signal = selection.current
                selection.checkSelected(photo.handle, photo.selectionStamp)
                combine(state, selection.events) { camera, event -> released(camera) || event != signal }.first { it }
                selection.checkSelected(photo.handle, photo.selectionStamp)
            }
        }
        finally { state.update { it.copy(transmissionPaused = false) } }
        checkNotCancelled(id)
    }

    private fun checkNotCancelled(id: String) {
        if (id in cancelled) throw CancellationException("已取消导入")
    }

    private suspend fun interrupted(id: String, error: Exception, recoverable: Boolean,
        retry: CameraBrowseSession? = null, lost: Boolean = false): CameraDownload? = withContext(NonCancellable) {
        val result = withTasks { tasks ->
            val current = tasks.firstOrNull { it.id == id } ?: return@withTasks null
            if (current.status == DownloadStatus.COMPLETED) return@withTasks current
            if (id in cancelled || current.cancelRequested) return@withTasks cancelConfirmed(tasks, current)
            if (current.protectedOutput) return@withTasks current
            val selection = current.photo.selectionStamp != null
            val reason = if (selection && recoverable) "选片发送中断，请在机身重新发送" else error.message ?: "传输中断"
            val waiting = if (lost) current.awaitSource() else current.copy(status = DownloadStatus.WAITING, received = current.syncedBytes,
                message = reason, resumeOnConnect = recoverable && !selection && !current.protectedOutput)
            val checked = publication.reconcile(waiting)
            val next = if (retry != null && checked.status == DownloadStatus.WAITING && !checked.protectedOutput &&
                checked.preparedBytes == 0L && (current.photo.selectionStamp == null || retry.link.sony.transferGate.accepts(current))) {
                deferBusy(checked, retry)
            } else checked
            replaceTask(tasks, next)
            next
        }
        if (result != null && !result.pending) notifyCancelled(result)
        result
    }

    private fun List<CameraDownload>.sharedOutput(task: CameraDownload): Boolean {
        val id = cameraOutputId(task.outputUri) ?: return task.outputUri != null
        return any { it.id != task.id && cameraOutputId(it.outputUri) == id }
    }

    private suspend fun cancelConfirmed(tasks: List<CameraDownload>, task: CameraDownload): CameraDownload {
        val stopped = task.copy(cancelRequested = true, resumeOnConnect = false, confirmResume = false,
            status = DownloadStatus.CANCELLED, message = "已取消")
        replaceTask(tasks, stopped)
        val checked = if (tasks.sharedOutput(stopped)) stopped.copy(protectedOutput = true, message = "存在其他关联任务，保留相册文件")
            else publication.reconcile(stopped, cleanup = true)
        replaceTask(state.value.tasks, checked)
        return checked
    }

    private suspend fun notifyCancelled(task: CameraDownload) {
        if (task.status == DownloadStatus.COMPLETED) published()
        else if (task.variant == DownloadVariant.ORIGINAL) publishRemote(listOf(task))
    }

    private fun replaceTask(tasks: List<CameraDownload>, updated: CameraDownload) {
        try {
            saveTasks(tasks.map { if (it.id == updated.id) updated else it })
        } catch (error: Exception) {
            // A failed checkpoint can also prevent saving the interruption. The writer is no longer running.
            val previous = tasks.firstOrNull { it.id == updated.id }
            if (previous?.status == DownloadStatus.RUNNING && updated.status != DownloadStatus.RUNNING) {
                val stopped = previous.afterJournalFailure(updated.cancelRequested || updated.id in cancelled)
                attempted.remove(updated.id)
                state.update { camera ->
                    camera.copy(paused = true, tasks = camera.tasks.map { if (it.id == stopped.id) stopped else it })
                }
            }
            throw error
        }
        if (!updated.pending) attempted.remove(updated.id)
    }

    private suspend fun updateTask(id: String, change: (CameraDownload) -> CameraDownload): Unit = withTasks { tasks ->
        saveTasks(tasks.map { if (it.id == id) change(it) else it })
    }

    /** Callers hold [taskLock]; the journal is written before the UI sees the change. */
    private fun saveTasks(updated: List<CameraDownload>) {
        journal.save(updated)
        state.update { it.copy(tasks = updated) }
    }

    private suspend fun publishRemote(items: List<CameraDownload>) {
        if (items.isNotEmpty()) publish(items.map { it.photo.asset.copy(downloadState = DownloadState.REMOTE) }, resetQueued = true)
    }

    private suspend fun publish(assets: List<PhotoAsset>, resetQueued: Boolean = false) {
        repository.mergeCameraAssets(assets, resetQueued)
        published()
    }
}
