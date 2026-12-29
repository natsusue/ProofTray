package org.prooftray.app.camera

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.camera.core.storage.NewPhoto
import org.prooftray.app.camera.core.storage.OutputAction
import org.prooftray.app.camera.core.storage.OutputRow
import org.prooftray.app.camera.core.storage.cameraOutputId
import org.prooftray.app.camera.core.storage.checkSpace
import org.prooftray.app.camera.core.storage.matchesCameraOutputName
import org.prooftray.app.camera.core.storage.outputAction
import org.prooftray.app.camera.nikon.NIKON_RESERVE_BYTES
import org.prooftray.app.camera.nikon.NikonImageBudget
import org.prooftray.app.camera.nikon.nikonBatchEntries
import org.prooftray.app.camera.nikon.nikonImageFallback
import org.prooftray.app.camera.nikon.nikonImageWhenReady
import org.prooftray.app.camera.sony.SONY_SELECT_EVENT
import org.prooftray.app.camera.sony.SonySelectionSession
import org.prooftray.app.camera.sony.SonySelectionState
import org.prooftray.app.camera.sony.SonyTransferGate
import org.prooftray.app.camera.sony.sonyMaterialId
import org.prooftray.app.camera.sony.sonyObjectProperties
import org.prooftray.app.camera.task.FileCheckpoint
import org.prooftray.app.camera.task.ResumeAction
import org.prooftray.app.camera.task.TransferOwner
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.NewObjectTracker
import org.prooftray.app.domain.PhotoAsset

class CameraRecoveryTest {
    private val asset = PhotoAsset("p", "prooftray-remote://p", "one.NEF", MediaFormat.RAW, 100, cameraFileKey = "file")
    private val photo = RemotePhoto(asset, 51, 1, "camera", "20260314T090000", volume = "first")

    private val owner = TransferOwner(CameraMake.SONY, null, photo.cameraIdentity)

    @Test fun onlyAnEmptyPendingInsertCanBeConsumedOnce() {
        val row = OutputRow("content://media/1", "123/6", true, 0)
        val ticket = NewPhoto(row)
        assertEquals(row, ticket.take())
        assertThrows(IllegalStateException::class.java) { ticket.take() }
        assertThrows(IllegalStateException::class.java) { NewPhoto(row.copy(pending = false)).take() }
        assertThrows(IllegalStateException::class.java) { NewPhoto(row.copy(bytes = 8)).take() }
    }

    @Test fun freeSpaceIsCheckedAgainstRemainingBytesOnTheDestinationVolume() {
        val margin = 100L * 1024 * 1024
        assertEquals(margin, NIKON_RESERVE_BYTES)
        checkSpace(margin + 8, 16, 8, margin)
        assertThrows(CameraOutputException::class.java) { checkSpace(margin + 7, 16, 8, margin) }
        checkSpace(9, 16, 8, 1)
        assertThrows(CameraOutputException::class.java) { checkSpace(8, 16, 8, 1) }
        checkSpace(0, 16, 16, margin)
    }

