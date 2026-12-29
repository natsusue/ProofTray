package org.prooftray.app.camera

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.camera.core.storage.Delivery
import org.prooftray.app.camera.core.storage.ImportCatalog
import org.prooftray.app.camera.core.storage.NewPhoto
import org.prooftray.app.camera.core.storage.OutputRow
import org.prooftray.app.camera.core.storage.PhotoFiles
import org.prooftray.app.camera.core.storage.PhotoPublication
import org.prooftray.app.camera.core.storage.PhotoWriter
import org.prooftray.app.camera.core.storage.SingleFileImport
import org.prooftray.app.camera.core.transfer.BufferedImage
import org.prooftray.app.camera.core.transfer.FileSource
import org.prooftray.app.camera.task.FileCheckpoint
import org.prooftray.app.camera.task.RestoredTransfers
import org.prooftray.app.camera.task.TransferOwner
import org.prooftray.app.camera.task.TransferPersistence
import org.prooftray.app.camera.task.TransferStore
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset

class SingleFileImportTest {
    private val source = PhotoAsset("raw", "prooftray-remote://raw", "test.NEF", MediaFormat.RAW, 16, cameraFileKey = "original")
    private val task = TransferTask("t", RemotePhoto(source, 2, 1, "body", "20261203T100000"),
        TransferOwner(CameraMake.NIKON, "body-id", "body"), DownloadChannel.BLUETOOTH, DownloadVariant.CAMERA_JPEG)

    private class Gallery(var saved: TransferTask) : PhotoFiles, ImportCatalog, TransferPersistence {
        val events = mutableListOf<String>()
        var row = OutputRow("content://media/external/images/media/1", "1/2", true, 0)
        var materialized = false
        var full = false
        var failRecording = false
        var asset: PhotoAsset? = null
        val publication = PhotoPublication(this, this) { _, _ -> false }
        val importer = SingleFileImport(this, publication)
        override fun load() = RestoredTransfers(listOf(saved))
        override fun save(tasks: List<TransferTask>) { saved = tasks.single() }

        override fun create(asset: PhotoAsset): NewPhoto {
            events += "insert"
            return NewPhoto(row)
        }
        override fun openNew(photo: NewPhoto): PhotoWriter {
            check(photo.take() == row && !materialized)
            materialized = true
            events += "open"
            return object : PhotoWriter {
                override val stream = ByteArrayOutputStream()
                override val length get() = stream.size().toLong()
                override val availableBytes = 1024L
                override fun position(offset: Long) = check(offset == 0L)
                override fun sync() {
                    check(length > 0 && saved.output.uri == row.uri)
                    events += "sync"
                    if (full) throw IOException("ENOSPC")
                }
                override fun close() {
                    row = row.copy(bytes = length)
                    events += "close"
                }
            }
        }
        override fun inspect(task: TransferTask): OutputRow {
            check(materialized) { "read before the first write" }
            events += "inspect"
            return row
        }
        override fun publish(row: OutputRow) {
            check(row.pending && saved.output.prepared == row.bytes && saved.output.prepared > 0)
            events += "publish"
            this.row = row.copy(pending = false)
        }
        override suspend fun asset(uri: String) = asset
        override suspend fun record(template: PhotoAsset, row: OutputRow) {
            check(!row.pending)
            events += "record"
            if (failRecording) throw IOException("catalog unavailable")
            asset = template.copy(uri = row.uri, sizeBytes = row.bytes, downloadState = DownloadState.DOWNLOADED)
        }
        override fun openExisting(row: OutputRow): PhotoWriter = error("unexpected write")
        override fun read(row: OutputRow, offset: Long, count: Int): ByteArray = error("unexpected read")
        override fun setOrientation(row: OutputRow, tag: Int) = error("unexpected EXIF")
        override fun removeConfirmed(row: OutputRow) = error("unexpected deletion")
    }

    @Test fun aFreshCopyIsWrittenBeforeAnyFileInspectionAndOnlyPublishedAfterClose() = runBlocking {
        val files = Gallery(task)
        val store = TransferStore(files)
        store.load()
        store.execute(store.tasks.value.single(), 1) { execution ->
            val copy = Delivery(BufferedImage(ByteArray(8)), task.variant, MediaFormat.JPEG, 1)
            files.importer.save(execution, copy)
        }
        assertEquals(listOf("insert", "open", "sync", "close", "inspect", "publish", "inspect", "record"), files.events)
        assertEquals(DownloadStatus.COMPLETED, files.saved.status)
        assertEquals(source.id, files.asset?.companionOfId)
    }

