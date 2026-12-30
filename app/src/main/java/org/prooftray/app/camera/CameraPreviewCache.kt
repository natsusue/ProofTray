package org.prooftray.app.camera

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Log
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.prooftray.app.camera.runtime.WifiTransfers
import org.prooftray.app.camera.runtime.awaitPreviewTurn
import org.prooftray.app.camera.runtime.readPreview
import org.prooftray.app.data.MAX_PHOTO_SOURCE_BYTES
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.data.bestPreviewFile
import org.prooftray.app.data.orientationTag
import org.prooftray.app.data.readCaptureExif
import org.prooftray.app.data.readImageExif
import org.prooftray.app.data.sourceGeometry
import org.prooftray.app.data.withCaptureExif
import org.prooftray.app.domain.PreviewDimensions
import org.prooftray.app.domain.photoMediaFormat
import org.prooftray.app.io.writeBytesAtomically

/** Visible items own request leases. Scrolling away cancels queued work; an active PTP transaction is allowed to finish. */
internal class CameraPreviewCache(
    context: Context, private val repository: PhotoRepository, private val scope: CoroutineScope, private val operations: Mutex,
    private val session: () -> CameraBrowseSession?, private val publish: suspend (RemotePhoto) -> Unit
) {
    private class Request(val assetId: String, var observers: Int = 1, var job: Job? = null)

    private val appContext = context.applicationContext
    private val directory = File(appContext.cacheDir, "camera-previews-v2")
    private val lock = Any()
    private val requests = mutableMapOf<String, Request>()
    private val completed = linkedSetOf<String>()
    private val decoder = Semaphore(1)

    fun cachedUri(id: String): String? = cachedPreview(id)?.first?.let { Uri.fromFile(it).toString() }

    private fun cachedPreview(id: String): Pair<File, PreviewDimensions>? =
        bestPreviewFile(files(id))?.let { (file, info) -> file to info.dimensions }

    fun request(photo: RemotePhoto, detailed: Boolean): () -> Unit {
        val connection = session() ?: return {}
        if (photo.cameraIdentity != connection.sourceId) return {}
        val key = "${connection.generation}:${photo.asset.id}:$detailed"
        val request = synchronized(lock) {
            if (key in completed) return {}
            requests[key]?.takeIf { it.job?.isActive == true }?.also { it.observers++ } ?: Request(photo.asset.id).also { item ->
                requests[key] = item
                item.job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        delay(if (detailed) 0 else 120)
                        decoder.withPermit {
                            fetch(photo, detailed, connection)
                            synchronized(lock) {
                                completed += key
                                if (completed.size > 4096) completed.remove(completed.first())
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w("ProofTray.Camera", "preview unavailable; detail=$detailed", error)
                    } finally {
                        synchronized(lock) { if (requests[key] === item) requests.remove(key) }
                    }
                }
                item.job?.start()
            }
        }
        return {
            synchronized(lock) {
                request.observers--
                if (request.observers == 0) request.job?.cancel()
            }
        }
    }

    /** The UI holds this lease while inspecting one photo. Release the command lane before decoding or panning. */
    suspend fun inspect(photo: RemotePhoto, access: WifiTransfers, show: suspend (String) -> Unit) {
        val bytes = photo.asset.sizeBytes
        check(photo.selectionStamp == null && photo.cameraIdentity == access.session.sourceId) { "请从当前相机目录重新选择" }
        check(bytes in 1..MAX_PHOTO_SOURCE_BYTES) { "文件大小不适合临时预览，请导入原片后查看" }
        access.awaitPreviewTurn(photo)
        var scratch: File? = null
        try {
            val uri = decoder.withPermit {
                check(session() == access.session && access.host.foreground) { "相机已断开" }
                val cache = appContext.cacheDir
                check(cache.usableSpace >= bytes + 100L * 1024 * 1024) { "手机缓存空间不足" }
                val file = File.createTempFile("camera-detail-", ".tmp", cache)
                scratch = file
                access.readPreview(photo, file)
                Uri.fromFile(file).toString()
            }
            currentCoroutineContext().ensureActive()
            show(uri)
        } finally {
            // Only this request's private scratch file, never a library URI or a pending import.
            scratch?.delete()
        }
    }

    private suspend fun fetch(photo: RemotePhoto, detailed: Boolean, connection: CameraBrowseSession) {
        val policy = connection.link.protocol.previewPolicy
        val cached = cachedPreview(photo.asset.id)
        if (cached?.second?.sufficient(detailed) != true) {
            val caller = currentCoroutineContext()
            fun read(): CameraPreview = connection.link.preview(photo, detailed) {
                caller.ensureActive()
                check(session()?.generation == connection.generation) { "相机预览所属会话已失效" }
            }
            val preview = if (policy.interleaved) read() else connection.link.protocol.browse {
                operations.withLock { caller.ensureActive(); read() }
            }
            currentCoroutineContext().ensureActive()
            if (preview.dimensions.improves(cached?.second)) {
                directory.mkdirs()
                file(photo.asset.id, detailed, preview.extension).writeBytesAtomically(preview.bytes)
            }
        }
        currentCoroutineContext().ensureActive()
        if (session()?.generation != connection.generation) return
        val best = cachedPreview(photo.asset.id) ?: return
        val source = Uri.fromFile(best.first)
        val uri = source.toString()
        val revision = "${best.first.length()}:${best.first.lastModified()}"
        Log.i("ProofTray.Preview", "cache detail=$detailed size=${best.second.width}x${best.second.height}" +
            " sufficient=${best.second.sufficient(detailed)}")
        val exif = readImageExif(appContext, source)
        val capture = readCaptureExif(appContext, source, photoMediaFormat(best.first.name)) { exif }
        var asset = if (policy.recoverOrientation) repository.recoverSourceOrientation(photo.asset) else photo.asset
        val previewTag = exif?.orientationTag()
        if (policy.recoverOrientation && asset.sourceOrientation == null && (previewTag ?: 0) !in 2..4) {
            val header = operations.withLock {
                if (session()?.generation == connection.generation) connection.link.protocol.photoHeader(photo) else null
            }
            if (header != null) {
                val originalExif = readImageExif(header)
                asset = asset.withCaptureExif(originalExif)
                header.sourceGeometry(asset.format, originalExif)?.let { asset = it.applyTo(asset) }
            }
        }
        if (asset.sourceOrientation == null && previewTag != null && previewTag >= 5) {
            val width = asset.width
            val height = asset.height
            val pixels = best.second
            if (width != null && height != null && width != height && pixels.width != pixels.height &&
                (width > height) == (pixels.width > pixels.height)) asset = asset.copy(width = height, height = width)
        }
        currentCoroutineContext().ensureActive()
        if (session()?.generation != connection.generation) return
        val updated = asset.withCaptureExif(capture).copy(uri = uri, previewUri = uri, previewRevision = revision)
        if (photo.asset != updated) publish(photo.copy(asset = updated))
    }

    fun stop() { synchronized(lock) { requests.values.forEach { it.job?.cancel() } } }

    suspend fun stopAndJoin() {
        val jobs = synchronized(lock) { requests.values.mapNotNull { it.job }.also { requests.clear(); completed.clear() } }
        jobs.forEach { it.cancelAndJoin() }
    }

    suspend fun clear(ids: Set<String>) {
        stopAndJoin(ids)
        val cacheId = Regex("[a-fA-F0-9-]{1,128}")
        for (id in ids) {
            if (cacheId.matches(id)) files(id).forEach { AtomicFile(it).delete() }
        }
    }

    suspend fun stopAndJoin(ids: Set<String>) {
        val jobs = synchronized(lock) {
            val matches = requests.filterValues { it.assetId in ids }
            matches.keys.forEach { requests.remove(it) }
            completed.removeAll { it.substringAfter(':').substringBefore(':') in ids }
            matches.values.mapNotNull { it.job }
        }
        jobs.forEach { it.cancelAndJoin() }
    }

    private fun files(id: String) = listOf("jpg", "heic").flatMap { listOf(file(id, true, it), file(id, false, it)) }
    private fun file(id: String, detailed: Boolean, extension: String) = File(directory, "$id-${if (detailed) "detail" else "grid"}.$extension")
}
