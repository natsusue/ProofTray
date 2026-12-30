package org.prooftray.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.prooftray.app.data.PhotoShareCache
import org.prooftray.app.data.BatchExportManager
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.domain.ExportOptions
import org.prooftray.app.domain.ExportPreferences
import org.prooftray.app.domain.validateLogExport
import org.prooftray.app.domain.ExportStatus
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoListChange
import org.prooftray.app.domain.PickState
import org.prooftray.app.domain.SavedFilter
import org.prooftray.app.ui.LibraryUiState
import org.prooftray.app.ui.ExportDirectoryInfo
import org.prooftray.app.ui.UiNotice
import org.prooftray.app.ui.UiNoticeAction
import org.prooftray.app.ui.withLocationNotice
import org.prooftray.app.ui.withQueueConfirmation
import org.prooftray.app.ui.PhotoEditorState
import org.prooftray.app.camera.CameraClient
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.LocationSyncPhase
import org.prooftray.app.camera.LocationSyncState
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.color.LutRepository
import org.prooftray.app.domain.ColorLookSettings
import org.prooftray.app.domain.FrameTemplate
import org.prooftray.app.frame.FrameCodec
import org.prooftray.app.frame.withFrameInitialization
import org.prooftray.app.domain.LutUsage
import org.prooftray.app.domain.ColorPreset
import org.prooftray.app.domain.PhotoCollection
import org.prooftray.app.domain.LibrarySection
import org.prooftray.app.domain.collectionAssets
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.domain.PowerProfile
import org.prooftray.app.domain.BluetoothRole
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.domain.SonyImportOptions
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.selectedPhotos
import org.prooftray.app.data.MediaDeleteTarget
import org.prooftray.app.data.MediaDeletion
import org.prooftray.app.data.PhotoPreviewLoader
import org.prooftray.app.domain.ExportFormat
import org.prooftray.app.frame.FrameRepository
import org.prooftray.app.data.withGeometryFrom

internal fun shouldEmitLocationNotice(
    state: LocationSyncState, lastEventKey: Pair<Long, Long>?, observeStartedAt: Long
): Boolean {
    if (state.eventSeq <= 0L || state.updatedAtMillis <= 0L) return false
    val key = state.eventSeq to state.updatedAtMillis
    if (key == lastEventKey) return false
    return state.updatedAtMillis >= observeStartedAt - 1000L
}

internal fun locationSyncNotice(state: LocationSyncState): Pair<String, Long>? = when (state.phase) {
    LocationSyncPhase.SYNCED -> {
        val accuracy = state.accuracyMetres?.let { " · 约 ${it.toInt()} 米" }.orEmpty()
        "位置同步成功：${state.lastRoute ?: "相机"}$accuracy" to 2000L
    }
    LocationSyncPhase.FAILED -> "位置同步失败：${state.lastError ?: state.message}" to 3500L
    LocationSyncPhase.PAUSED -> "机身已暂停位置同步" to 3000L
    else -> null
}

class LibraryViewModel(application: Application) : AndroidViewModel(application) {
    private data class PendingExport(val assets: List<PhotoAsset>, val options: ExportOptions)
    private data class PendingUndo(val noticeId: String, val changes: Map<String, PhotoListChange>, val total: Int = changes.size)

    private val repository = PhotoRepository.get(application)
    private val exporter = BatchExportManager(application)
    private val colors = LutRepository.get(application)
    private val preferences = AppSettingsRepository.get(application)
    private val mediaDeletion = MediaDeletion(application)
    val camera = CameraClient.get(application)
    private val mutableState = MutableStateFlow(LibraryUiState(settings = preferences.state.value))
    val state: StateFlow<LibraryUiState> = mutableState.asStateFlow()
    private val operations = Mutex()
    private val assetReloads = Mutex()
    private var operationCount = 0
    private var queryRunning = false
    private var preparedShare: File? = null
    private var shareJob: Job? = null
    private var pendingExport: PendingExport? = null
    private var autoImportNoticeId: String? = null
    private var pendingUndo: PendingUndo? = null
    internal val browser = LibraryBrowser(viewModelScope, mutableState, camera::setCatalogSort,
        onQueryRunning = { queryRunning = it; updateLoading() }, onError = { showError(it) }, onNotice = ::showNotice)