    @Test fun aPublishedFileIsOnlyRecordedEvenWhenCancellationWasInterrupted() = runBlocking {
        val files = Gallery(task)
        files.materialized = true
        files.row = files.row.copy(bytes = 8, pending = false)
        val stopped = task.copy(status = DownloadStatus.CANCELLED, cancelRequested = true,
            output = FileCheckpoint(files.row.uri, files.row.stamp, 8, 8, 8))
        val finished = files.publication.cleanupConfirmed(stopped)
        assertEquals(DownloadStatus.COMPLETED, finished.status)
        assertFalse(finished.cancelRequested)
        assertEquals(listOf("inspect", "record"), files.events)
    }

    @Test fun aChangedSourceCannotOpenAnOldCheckpointForWriting() = runBlocking {
        val files = Gallery(task)
        files.materialized = true
        files.row = files.row.copy(bytes = 8)
        files.saved = task.copy(variant = DownloadVariant.ORIGINAL, requested = DownloadVariant.ORIGINAL,
            output = FileCheckpoint(files.row.uri, files.row.stamp, synced = 8))
        val store = TransferStore(files)
        store.load()
        val changed = object : FileSource {
            override val length = 16L
            override val blockSize = 4
            override suspend fun verify(offset: Long, legacy: Boolean, local: (Long, Int) -> ByteArray) {
                throw CameraFileChanged("different camera file")
            }
            override suspend fun read(offset: Long, count: Long, first: Boolean, sink: OutputStream, progress: (Long) -> Unit): Long =
                error("unexpected transfer")
        }
        try {
            store.execute(store.tasks.value.single(), 1) { execution ->
                files.importer.save(execution, Delivery(changed, DownloadVariant.ORIGINAL, MediaFormat.RAW, 1))
            }
            error("checkpoint not verified")
        } catch (_: CameraFileChanged) {
            assertEquals(listOf("inspect"), files.events)
            assertTrue(files.row.pending)
        }
    }

    @Test fun onlyAFullySyncedOriginalCanRecoverWithoutAnotherCameraRequest() = runBlocking {
        val files = Gallery(task)
        files.materialized = true
        files.row = files.row.copy(bytes = 16)
        val checked = task.copy(status = DownloadStatus.WAITING, requested = DownloadVariant.ORIGINAL, variant = DownloadVariant.ORIGINAL,
            output = FileCheckpoint(files.row.uri, files.row.stamp, synced = 16))
        val old = checked.copy(output = checked.output.copy(synced = 0, candidate = 16))
        assertFalse(old.recoverCompletedWrite().needsPublication)
        assertFalse(checked.copy(cancelRequested = true).recoverCompletedWrite().needsPublication)
        files.saved = checked.recoverCompletedWrite()
        val result = files.publication.publishPrepared(files.saved)
        assertEquals(DownloadStatus.COMPLETED, result.status)
        assertEquals(listOf("inspect", "publish", "inspect", "record"), files.events)
    }

    @Test fun publicationFollowedByACatalogFailureOnlyRepeatsRecording() = runBlocking {
        val files = Gallery(task)
        files.failRecording = true
        val store = TransferStore(files)
        store.load()
        store.execute(store.tasks.value.single(), 1) { work ->
            files.importer.save(work, Delivery(BufferedImage(ByteArray(8)), task.variant, MediaFormat.JPEG, 1))
        }
        assertEquals(DownloadStatus.WAITING, files.saved.status)
        assertTrue(files.saved.output.review)
        assertFalse(files.saved.canTransfer)
        files.failRecording = false
        val restored = files.publication.publishPrepared(files.saved)
        assertEquals(DownloadStatus.COMPLETED, restored.status)
        assertEquals(1, files.events.count { it == "open" })
        assertEquals(1, files.events.count { it == "publish" })
        assertEquals(2, files.events.count { it == "record" })
    }

    @Test fun failedSyncCannotBecomeAResumePointOrPublishAPhoto() = runBlocking {
        val files = Gallery(task)
        files.full = true
        val store = TransferStore(files)
        store.load()
        try {
            store.execute(store.tasks.value.single(), 1) { work ->
                files.importer.save(work, Delivery(BufferedImage(ByteArray(8)), task.variant, MediaFormat.JPEG, 1))
            }
            error("failed sync accepted")
        } catch (error: CameraOutputException) {
            assertTrue(error.message.orEmpty().contains("手机空间不足"))
        }
        assertEquals(0L, files.saved.output.synced)
        assertEquals(0L, files.saved.output.prepared)
        assertEquals(listOf("insert", "open", "sync", "close"), files.events)
    }
}