    @Test fun aLocalWriteFailureOrCancellationLeavesTheNextPtpReplyReadable() {
        fun word(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
        fun ok(id: Int) = ptpPacket(7, byteArrayOf(1, 32) + word(id))
        val frames = ptpPacket(9, word(1) + word(4)) + ptpPacket(10, word(1) + byteArrayOf(1, 2)) +
            ptpPacket(12, word(1) + byteArrayOf(3, 4)) + ok(1) + ok(2)
        for (cancel in listOf(false, true)) {
            PtpPipe(frames.inputStream(), ByteArrayOutputStream()) {}.use { pipe ->
                var written = 0
                val sink = object : OutputStream() {
                    override fun write(value: Int) { if (!cancel) throw IOException("ENOSPC") else written++ }
                }
                val first = PtpExchange(pipe, 1, ByteArray(2))
                first.read(sink, 4, { throw CancellationException("cancelled photo") }, {})
                first.requireComplete(true)
                assertEquals(if (cancel) 2 else 0, written)
                if (cancel) assertTrue(first.deliveryFailure is CancellationException)
                else assertTrue(first.deliveryFailure is CameraOutputException)
                assertEquals(0x2001, PtpExchange(pipe, 2, ByteArray(2)).read(null, 0, {}, {}).code)
            }
        }
    }

    @Test fun aCrashAfterPublicationOnlyRepairsTheLedger() {
        val task = TransferTask("job", photo, owner, status = DownloadStatus.WAITING, output = FileCheckpoint(synced = 100, prepared = 100))
        val row = OutputRow("content://media/1", "123/6", false, 100)
        assertEquals(OutputAction.REPAIR_IMPORT, outputAction(task.copy(cancelRequested = true), row))
        assertEquals(OutputAction.PROTECT, outputAction(task, row.copy(bytes = 99)))
        val jpeg = task.copy(variant = DownloadVariant.CAMERA_JPEG, output = FileCheckpoint(payload = 14, prepared = 14, synced = 14))
        assertEquals(OutputAction.REPAIR_IMPORT, outputAction(jpeg, row.copy(bytes = 14)))
        assertEquals(OutputAction.PROTECT, outputAction(jpeg, row))
        assertEquals(OutputAction.KEEP_PENDING, outputAction(task, row.copy(pending = true)))
        assertEquals(OutputAction.PROTECT, outputAction(task, row.copy(pending = true, bytes = 50)))
        assertFalse(matchesCameraOutputName("one.NEF", "two.NEF"))
        assertEquals(cameraOutputId("content://media/external/images/media/47"),
            cameraOutputId("content://media/external_primary/images/media/47"))
    }

    @Test fun aFailedJournalCannotLeaveAnOwnerlessWriterOrAuthorizeARewrite() {
        val running = TransferTask("job", photo, owner, status = DownloadStatus.RUNNING,
            output = FileCheckpoint(uri = "content://media/1", synced = 32))
        val waiting = running.stoppedAfterJournalFailure(cancelled = false)
        assertEquals(DownloadStatus.WAITING, waiting.status)
        assertEquals(32L, waiting.snapshot().received)
        assertEquals(ResumeAction.RETRY, waiting.resume)
        assertTrue(waiting.output.review)
        assertEquals(DownloadStatus.CANCELLED, running.stoppedAfterJournalFailure(cancelled = true).status)
    }

    @Test fun aReusedHandleCannotAuthorizeAnOldCheckpoint() {
        val stopped = TransferTask("job", photo, owner, status = DownloadStatus.RUNNING, output = FileCheckpoint(synced = 32)).waitForSource()
        assertEquals(32L, stopped.snapshot().received)
        assertEquals(ResumeAction.RECONNECT, stopped.resume)
        assertFalse(stopped.canClearHistory)
        val selected = stopped.copy(photo = photo.copy(selectionStamp = 3L), onDisconnect = ResumeAction.NEW_OFFER)
        assertEquals(ResumeAction.NEW_OFFER, selected.waitForSource().resume)
        val anonymous = owner.copy(sourceId = "session:temporary")
        val changed = stopped.copy(photo = photo.copy(cameraIdentity = anonymous.sourceId), owner = anonymous)
        assertEquals(ResumeAction.RESELECT, changed.waitForSource().resume)
        validateCameraFile(photo, photo.copy(handle = 8), true)
        assertThrows(CameraFileChanged::class.java) { validateCameraFile(photo, photo.copy(volume = "other"), true) }
        assertThrows(CameraFileChanged::class.java) { validateCameraFile(photo, photo.copy(cameraIdentity = "other"), true) }
        assertThrows(CameraFileChanged::class.java) { validateCameraFile(photo, photo.copy(captured = ""), true) }
        val previous = photo.copy(asset = asset.copy(cameraContentKey = "first"))
        assertThrows(CameraFileChanged::class.java) { validateCameraFile(previous, photo.copy(asset = asset.copy(cameraContentKey = "new")), true) }
        assertEquals(null, ByteBuffer.wrap(ByteArray(32)).sonyMaterialId())
    }

    @Test fun eventDuringBaselineAndConcurrentDeletionDoNotHideNewPhotos() {
        val tracker = NewObjectTracker()
        tracker.observe(setOf(1L, 2L), "one")
        tracker.added(2, duringBaseline = true)
        assertEquals(listOf(2L), tracker.nextBatch(10))
        tracker.acknowledge(2)
        assertEquals(listOf(3L), tracker.observe(setOf(2L, 3L), "one"))
        assertTrue(tracker.observe(setOf(5L), "new-card").isEmpty())
        val events = CameraCatalogInbox()
        events.record(0x4002, 7)
        events.record(0x4002, 7)
        events.record(0x4003, 7)
        events.record(0x4002, 9)
        val delta = events.drain()
        assertEquals(setOf(9L), delta.added)
        assertEquals(setOf(7L), delta.removed)
        events.record(0x4003, 5)
        events.record(0x4002, 5)
        val reused = events.drain()
        reused.removed.forEach(tracker::removed)
        reused.added.forEach { tracker.added(it) }
        assertEquals(listOf(5L), tracker.nextBatch(1))
    }

    @Test fun busyResponsesAndScanRestartsAreBounded() {
        val window = BleScanWindow()
        repeat(5) { assertEquals(0L, window.reserve(0)) }
        assertEquals(29_000L, window.reserve(1000))
        assertEquals(0L, window.reserve(30_000))
        val retry = CatalogRetry()
        assertEquals(listOf(1000L, 3000L, 8000L, null), List(4) { retry.next() })
        var attempts = 0
        assertThrows(PtpResponseException::class.java) {
            nikonImageWhenReady<ByteArray>({ true }) { attempts++; throw PtpResponseException(0x9522, 0x2019) }
        }
        assertEquals(31, attempts)
        val large = DownloadVariant.CAMERA_JPEG_8MP
        val small = DownloadVariant.CAMERA_JPEG
        assertEquals(DownloadVariant.ORIGINAL, nikonImageFallback(large, false, PtpResponseException(0x9522, 0x2010)))
        assertEquals(small, nikonImageFallback(large, false, PtpResponseException(0x9522, 0xa20d)))
        assertEquals(DownloadVariant.ORIGINAL, nikonImageFallback(small, true, PtpResponseException(0x9522, 0xa20d)))
        assertEquals(null, nikonImageFallback(large, false, PtpResponseException(0x9522, 0x2010, 1)))
        var nanos = 0L
        val budget = NikonImageBudget { nanos }
        nanos = 179_900_000_000
        assertEquals(100L, budget.remainingMillis())
        nanos = 180_000_000_000
        assertThrows(PtpTimeout::class.java) { budget.remainingMillis() }
    }

    @Test fun bluetoothRetryCannotConsumeAnUnrelatedMarkedPhoto() {
        val camera = TransferOwner(CameraMake.NIKON, "body", photo.cameraIdentity)
        val failed = TransferTask("requested", photo, camera, DownloadChannel.BLUETOOTH, status = DownloadStatus.WAITING)
        val other = failed.copy(id = "other", photo = photo.copy(handle = 71))
        val marked = setOf(71L, 72L)
        val waiting = listOf(failed, other)
        assertEquals(listOf(51L), nikonBatchEntries(marked, waiting, setOf("requested")).map { it.handle })
        assertEquals(listOf(51L, 71L), nikonBatchEntries(marked, waiting, setOf("requested", "other")).map { it.handle })
        assertEquals(listOf(71L, 72L, 51L), nikonBatchEntries(marked, waiting, null).map { it.handle })
    }

    @Test fun pullFinishesBeforePushAndAResourceMissOnlyChecksOnce() = runBlocking {
        val gate = SonyTransferGate()
        assertTrue(gate.tryPull("one"))
        assertTrue(gate.accepts(TransferTask("second", photo, owner, batchId = "one")))
        assertFalse(gate.accepts(TransferTask("third", photo, owner, batchId = "two")))
        val selected = photo.copy(selectionStamp = 3L)
        val task = TransferTask("selected", selected, owner)
        val push = async(start = CoroutineStart.UNDISPATCHED) {
            gate.push {
                assertFalse(gate.accepts(task))
                gate.offer(selected, DownloadVariant.ORIGINAL) {
                    assertTrue(gate.accepts(task))
                    assertFalse(gate.accepts(task.copy(photo = selected.copy(selectionStamp = 4L))))
                    assertFalse(gate.accepts(task.copy(photo = selected.copy(handle = 52))))
                    assertFalse(gate.accepts(task.copy(requested = DownloadVariant.CAMERA_JPEG)))
                }
                assertFalse(gate.accepts(task))
            }
        }
        assertFalse(push.isCompleted)
        gate.endPull("one")
        push.await()
        var reads = 0
        val session = SonySelectionSession(Any(), { _, _ -> error("unavailable") }, { _, _ -> byteArrayOf() },
            refresh = { reads++ }, statusTimeout = 1)
        session.notify(SonySelectionState.START)
        try {
            session.enable(session.current)
            error("Resource timeout expected")
        } catch (_: IOException) {
            assertEquals(1, reads)
        }
        session.disable()
        assertEquals(SonySelectionState.WAITING, session.current.state)
        session.event(SONY_SELECT_EVENT, 1, null)
        assertEquals(SonySelectionState.START, session.current.state)
        session.close()
    }

    @Test fun legacySonyPropertiesUseTypedHandles() {
        val name = "A.JPG\u0000".toByteArray(Charsets.UTF_16LE)
        val group = ByteBuffer.allocate(4 + 8 + 1 + name.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1).putInt(42).putShort(0xdc07.toShort()).putShort(0xffff.toShort()).put(6).put(name).array()
        assertEquals("A.JPG", sonyObjectProperties(group)[42L]?.get(0xdc07))
        assertThrows(IllegalArgumentException::class.java) { sonyObjectProperties(group.copyOf(group.size - 1)) }
    }
}