    init {
        viewModelScope.launch { exporter.tasks.collect { tasks -> mutableState.update { it.copy(tasks = tasks) } } }
        viewModelScope.launch { exporter.paused.collect { paused -> mutableState.update { it.copy(exportPaused = paused) } } }
        viewModelScope.launch { exporter.failure.collect { message -> if (message != null) showError(message) } }
        viewModelScope.launch { exporter.catalogChanged.conflate().collect { reloadAssets() } }
        viewModelScope.launch {
            camera.state.collect { value ->
                val previous = state.value.camera
                val sameSession = previous.connected == value.connected && previous.sourceId == value.sourceId &&
                    previous.generation == value.generation && previous.make == value.make && previous.activeCameraId == value.activeCameraId
                mutableState.update { it.copy(camera = value, sessionImportVariant = if (sameSession) it.sessionImportVariant else null) }
                val batchFinished = previous.readingCatalog && !value.readingCatalog &&
                    state.value.browser.collection == PhotoCollection.CAMERA_IMPORT
                if (!sameSession || previous.catalogIds != value.catalogIds || batchFinished) {
                    browser.refresh()
                }
            }
        }
        viewModelScope.launch { camera.bleState.collect { value -> mutableState.update { it.copy(ble = value) } } }
        viewModelScope.launch { camera.endpoints.collect { value -> mutableState.update { it.copy(cameraEndpoints = value) } } }
        viewModelScope.launch { preferences.state.collect { value ->
            val previous = state.value.manualImport.variant
            mutableState.update { it.copy(settings = value) }
            if (previous != state.value.manualImport.variant) browser.refresh()
        } }
        viewModelScope.launch { camera.autoState.collect { value -> mutableState.update { it.copy(automatic = value) } } }
        viewModelScope.launch {
            var lastEventKey: Pair<Long, Long>? = null
            val observeStartedAt = System.currentTimeMillis()
            camera.locationState.collect { value ->
                mutableState.update { it.copy(location = value) }
                if (shouldEmitLocationNotice(value, lastEventKey, observeStartedAt)) {
                    lastEventKey = value.eventSeq to value.updatedAtMillis
                    locationSyncNotice(value)?.let { (message, lifetimeMs) -> showLocationNotice(message, lifetimeMs) }
                } else if (value.eventSeq > 0L && value.updatedAtMillis > 0L) {
                    lastEventKey = value.eventSeq to value.updatedAtMillis
                }
            }
        }
        viewModelScope.launch { camera.failures.collect { showError(it) } }
        viewModelScope.launch { camera.catalogChanged.conflate().collect { reloadAssets(); delay(120) } }
        runOperation {
            exporter.restore()
            for ((token, targets) in mediaDeletion.completedRequests()) {
                repository.removeDeletedMedia(targets)
                mediaDeletion.finish(token)
            }
            reloadAssets()
            reloadSavedFilters()
            reloadColorLibrary()
        }
    }

