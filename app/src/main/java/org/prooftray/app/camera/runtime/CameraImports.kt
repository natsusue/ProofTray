package org.prooftray.app.camera.runtime

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.prooftray.app.ImportFeedback
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.core.storage.LibraryImports
import org.prooftray.app.camera.core.storage.MediaStorePhotos
import org.prooftray.app.camera.core.storage.PhotoPublication
import org.prooftray.app.camera.core.storage.PortablePhotos
import org.prooftray.app.camera.core.storage.SingleFileImport
import org.prooftray.app.camera.core.storage.cameraOutputId
import org.prooftray.app.camera.migration.LegacyTransfers
import org.prooftray.app.camera.task.TransferJournal
import org.prooftray.app.camera.task.TransferStore
import org.prooftray.app.camera.task.TransferUiState
import org.prooftray.app.data.GalleryPublisher
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.SavedCamera

/** Service-owned resources. No camera or transfer scheduler is started by constructing this object. */
internal class CameraImports(
    private val context: Context, private val scope: CoroutineScope, initialPause: Boolean, cameras: List<SavedCamera>,
    display: (List<TransferUiState>) -> Unit, private val problem: (String) -> Unit,
    private val showPaused: (Boolean) -> Unit, private val changed: suspend () -> Unit
) {
    private val startup = Mutex()
    private var ready = false
    private val pause = MutableStateFlow(initialPause)
    val paused = pause.asStateFlow()
    private val gallery = GalleryPublisher(context)
    private val repository = PhotoRepository.get(context)
    private val files = MediaStorePhotos(context, gallery)
    private val journal = TransferJournal(context, LegacyTransfers(cameras)::decode)
    val store = TransferStore(journal, display, ::storageFailure)
    private val publication = PhotoPublication(files, LibraryImports(repository)) { id, uri ->
        val output = cameraOutputId(uri)
        output == null || store.tasks.value.any { it.id != id && cameraOutputId(it.output.uri) == output }
    }
    val writer = SingleFileImport(files, publication)
    val portable = PortablePhotos(repository, files)
    val catalog = ImportCatalogAccess(store, repository, changed)
    val maintenance = TaskMaintenance(store, publication, catalog, paused)
    val execution = ImportExecution(store, publication, catalog)

    fun start() {
        scope.launch {
            try { awaitReady() } catch (stop: CancellationException) { throw stop }
            catch (error: Exception) { storageFailure(error) }
        }
    }

    suspend fun awaitReady() = startup.withLock {
        if (ready) return@withLock
        val invalid = store.load()
        if (invalid > 0) problem("有 $invalid 条旧任务记录无法读取，已保留原记录")
        maintenance.restore()
        ready = true
        val originals = store.tasks.value.filter { it.status == DownloadStatus.COMPLETED && it.variant == DownloadVariant.ORIGINAL }
            .mapNotNull { it.output.uri?.let(Uri::parse) }
        scope.launch { gallery.restoreIndexOnce("camera-originals-v1", originals) }
    }

    fun setPaused(value: Boolean) {
        pause.value = value
        showPaused(value)
        if (!value) scope.launch {
            try {
                awaitReady()
                maintenance.resumePublication()
            } catch (stop: CancellationException) { throw stop }
            catch (error: Exception) { storageFailure(error) }
        }
    }

    fun storageFailure(error: Exception) {
        setPaused(true)
        problem("任务记录读写失败，导入已暂停：${error.message ?: "请检查手机存储空间"}")
    }

    fun announce(count: Int, photoId: String, automatic: Boolean) = ImportFeedback.report(context, count, photoId, automatic)
}
