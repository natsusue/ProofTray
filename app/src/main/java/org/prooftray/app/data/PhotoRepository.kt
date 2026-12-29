package org.prooftray.app.data

import android.content.Context
import android.content.ContentUris
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoListChange
import org.prooftray.app.domain.PickState
import org.prooftray.app.domain.SavedFilter
import org.prooftray.app.domain.isMediaItemUri
import org.prooftray.app.domain.photoMediaFormat
import org.prooftray.app.domain.matchesImportCleanup
import org.prooftray.app.domain.resetImportHistory
import org.prooftray.app.domain.updatedTagRecords

data class ImportReport(val importedCount: Int, val skippedCount: Int, val errors: List<String>, val refreshedCount: Int = 0)
data class ImportListCleanup(val removedIds: Set<String>, val unusedPreviewIds: Set<String>)

class PhotoRepository private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val database = CatalogDatabase.get(appContext)
    private val previews = PhotoPreviewStore(appContext)
    private val mutex = CatalogAccess(appContext)

    /** Serialize the entire read/merge/write sequence across the UI and camera processes, including rating edits. */
    private class CatalogAccess(context: Context) {
        private val lockFile = File(context.noBackupFilesDir, "photo-catalog.lock")

        suspend fun <T> withLock(action: () -> T): T = sharedMutex.withLock {
            RandomAccessFile(lockFile, "rw").use { file -> file.channel.lock().use { action() } }
        }
    }

    suspend fun loadAssets(): List<PhotoAsset> = withContext(Dispatchers.IO) {
        mutex.withLock {
            // Resolve old cache addresses cheaply. Archiving is deferred until display, so startup doesn't copy every RAW preview.
            database.loadAssets().map(previews::attachCachedPreview)
        }
    }
    suspend fun importedKeys(): Set<String> = withContext(Dispatchers.IO) { mutex.withLock { database.importHistory().keys } }

    internal suspend fun assetForUri(uri: String): PhotoAsset? = withContext(Dispatchers.IO) {
        mutex.withLock { database.assetForUri(uri) }
    }

    suspend fun importHistoryCount(): Long = withContext(Dispatchers.IO) { mutex.withLock { database.importHistoryCount() } }

    internal suspend fun clearImportHistory(importsActive: () -> Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val assets = database.loadAssets()
            val updated = resetImportHistory(assets, importsActive())
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                database.clearImportHistory(db)
                assets.zip(updated).forEach { (previous, next) ->
                    if (next != previous) database.updateAssetPayload(next, db)
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    internal suspend fun recoverSourceOrientation(asset: PhotoAsset): PhotoAsset = withContext(Dispatchers.IO) {
        val stored = mutex.withLock { database.assetForId(asset.id) } ?: return@withContext asset
        localRawUri(appContext, stored)?.let { localRawGeometry(appContext, it) }?.let { return@withContext it.applyTo(asset) }
        val tag = stored.sourceOrientation ?: if (stored.downloadState == DownloadState.DOWNLOADED) runCatching {
            resolver.openFileDescriptor(Uri.parse(stored.uri), "r")?.use { ExifInterface(it.fileDescriptor).orientationTag() }
        }.getOrNull() else null
        if (tag == null) asset else asset.copy(sourceOrientation = tag, width = stored.width ?: asset.width, height = stored.height ?: asset.height)
    }

    internal suspend fun updateSourceGeometry(source: PhotoAsset): PhotoAsset? = withContext(Dispatchers.IO) {
        if (source.format != MediaFormat.RAW || source.downloadState != DownloadState.DOWNLOADED) return@withContext null
        mutex.withLock { database.updateSourceGeometry(source) }
    }

    internal suspend fun refreshCaptureMetadata(photo: PhotoAsset): Boolean = withContext(Dispatchers.IO) {
        val uri = Uri.parse(photo.uri)
        val cached = photo.uri == photo.previewUri && uri.scheme == "file"
        if (!cached && (photo.downloadState != DownloadState.DOWNLOADED || uri.scheme != "content")) return@withContext false
        // Older rows can have metadataComplete set even when the reader found only dimensions.
        if (photo.camera.isNotBlank() && photo.lens.isNotBlank() && photo.capturedAtMillis != null && photo.iso != null &&
            photo.aperture != null && photo.exposureSeconds != null && photo.focalLengthMm != null) return@withContext false
        val format = if (cached) photoMediaFormat(uri.lastPathSegment.orEmpty()) else photo.format
        val exif = readCaptureExif(appContext, uri, format) ?: return@withContext false
        mutex.withLock {
            val current = database.assetForId(photo.id) ?: return@withLock false
            if (current.uri != photo.uri || current.format != photo.format || current.downloadState != photo.downloadState) return@withLock false
            if (cached && (current.previewUri != photo.previewUri || current.previewRevision != photo.previewRevision)) return@withLock false
            val updated = current.withCaptureExif(exif)
            if (updated == current) return@withLock false
            database.updateAssetPayload(updated, database.writableDatabase)
            true
        }
    }

    suspend fun rememberExport(sourceId: String, uri: Uri, sourceSnapshot: PhotoAsset? = null) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (database.assetForUri(uri.toString()) != null) return@withLock
            val parent = sourceSnapshot ?: database.assetForId(sourceId)
            val asset = readAsset(uri).copy(derivedFromId = sourceId, cameraCaptureKey = parent?.cameraCaptureKey,
                rating = parent?.rating ?: 0, pickState = parent?.pickState ?: PickState.UNMARKED, tags = parent?.tags.orEmpty(),
                importedAtMillis = System.currentTimeMillis())
            database.putAsset(asset)
        }
    }

    suspend fun readCameraDownload(asset: PhotoAsset, uri: Uri): PhotoAsset = withContext(Dispatchers.IO) {
        val parsed = readAsset(uri).withMissingCaptureFrom(asset)
        previews.recover(parsed.copy(id = asset.id, sourceId = asset.sourceId, folder = asset.folder,
            capturedAtMillis = asset.capturedAtMillis ?: parsed.capturedAtMillis, downloadState = DownloadState.DOWNLOADED,
            cameraFileKey = asset.cameraFileKey, cameraContentKey = asset.cameraContentKey, inImportList = asset.inImportList,
            previewUri = asset.previewUri,
            previewRevision = asset.previewRevision,
            importedAtMillis = System.currentTimeMillis(), cameraCaptureKey = asset.cameraCaptureKey,
            derivedFromId = asset.derivedFromId, companionOfId = asset.companionOfId))
    }

    suspend fun mergeCameraAssets(
        assets: List<PhotoAsset>, resetQueued: Boolean = false, previewOnly: Boolean = false
    ): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val history = database.importHistory()
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                assets.forEach { incoming ->
                    if (!previewOnly && incoming.downloadState == DownloadState.DOWNLOADED) {
                        val indexed = database.assetForUri(incoming.uri)
                        check(indexed == null || (indexed.id == incoming.id && indexed.cameraFileKey == incoming.cameraFileKey)) {
                            "相册文件已关联其他照片，原图库记录已保留"
                        }
                    }
                    val previous = database.assetForId(incoming.id)
                    val asset = if (previewOnly) {
                        mergeCameraPreview(previous, incoming) ?: return@forEach
                    } else mergeCameraAsset(previous, incoming, resetQueued)
                    val importedAt = asset.importedAtMillis ?: asset.cameraFileKey?.let(history::get) ?: asset.cameraContentKey?.let(history::get)
                    val merged = asset.copy(importedAtMillis = importedAt)
                    // Only a newly received file records an import; browsing existing local rows must not recreate a cleared ledger.
                    if (!previewOnly && incoming.downloadState == DownloadState.DOWNLOADED) {
                        merged.cameraFileKey?.let {
                            database.rememberImport(it, importedAt ?: System.currentTimeMillis(), db, merged.cameraContentKey)
                        }
                    }
                    val key = merged.cameraFileKey
                    val content = merged.cameraContentKey
                    if (!previewOnly && key != null && content != null && key in history && content !in history) {
                        database.linkImport(key, content, db)
                    }
                    database.putAsset(merged, db)
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    internal suspend fun setLibraryVisibility(ids: Set<String>, visible: Boolean) = updateSelectedPhotos(ids) { photos ->
        val hidden = !visible
        photos.filter { it.downloadState == DownloadState.DOWNLOADED && it.hiddenFromLibrary != hidden }.map { it.copy(hiddenFromLibrary = hidden) }
    }

    internal suspend fun hideImportSelection(source: String?, ids: Set<String>) = updateSelectedPhotos(ids) { photos ->
        photos.mapNotNull { photo ->
            if (photo.inImportList && (source == null || photo.sourceId == source)) photo.copy(inImportList = false) else null
        }
    }

    suspend fun promoteExports(ids: Set<String>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                for (id in ids) {
                    val asset = database.assetForId(id) ?: continue
                    if (asset.derivedFromId != null && asset.downloadState == DownloadState.DOWNLOADED && !asset.hiddenFromLibrary) {
                        database.putAsset(asset.copy(derivedFromId = null), db)
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    suspend fun setManualStack(ids: Set<String>, group: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val assets = database.loadAssets()
            val selected = assets.filter { it.id in ids }
            if (group) require(selected.size >= 2) { "至少选择两张照片再分组" }
            val touched = selected.mapNotNull { it.stackId }.toSet()
            val stack = if (group) UUID.randomUUID().toString() else null
            val changed = assets.map { asset ->
                when {
                    group && asset.id in ids -> asset.copy(stackId = stack)
                    !group && asset.stackId != null && asset.stackId in touched -> asset.copy(stackId = null)
                    else -> asset
                }
            }
            val sizes = changed.mapNotNull { it.stackId }.groupingBy { it }.eachCount()
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                changed.zip(assets).forEach { (updated, original) ->
                    val normalized = if (updated.stackId != null && sizes[updated.stackId] == 1) updated.copy(stackId = null) else updated
                    if (normalized.stackId != original.stackId) database.putAsset(normalized, db)
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    /** Removes import candidates only. The MediaStore files and independent import ledger remain intact. */
    suspend fun clearImportList(source: String?, selectedIds: Set<String>? = null): ImportListCleanup = withContext(Dispatchers.IO) {
        mutex.withLock {
            val affected = database.loadAssets().filter { it.matchesImportCleanup(source, selectedIds) }
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                affected.forEach { asset ->
                    if (asset.downloadState == DownloadState.DOWNLOADED) {
                        database.updateAssetPayload(asset.copy(inImportList = false), db)
                    } else database.deleteAsset(asset.id, db)
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            ImportListCleanup(affected.mapTo(hashSetOf()) { it.id },
                affected.filter { it.downloadState != DownloadState.DOWNLOADED }.mapTo(hashSetOf()) { it.id })
        }
    }

    suspend fun removeDeletedMedia(targets: List<MediaDeleteTarget>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val removed = mutableListOf<String>()
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                targets.forEach { target ->
                    val current = database.assetForId(target.id)
                    if (current?.uri == target.originalUri) {
                        database.deleteAsset(target.id, db)
                        removed += target.id
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            removed.forEach(previews::remove)
        }
    }

    suspend fun importUris(uris: List<Uri>, onBatch: suspend (List<PhotoAsset>) -> Unit = {}): ImportReport = withContext(Dispatchers.IO) {
        var imported = 0
        val distinctUris = uris.distinct()
        val skipped = uris.size - distinctUris.size
        var refreshed = 0
        val errors = mutableListOf<String>()
        val batch = mutableListOf<PhotoAsset>()
        for (uri in distinctUris) {
            currentCoroutineContext().ensureActive()
            try {
                val asset = readAsset(uri)
                val (stored, wasRefresh) = mutex.withLock {
                    val previous = existingImport(uri)
                    val updated = if (previous == null) asset else asset.copy(
                        id = previous.id, uri = if (previous.uri == asset.uri || canRead(previous.uri)) previous.uri else asset.uri,
                        rating = previous.rating, pickState = previous.pickState, tags = previous.tags,
                        sourceId = previous.sourceId, folder = previous.folder, cameraFileKey = previous.cameraFileKey,
                        cameraContentKey = previous.cameraContentKey,
                        inImportList = previous.inImportList, previewUri = previous.previewUri, importedAtMillis = previous.importedAtMillis,
                        jpegCopyImportedAtMillis = previous.jpegCopyImportedAtMillis, jpeg8MpImportedAtMillis = previous.jpeg8MpImportedAtMillis,
                        derivedFromId = previous.derivedFromId,
                        companionOfId = previous.companionOfId,
                        cameraCaptureKey = previous.cameraCaptureKey, stackId = previous.stackId
                    )
                    database.putAsset(updated)
                    updated to (previous != null)
                }
                imported++
                if (wasRefresh) refreshed++
                batch += stored
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                errors += "${uri.lastPathSegment ?: "文件"}：${error.message ?: "读取失败"}"
            }
            if (batch.size >= 20) {
                onBatch(batch.toList())
                batch.clear()
            }
        }
        if (batch.isNotEmpty()) onBatch(batch.toList())
        ImportReport(imported, skipped, errors, refreshed)
    }

    private fun canRead(value: String) = runCatching { resolver.openFileDescriptor(Uri.parse(value), "r")?.use { true } == true }.getOrDefault(false)

    /** The picker can return a document URI for an existing MediaStore export, or a document URI without its tree grant. */
    private fun existingImport(uri: Uri): PhotoAsset? {
        database.assetForUri(uri.toString())?.let { return it }
        val media = if (DocumentsContract.isDocumentUri(appContext, uri)) {
            val document = DocumentsContract.buildDocumentUri(uri.authority, DocumentsContract.getDocumentId(uri))
            database.assetForDocument(document)?.let { return it }
            runCatching { MediaStore.getMediaUri(appContext, uri) }.getOrNull() ?: return null
        } else uri
        if (!isMediaItemUri(media.toString())) return null
        database.assetForUri(media.toString())?.let { return it }
        val id = ContentUris.parseId(media)
        val mediaVolume = MediaStore.getVolumeName(media)
        val collections = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Downloads.EXTERNAL_CONTENT_URI)
        for (collection in collections) {
            val alias = ContentUris.withAppendedId(collection, id)
            val known = database.assetForUri(alias.toString()) ?: continue
            if (mediaVolume == MediaStore.getVolumeName(alias)) return known
            val volume = runCatching { resolver.query(alias, arrayOf(MediaStore.MediaColumns.VOLUME_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } }.getOrNull()
            if (volume == mediaVolume) return known
        }
        return null
    }

    internal suspend fun updateMarks(ids: Set<String>, rating: Int? = null, pickState: PickState? = null): Map<String, PhotoListChange> {
        require(rating == null || rating in 0..5) { "评分必须在 0 到 5 之间" }
        return updateSelectedPhotos(ids) { photos ->
            photos.mapNotNull { photo ->
                photo.copy(rating = rating ?: photo.rating, pickState = pickState ?: photo.pickState).takeIf { it != photo }
            }
        }
    }

    internal suspend fun editTags(ids: Set<String>, add: Set<String>, remove: Set<String>) =
        updateSelectedPhotos(ids) { updatedTagRecords(it, add, remove) }

    internal suspend fun undoPhotoChanges(changes: Map<String, PhotoListChange>): Int = withContext(Dispatchers.IO) {
        mutex.withLock {
            val restored = database.assetsForIds(changes.keys).mapNotNull { photo -> changes.getValue(photo.id).restore(photo) }
            writePhotoUpdates(restored)
            restored.size
        }
    }

    private suspend fun updateSelectedPhotos(
        ids: Set<String>, changes: (List<PhotoAsset>) -> List<PhotoAsset>
    ): Map<String, PhotoListChange> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val photos = database.assetsForIds(ids)
            val replacements = changes(photos)
            if (replacements.isEmpty()) return@withLock emptyMap()
            val originals = photos.associateBy { it.id }
            val undo = replacements.associate { updated -> updated.id to PhotoListChange(originals.getValue(updated.id), updated) }
            writePhotoUpdates(replacements)
            undo
        }
    }

    private fun writePhotoUpdates(photos: List<PhotoAsset>) {
        if (photos.isEmpty()) return
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            photos.forEach { database.updateAssetPayload(it, db) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    suspend fun loadSavedFilters(): List<SavedFilter> = withContext(Dispatchers.IO) { mutex.withLock { database.loadFilters() } }

    suspend fun saveFilter(filter: SavedFilter) {
        require(filter.id.isNotBlank() && filter.name.isNotBlank()) { "筛选名称不能为空" }
        withContext(Dispatchers.IO) { mutex.withLock { database.putFilter(filter) } }
    }

    suspend fun deleteFilter(id: String) = withContext(Dispatchers.IO) { mutex.withLock { database.deleteFilter(id) } }

    private fun readAsset(uri: Uri): PhotoAsset {
        require(uri.scheme == "content") { "只支持系统文件选择器提供的文件" }
        var name = ""
        var size = 0L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameColumn >= 0 && !cursor.isNull(nameColumn)) name = cursor.getString(nameColumn)
                if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn).coerceAtLeast(0)
            }
        }
        require(name.isNotBlank()) { "文件提供方没有返回文件名" }
        val format = photoMediaFormat(name, resolver.getType(uri))
        require(format != MediaFormat.OTHER) { "尚不支持此文件格式：$name" }
        // Verify access even when the metadata decoder does not recognize this RAW format.
        resolver.openInputStream(uri)?.use { check(it.read() != -1) { "文件为空" } } ?: error("无法打开文件")
        // HEIF can store display geometry in container properties independently of the camera's Exif item.
        val exif = readImageExif(appContext, uri)
        var width = exif?.positiveInt(ExifInterface.TAG_PIXEL_X_DIMENSION) ?: exif?.positiveInt(ExifInterface.TAG_IMAGE_WIDTH)
        var height = exif?.positiveInt(ExifInterface.TAG_PIXEL_Y_DIMENSION) ?: exif?.positiveInt(ExifInterface.TAG_IMAGE_LENGTH)
        if ((width == null || height == null) && format != MediaFormat.RAW) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            width = bounds.outWidth.takeIf { it > 0 }
            height = bounds.outHeight.takeIf { it > 0 }
        }
        val orientation = exif?.orientationTag()
        if (orientation in setOf(5, 6, 7, 8)) {
            val originalWidth = width
            width = height
            height = originalWidth
        }
        if ((width == null || height == null) && format == MediaFormat.HEIF) {
            // libheif reports the display dimensions after applying the container transforms.
            val display = try { HeifBitmapDecoder.probe(appContext, uri)?.dimensions } catch (_: Exception) { null }
            if (display != null) { width = display.width; height = display.height }
        }
        val sourceId = "document:${uri.authority.orEmpty()}"
        val folder = documentFolder(uri)
        return PhotoAsset(
            id = UUID.randomUUID().toString(), uri = uri.toString(), name = name, format = format, sizeBytes = size,
            width = width, height = height, sourceOrientation = orientation, sourceId = sourceId, folder = folder
        ).withCaptureExif(readCaptureExif(appContext, uri, format) { exif })
    }

    private fun documentFolder(uri: Uri): String {
        if (!DocumentsContract.isDocumentUri(appContext, uri)) return ""
        val documentId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return ""
        // Opaque IDs such as "image:123" cannot establish a common parent directory.
        val slash = documentId.lastIndexOf('/')
        return if (slash > 0) documentId.substring(0, slash) else ""
    }

    companion object {
        private val sharedMutex = Mutex()
        @Volatile private var instance: PhotoRepository? = null
        fun get(context: Context): PhotoRepository = instance ?: synchronized(this) {
            instance ?: PhotoRepository(context.applicationContext).also { instance = it }
        }
    }
}