    fun importPhotos(uris: List<Uri>, permissionWarnings: List<String> = emptyList(), persistPermission: Boolean = true) {
        if (uris.isEmpty()) return
        browser.setLibrarySection(LibrarySection.ORIGINALS, null)
        runOperation {
            val warnings = permissionWarnings.toMutableSet()
            val errors = mutableSetOf<String>()
            var imported = 0
            for (uriBatch in uris.distinct().chunked(20)) {
                val grantWarnings = withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    if (!persistPermission) emptyList() else uriBatch.mapNotNull { uri ->
                        try {
                            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            null
                        } catch (_: SecurityException) {
                            "部分文件提供方不支持长期授权，重启后可能需要重新选择文件"
                        }
                    }.distinct()
                }
                val report = repository.importUris(uriBatch) { batch ->
                    withContext(Dispatchers.Main.immediate) {
                        mutableState.update { current ->
                            val updated = current.assets.associateByTo(linkedMapOf()) { it.id }
                            batch.forEach { updated[it.id] = it }
                            current.copy(assets = updated.values.toList())
                        }
                        browser.refresh()
                    }
                }
                imported += report.importedCount
                warnings.addAll(grantWarnings)
                errors.addAll(report.errors)
            }
            reloadAssets()
            val feedback = buildList {
                if (imported > 0) add("已添加 $imported 张手机照片")
                addAll(warnings.take(4))
            }
            if (feedback.isNotEmpty()) showNotice(feedback.joinToString("。"))
            if (errors.isNotEmpty()) showError("未能添加以下手机照片：" + errors.take(4).joinToString("；"))
        }
    }

    fun clearImportList() = runOperation {
        camera.clearImportList()
        pendingUndo?.let { consumeNotice(it.noticeId) }
        browser.clearSelection()
        reloadAssets()
    }

    fun clearImportHistory() {
        if (state.value.clearingImportHistory) return
        mutableState.update { it.copy(clearingImportHistory = true) }
        runOperation {
            try { camera.clearImportHistory(); reloadAssets() }
            finally { mutableState.update { it.copy(clearingImportHistory = false) } }
        }
    }

    fun removeFromImport() {
        val current = state.value
        val ids = current.selectedIds
        val source = current.camera.sourceId.takeIf { current.camera.connected }
        if (current.browser.collection != PhotoCollection.CAMERA_IMPORT || ids.isEmpty()) return
        runOperation {
            offerUndo(camera.hideImportSelection(source, ids), "已移出列表")
            browser.deselect(ids)
            reloadAssets()
        }
    }

    fun validateDeletion(assets: List<PhotoAsset>): Boolean {
        val current = state.value
        val ids = assets.mapTo(hashSetOf()) { it.id }
        val uris = assets.mapTo(hashSetOf()) { it.uri }
        val exporting = current.tasks.any { it.asset.uri in uris && it.status in setOf(ExportStatus.QUEUED, ExportStatus.RUNNING) }
        val downloading = current.camera.tasks.any { it.pending && it.asset.id in ids }
        if (exporting || downloading) { showError("所选照片还有传输或导出任务，请先完成或取消任务"); return false }
        if (assets.isEmpty() || assets.any { it.downloadState != DownloadState.DOWNLOADED }) {
            showError("只能删除已经保存在手机上的文件"); return false
        }
        return true
    }

    fun completeMediaDeletion(token: String) = runOperation {
        withContext(NonCancellable) {
            // RESULT_OK from createDeleteRequest means the platform has already completed the deletion.
            forgetDeletedMedia(token, mediaDeletion.pendingTargets(token))
        }
    }

    fun deleteMediaOnAndroid10(token: String) = runOperation {
        withContext(NonCancellable) {
            val result = mediaDeletion.deleteOnAndroid10(mediaDeletion.pendingTargets(token))
            forgetDeletedMedia(token, result.deleted)
            if (result.errors.isNotEmpty()) showError("已删除 ${result.deleted.size} 项；${result.errors.take(3).joinToString("；")}")
        }
    }

    private suspend fun forgetDeletedMedia(token: String, deleted: List<MediaDeleteTarget>) {
        mediaDeletion.recordDeleted(token, deleted)
        repository.removeDeletedMedia(deleted)
        mediaDeletion.finish(token)
        PhotoPreviewLoader.clearMemoryCache()
        val ids = deleted.mapTo(hashSetOf()) { it.id }
        browser.deselect(ids)
        reloadAssets()
    }

    fun removeFromLibrary(all: Boolean) {
        val current = state.value
        if (current.browser.collection != PhotoCollection.LIBRARY) return
        val ids = collectionAssets(current.assets, current.browser, null)
            .filter { all || it.id in current.selectedIds }.mapTo(hashSetOf()) { it.id }
        runOperation {
            offerUndo(repository.setLibraryVisibility(ids, false), "已移出列表")
            browser.deselect(ids)
            reloadAssets()
        }
    }

    fun promoteExports(ids: Set<String>) {
        val current = state.value
        if (current.browser.collection != PhotoCollection.LIBRARY || current.browser.librarySection != LibrarySection.EXPORTS || ids.isEmpty()) return
        val selected = collectionAssets(current.assets, current.browser, null).mapNotNullTo(hashSetOf()) { it.id.takeIf(ids::contains) }
        if (selected.isEmpty()) return
        runOperation {
            repository.promoteExports(selected)
            browser.deselect(selected)
            reloadAssets()
        }
    }

    fun rememberSystemEdit(sourceId: String, output: Uri) = runOperation {
        repository.rememberExport(sourceId, output)
        reloadAssets()
    }

    fun groupSelection() = changeStack(true)
    fun ungroupSelection() = changeStack(false)

    private fun changeStack(group: Boolean) {
        val ids = state.value.selectedIds
        if (ids.isEmpty()) return
        runOperation {
            repository.setManualStack(ids, group)
            if (group) mutableState.update { it.copy(collapseStacks = true) }
            reloadAssets()
        }
    }

    fun setRating(rating: Int) {
        if (rating in 0..5) updateMarks(rating = rating)
    }

    fun setRating(rating: Int, ids: Set<String>, onApplied: () -> Unit) {
        if (rating !in 0..5) return
        browser.retainViewerSelection(ids)
        updateMarks(ids, rating = rating, onViewerApplied = onApplied)
    }

    fun setPickState(pickState: PickState) = updateMarks(pickState = pickState)
    fun setPickState(pickState: PickState, ids: Set<String>, onApplied: () -> Unit) {
        browser.retainViewerSelection(ids)
        updateMarks(ids, pickState = pickState, onViewerApplied = onApplied)
    }
    fun editTags(ids: Set<String>, add: Set<String>, remove: Set<String>) {
        if (ids.isEmpty()) return
        runOperation {
            offerUndo(repository.editTags(ids, add, remove), "已更新标签")
            reloadAssets()
        }
    }

    private fun updateMarks(
        ids: Set<String> = state.value.selectedIds, rating: Int? = null, pickState: PickState? = null, onViewerApplied: (() -> Unit)? = null
    ) {
        if (ids.isEmpty()) return
        runOperation {
            val message = when {
                rating == 0 -> "已清除评分"
                rating != null -> "已评为 $rating 星"
                pickState == PickState.PICKED -> "已标为入选"
                pickState == PickState.REJECTED -> "已标为排除"
                else -> "已清除标记"
            }
            val changes = repository.updateMarks(ids, rating, pickState)
            if (onViewerApplied != null) {
                protectViewerMarks(changes)
                if (changes.isNotEmpty()) onViewerApplied()
            } else offerUndo(changes, message)
            reloadAssets()
        }
    }

    fun saveFilter(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val saved = SavedFilter(UUID.randomUUID().toString(), trimmed.take(80), state.value.filter)
        runOperation {
            repository.saveFilter(saved)
            reloadSavedFilters()
        }
    }

    fun deleteSavedFilter(id: String) = runOperation {
        repository.deleteFilter(id)
        reloadSavedFilters()
    }

    suspend fun refreshExportDirectory() {
        mutableState.update { it.copy(exportDirectory = null) }
        val address = preferences.state.value.lastExportDirectory ?: return
        val name = preferences.exportDirectoryName(address)
        val saved = preferences.state.value.lastExportDirectory
        if (saved == address || (saved == null && name == null)) {
            mutableState.update { it.copy(exportDirectory = ExportDirectoryInfo(address, name)) }
        }
    }

    fun checkExportDirectory(address: String): Boolean {
        if (address != preferences.state.value.lastExportDirectory) return false
        if (preferences.hasDirectoryWritePermission(Uri.parse(address))) return true
        viewModelScope.launch(Dispatchers.IO) { preferences.forgetExportDirectory(address, onlyIfUnwritable = true) }
        mutableState.update { it.copy(exportDirectory = ExportDirectoryInfo(address, null)) }
        return false
    }

    fun prepareExport(options: ExportOptions, ids: Set<String> = state.value.selectedIds): Boolean {
        val current = state.value
        val assets = current.assets.filter { it.id in ids }
        if (assets.isEmpty()) {
            showNotice("请先选择需要导出的照片。")
            return false
        }
        if (assets.any { it.downloadState != DownloadState.DOWNLOADED }) {
            showError("请先导入所选照片的原片，再进行转换或导出；相机预览不会当作原片导出。")
            return false
        }
        try {
            options.validateLogExport(assets)
            options.look?.validateForExport(assets)
            require(options.frame == null || options.format != ExportFormat.ORIGINAL) { "原件复制不应用边框，请选择 JPEG 或 PNG" }
        } catch (error: IllegalArgumentException) {
            showError(error.message ?: "预设与所选照片不兼容")
            return false
        }
        pendingExport = PendingExport(assets, options)
        return true
    }

    fun exportTo(destination: Uri?, fromPicker: Boolean = false) {
        val request = pendingExport
        pendingExport = null
        if (destination == null || request == null) return
        runOperation {
            if (fromPicker && !withContext(Dispatchers.IO) { preferences.rememberExportDirectory(destination) }) {
                showNotice("目标文件夹无法保存长期授权，中断后重试可能需要重新选择。")
            }
            enqueueExport(request, destination.toString())
        }
    }

    fun exportForSharing() {
        val request = pendingExport ?: return
        pendingExport = null
        if (shareJob?.isActive == true || preparedShare != null) { showNotice("上一批分享仍在进行"); return }
        shareJob = viewModelScope.launch {
            val batch = PhotoShareCache.reserve(getApplication<Application>())
            var ready = false
            mutableState.update { it.copy(shareProgress = "正在准备分享") }
            try {
                val files = operations.withLock {
                    exporter.prepareShare(batch, request.assets, request.options) { message ->
                        mutableState.update { it.copy(shareProgress = message) }
                    }
                }
                preparedShare = batch
                ready = true
                mutableState.update { it.copy(shareFiles = files.map(Uri::toString)) }
            } catch (stop: CancellationException) { throw stop }
            catch (_: OutOfMemoryError) { showError("内存不足，请减小导出尺寸再分享") }
            catch (error: Exception) { showError(error.message ?: "无法生成分享副本") }
            finally {
                if (!ready) PhotoShareCache.release(getApplication<Application>(), batch, discard = true)
                mutableState.update { it.copy(shareProgress = null) }
            }
        }
    }

    fun cancelShare() { shareJob?.cancel() }
    fun finishShareHandoff(discard: Boolean = false) {
        preparedShare?.let { PhotoShareCache.release(getApplication<Application>(), it, discard) }
        preparedShare = null
    }

    suspend fun takeShareFiles(): List<String> {
        val batch = preparedShare ?: return emptyList()
        val files = state.value.shareFiles
        if (files.isEmpty()) return emptyList()
        // Renew the lease at handoff, including for process death while the chooser owns the screen.
        val available = withContext(Dispatchers.IO) {
            val present = files.all { File(batch, Uri.parse(it).lastPathSegment ?: return@all false).isFile }
            if (present) PhotoShareCache.touch(batch)
            present
        }
        mutableState.update { it.copy(shareFiles = emptyList()) }
        if (!available) {
            finishShareHandoff(discard = true)
            showError("分享缓存已不可用，请重新导出")
            return emptyList()
        }
        return files
    }

    fun exportToGallery() {
        val request = pendingExport ?: return
        pendingExport = null
        runOperation { enqueueExport(request, "") }
    }

    private suspend fun enqueueExport(request: PendingExport, destination: String) {
        val (queued, failed) = exporter.enqueue(request.assets, request.options, destination)
        val message = when {
            failed == 0 -> "已加入任务：导出 $queued 张"
            queued == 0 -> "$failed 张未能加入导出"
            else -> "已加入导出 $queued 张，$failed 张未能加入导出"
        }
        if (failed == 0) showQueueConfirmation(message, UiNoticeAction.VIEW_EXPORTS)
        else showNotice(message, "查看", UiNoticeAction.VIEW_EXPORTS)
        preferences.update { it.copy(exportPreferences = ExportPreferences.fromOptions(request.options, it.exportPreferences)) }
    }

    fun cancelTask(id: String) = exporter.cancel(id)
    fun clearExportHistory() = runOperation { exporter.clearHistory() }
    fun clearDownloadHistory() = runOperation { camera.clearDownloadHistory() }
    fun setSonyImports(id: String, value: SonyImportOptions) {
        val before = preferences.state.value
        if (!before.sonySelected || before.selectedCameraId != id) return
        preferences.update { it.updateSonyImports(id) { value } }
        if ((value.notifications && !before.sonyTransferNotifications) || (value.difference && !before.sonyDifferenceEnabled)) {
            camera.resumeAutomaticDownloads()
        }
    }

    fun setAutoDownload(value: Boolean) {
        preferences.update { it.copy(autoDownload = value) }
        if (value) camera.resumeAutomaticDownloads()
    }
    fun setAutoKind(value: AutoDownloadKind) = preferences.update { it.copy(autoKind = value) }
    fun setNikonAuto8Mp(value: Boolean) = preferences.update { it.copy(nikonAuto8Mp = value) }
    fun setKeepCameraWifi(value: Boolean) = preferences.update {
        if (it.sonySelected) it.copy(keepSonyWifi = value) else it.copy(keepNikonHotspot = value)
    }
    fun setNikonHotspotImport(value: Boolean) = preferences.update { it.copy(nikonHotspotImport = value) }
    fun setManualVariant(value: DownloadVariant) {
        val shown = state.value
        val choice = shown.manualImport
        if (choice.make == CameraMake.OTHER || (choice.make == CameraMake.SONY && value == DownloadVariant.CAMERA_JPEG_8MP)) return
        if (choice.temporary) {
            mutableState.update {
                if (it.camera.generation == shown.camera.generation && it.manualImport.temporary) it.copy(sessionImportVariant = value) else it
            }
            browser.refresh()
            return
        }
        preferences.update { options ->
            if (options.selectedCameraId != shown.settings.selectedCameraId) return@update options
            val id = options.selectedCameraId
            if (id != null && options.sonySelected) options.updateSonyImports(id) { it.copy(phoneSize = value) }
            else options.copy(manualVariant = value)
        }
    }
    fun setPowerProfile(value: PowerProfile) = preferences.update { it.copy(powerProfile = value) }
    fun setLocationSync(value: Boolean) = preferences.update { it.copy(locationSync = value) }
    fun setNikonStationLocation(value: Boolean) = preferences.update { it.copy(nikonStationLocation = value) }
    fun setPairingTimeSync(value: Boolean) = preferences.update { it.copy(pairingTimeSync = value) }
    fun setRequestedTimeSync(value: Boolean) = preferences.update { it.copy(requestedTimeSync = value) }
    fun renameCamera(id: String, alias: String) = preferences.renameCamera(id, alias)
    fun selectCamera(id: String) {
        runCatching { camera.selectCamera(id) }.onFailure { showError(it.message ?: "无法切换相机") }
    }
    fun removeCamera(id: String) {
        runCatching { camera.removeCamera(id) }.onFailure { showError(it.message ?: "无法移除相机") }
    }
    fun chooseControlDevice(address: String) = editBluetoothDevice(address, control = true)
    fun chooseTransferDevice(address: String) = editBluetoothDevice(address, control = false)

    private fun editBluetoothDevice(address: String, control: Boolean) {
        val settings = preferences.state.value
        val selected = settings.selectedCamera
        if (address.isBlank() || settings.sonySelected) return
        if (selected == null && settings.cameras.isNotEmpty()) {
            showError("请先从「我的相机」选择要设置的机身")
            return
        }
        if (address.equals(if (control) selected?.controlAddress else selected?.transferAddress, ignoreCase = true)) return
        val connection = camera.state.value
        if (connection.connected || connection.connecting || camera.bleState.value.pairingInProgress || camera.autoState.value.transferring ||
            connection.tasks.any { it.status == DownloadStatus.RUNNING }) {
            showError("请先结束当前连接或传输，再更改蓝牙设备")
            return
        }
        if (settings.cameras.any { it.id != selected?.id &&
                (address.equals(it.controlAddress, true) || address.equals(it.transferAddress, true)) }) {
            showError("这个蓝牙设备已关联其他机身，请从「我的相机」切换")
            return
        }
        val deviceName = (camera.bleState.value.cameras + state.value.pairedDevices).find { address.equals(it.address, true) }?.name.orEmpty()
        camera.assignBluetoothDevice(settings.selectedCameraId, address, deviceName, control)
    }
    fun setBluetoothRole(value: BluetoothRole) = preferences.update { it.copy(bluetoothRole = value) }
    fun refreshPairedDevices() {
        viewModelScope.launch {
            try {
                val devices = camera.pairedDevices()
                mutableState.update { it.copy(pairedDevices = devices) }
            } catch (stop: CancellationException) { throw stop }
            catch (error: Exception) { showError(error.message ?: "无法读取系统配对设备") }
        }
    }

    suspend fun resolveImportedPhoto(id: String): Boolean {
        if (state.value.assets.none { it.id == id }) {
            try { reloadAssets() }
            catch (stop: CancellationException) { throw stop }
            catch (error: Exception) {
                showError(error.message ?: "无法读取导入的照片")
                return false
            }
        }
        val available = state.value.assets.any { it.id == id && it.downloadState == DownloadState.DOWNLOADED && !it.hiddenFromLibrary }
        if (!available) showNotice("这张照片已不在图库中")
        return available
    }

    fun setViewerOrder(ids: List<String>) = mutableState.update { it.copy(viewerIds = ids) }
    fun setViewerAutoAdvance(enabled: Boolean) = preferences.update { it.copy(viewerAutoAdvance = enabled) }

    fun refreshCaptureMetadata(photo: PhotoAsset) {
        viewModelScope.launch {
            try {
                if (repository.refreshCaptureMetadata(photo)) reloadAssets()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { Log.w("ProofTray.Catalog", "Unable to refresh photo metadata", error) }
        }
    }

    fun setEditor(editor: PhotoEditorState?) = mutableState.update { it.copy(editor = editor) }
    fun setTagEditIds(ids: Set<String>?) = mutableState.update { it.copy(tagEditIds = ids?.toSet()) }
    fun setDeleteIds(ids: Set<String>?) = mutableState.update { it.copy(deleteIds = ids?.toSet()) }
    fun setExportSelection(ids: List<String>?) = mutableState.update { it.copy(exportIds = ids?.toList()) }

    fun updatePreviewGeometry(source: PhotoAsset) {
        viewModelScope.launch {
            try {
                val updated = repository.updateSourceGeometry(source) ?: return@launch
                mutableState.update { state -> state.copy(assets = state.assets.map { it.withGeometryFrom(updated) }) }
                browser.refresh()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { Log.w("ProofTray.Preview", "Unable to save refreshed photo geometry", error) }
        }
    }

    fun commitEdit(look: ColorLookSettings, frame: FrameTemplate?, ids: Set<String>) {
        try {
            look.validate()
            withFrameInitialization { frame?.let(FrameCodec::validate) }
            mutableState.update { it.withEditSession(look, frame, ids) }
        } catch (error: Exception) { showError(error.message ?: "编辑设置无效") }
    }

    /** Filenames are display names, not color-space declarations. Explicit .ptlook metadata remains authoritative. */
    fun importColor(uris: List<Uri>) {
        if (state.value.colorBusy) return
        if (uris.isEmpty()) {
            mutableState.update { it.finishColorImport(null) }
            return
        }
        mutableState.update { it.copy(colorBusy = true) }
        viewModelScope.launch {
            var firstId: String? = null
            try {
                val notices = mutableListOf<Pair<String, String>>()
                val errors = mutableListOf<Pair<String, String>>()
                for (uri in uris.distinct()) {
                    var name = uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifBlank { "LUT" }
                    try {
                        val choice = colors.describeImport(uri)
                        name = choice.name
                        val result = colors.import(choice)
                        if (firstId == null) firstId = result.selectableId
                        result.notice?.let { message ->
                            if (result.selectableId != null) notices += name to message else errors += name to message
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { errors += name to (error.message ?: "导入失败") }
                }
                reloadColorLibrary()
                fun summarize(messages: List<Pair<String, String>>): String =
                    messages.groupBy({ it.second }, { it.first }).entries.joinToString("\n") { (reason, names) ->
                        val files = if (names.size == 1) names.first() else "${names.first()} 等 ${names.size} 个文件"
                        "$files：$reason"
                    }
                if (errors.isNotEmpty()) showError(summarize(errors))
                if (notices.isNotEmpty()) showNotice(summarize(notices))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { showError(error.message ?: "无法读取预设库") }
            finally {
                mutableState.update { it.finishColorImport(firstId) }
            }
        }
    }

    fun setLutDefault(id: String, usage: LutUsage) = runOperation {
        colors.setDefault(id, usage)
        reloadColorLibrary()
    }

    fun renameLut(id: String, name: String) = runOperation {
        colors.rename(id, name)
        reloadColorLibrary()
    }

    fun deleteFrameTemplate(id: String) = runOperation {
        withContext(Dispatchers.IO) { FrameRepository(getApplication()).delete(id) }
        mutableState.update { current ->
            val next = if (current.frame?.id == id) current.withEditSession(current.look, null) else current
            next.copy(deletedFrameTemplateIds = current.deletedFrameTemplateIds + id)
        }
    }

    fun setLutRemoved(id: String, removed: Boolean) = runOperation {
        colors.setRemoved(id, removed)
        reloadColorLibrary()
    }

    fun deleteLut(id: String, confirmedPresets: Set<String>) = runOperation {
        check(!state.value.colorBusy) { "请等待 LUT 导入完成" }
        check(exporter.tasks.value.none { it.requiresLut(id) }) { "有导出任务正在使用此 LUT，请完成或取消后再删除" }
        check(pendingExport?.options?.look?.lutId != id) { "请先完成或取消当前导出操作" }
        try { colors.deleteLut(id, confirmedPresets) }
        finally {
            reloadColorLibrary()
            mutableState.update { current ->
                if (current.look.lutId == id && (current.luts + current.removedLuts).none { it.id == id }) {
                    current.withEditSession(ColorLookSettings(), current.frame)
                } else current
            }
        }
    }

    fun deleteColorPreset(id: String) = runOperation {
        colors.deletePreset(id)
        reloadColorLibrary()
    }

    fun saveColorPreset(name: String, look: ColorLookSettings) = runOperation {
        colors.savePreset(name, look)
        reloadColorLibrary()
    }

    fun exportColorPreset(preset: ColorPreset, destination: Uri) = runOperation { colors.exportPreset(preset, destination) }

    private suspend fun reloadColorLibrary() {
        val luts = colors.luts(includeRemoved = true)
        val presets = colors.presets()
        mutableState.update { it.copy(luts = luts.filterNot { lut -> lut.removed }, removedLuts = luts.filter { lut -> lut.removed },
            colorPresets = presets) }
    }
    fun downloadSelection() {
        val current = state.value
        val visible = current.catalog.selectedPhotos(current.selectedIds)
        val selected = current.camera.catalogBatchSize?.let { visible.take(it) } ?: visible
        downloadPhotos(current, selected, clearSelection = true)
    }

    fun downloadPhoto(id: String) {
        val current = state.value
        // A viewer rating can filter this photo out while it remains open; enqueue still checks the active camera's catalogue.
        val selected = current.assets.firstOrNull { it.id == id }
        browser.retainViewerSelection(setOf(id))
        downloadPhotos(current, listOfNotNull(selected), clearSelection = false)
    }

    private fun downloadPhotos(current: LibraryUiState, selected: List<PhotoAsset>, clearSelection: Boolean) {
        if (selected.isEmpty()) { showNotice("请先选择要导入的照片"); return }
        runOperation {
            val variant = current.manualImport.variant
            val portable = variant != DownloadVariant.ORIGINAL
            val local = selected.filter { !portable && it.downloadState == DownloadState.DOWNLOADED }.mapTo(hashSetOf()) { it.id }
            val remote = selected.filter { portable || it.downloadState != DownloadState.DOWNLOADED }.mapTo(linkedSetOf()) { it.id }
            if (remote.isNotEmpty()) {
                check(camera.state.value.connected) { "离线预览可以选片；导入原片需要重新连接相机" }
                val queued = camera.enqueue(current.camera, remote, variant)
                if (queued > 0) showQueueConfirmation("已加入任务：导入 $queued 张", UiNoticeAction.VIEW_IMPORTS)
            }
            repository.setLibraryVisibility(local, true)
            val submitted = local + remote
            if (clearSelection) browser.deselect(submitted)
            reloadAssets()
        }
    }
    fun disconnectCamera() {
        camera.disconnectByUser()
    }
    fun retryTask(id: String) = exporter.retry(id)
    fun pauseExports(paused: Boolean) = exporter.setPaused(paused)
    internal fun showImportCompletion(summary: ImportSummary) {
        if (!summary.automatic) {
            showNotice(summary.message, "在图库查看", UiNoticeAction.VIEW_PHOTOS, summary.photoId)
            return
        }
        val notice = UiNotice(UUID.randomUUID().toString(), summary.message, "在图库查看", UiNoticeAction.VIEW_PHOTOS, summary.photoId)
        val previous = autoImportNoticeId
        autoImportNoticeId = notice.id
        mutableState.update { it.copy(notices = it.notices.filterNot { item -> item.id == previous } + notice) }
    }

    private fun showLocationNotice(message: String, lifetimeMs: Long) {
        val notice = UiNotice(UUID.randomUUID().toString(), message, "查看", UiNoticeAction.VIEW_LOCATION,
            queueExpiresAt = SystemClock.elapsedRealtime() + lifetimeMs)
        mutableState.update { it.copy(notices = it.notices.withLocationNotice(notice)) }
    }

    private fun showQueueConfirmation(message: String, action: UiNoticeAction) {
        // The notice can move across windows or wait behind an undo action. Its lifetime starts at enqueue.
        val notice = UiNotice(UUID.randomUUID().toString(), message, "查看", action, queueExpiresAt = SystemClock.elapsedRealtime() + 1500L)
        mutableState.update { it.copy(notices = it.notices.withQueueConfirmation(notice)) }
    }

    fun showNotice(message: String, actionLabel: String? = null, action: UiNoticeAction? = null, photoId: String? = null) {
        val notice = UiNotice(UUID.randomUUID().toString(), message, actionLabel, action, photoId)
        mutableState.update { it.copy(notices = it.notices + notice) }
    }

    private fun offerUndo(changes: Map<String, PhotoListChange>, description: String) {
        if (changes.isEmpty()) return
        val notice = UiNotice(UUID.randomUUID().toString(), "${changes.size} 张照片$description", "撤销", UiNoticeAction.UNDO_EDIT)
        pendingUndo = PendingUndo(notice.id, changes)
        mutableState.update { state -> state.copy(notices = state.notices.filterNot { it.action == UiNoticeAction.UNDO_EDIT } + notice) }
    }

    private fun protectViewerMarks(changes: Map<String, PhotoListChange>) {
        val undo = pendingUndo ?: return
        val overwritten = changes.filter { (id, change) -> undo.changes[id]?.overlapsViewerMark(change) == true }.keys
        if (overwritten.isEmpty()) return
        val remaining = undo.changes - overwritten
        if (remaining.isEmpty()) consumeNotice(undo.noticeId) else pendingUndo = undo.copy(changes = remaining)
    }

    @MainThread
    fun undoPhotoEdit(id: String) {
        val undo = pendingUndo?.takeIf { it.noticeId == id } ?: return
        consumeNotice(id)
        runOperation {
            val restored = try { repository.undoPhotoChanges(undo.changes) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                offerUndo(undo.changes, "的修改未能撤销")
                throw error
            }
            val message = when (restored) {
                0 -> "照片已变更或移除，没有可撤销的项目"
                undo.total -> "已撤销 $restored 张照片的修改"
                else -> "已撤销 $restored 张照片的修改，其余照片已变更或移除"
            }
            showNotice(message)
            reloadAssets()
        }
    }

    fun consumeNotice(id: String) {
        if (pendingUndo?.noticeId == id) pendingUndo = null
        mutableState.update { state -> state.copy(notices = state.notices.filterNot { it.id == id }) }
    }

    fun showError(message: String, needsSettings: Boolean = false) = mutableState.update {
        it.copy(errorMessage = message, errorNeedsSettings = needsSettings)
    }
    fun dismissError() = mutableState.update { it.copy(errorMessage = null, errorNeedsSettings = false) }

    private suspend fun reloadAssets() = assetReloads.withLock {
        val assets = repository.loadAssets()
        val historyCount = repository.importHistoryCount()
        mutableState.update { it.copy(assets = assets, importHistoryCount = historyCount) }
        browser.refresh()
    }

    private suspend fun reloadSavedFilters() {
        val filters = repository.loadSavedFilters()
        mutableState.update { it.copy(savedFilters = filters) }
    }

    private fun updateLoading() = mutableState.update { it.copy(isLoading = operationCount > 0 || queryRunning) }

    private fun runOperation(block: suspend () -> Unit) {
        viewModelScope.launch {
            operationCount++
            updateLoading()
            try {
                operations.withLock { block() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                showError(error.message ?: "操作失败，请检查文件权限和剩余空间。", needsSettings = error is SecurityException)
            } finally {
                operationCount--
                updateLoading()
            }
        }
    }

    override fun onCleared() {
        finishShareHandoff(discard = state.value.shareFiles.isNotEmpty())
        exporter.close()
        super.onCleared()
    }
}
