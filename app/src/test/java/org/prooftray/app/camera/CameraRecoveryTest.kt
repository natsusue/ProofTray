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
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.NewObjectTracker
import org.prooftray.app.domain.PhotoAsset

class CameraRecoveryTest {
    private val asset = PhotoAsset("p", "prooftray-remote://p", "one.NEF", MediaFormat.RAW, 100, cameraFileKey = "file")
    private val photo = RemotePhoto(asset, 51, 1, "camera", "20260314T090000", volume = "first")

    @Test fun freshRowsOpenForWritingAndOnlyPendingCheckpointsCanResume() {
        assertEquals("w", CameraOutputAccess.CREATE.mode(pending = true))
        assertEquals("rw", CameraOutputAccess.RESUME.mode(pending = true))
        for (pending in listOf(true, false)) assertEquals("r", CameraOutputAccess.INSPECT.mode(pending))
        for (access in listOf(CameraOutputAccess.CREATE, CameraOutputAccess.RESUME)) {
            assertThrows(CameraOutputException::class.java) { access.mode(pending = false) }
        }
    }

    @Test fun freeSpaceIsCheckedAgainstRemainingBytesOnTheDestinationVolume() {
        val margin = 100L * 1024 * 1024
        checkCameraOutputSpace(CameraMake.NIKON, margin + 8, 16, 8)
        assertThrows(CameraOutputException::class.java) { checkCameraOutputSpace(CameraMake.NIKON, margin + 7, 16, 8) }
        checkCameraOutputSpace(CameraMake.SONY, 9, 16, 8)
        assertThrows(CameraOutputException::class.java) { checkCameraOutputSpace(CameraMake.SONY, 8, 16, 8) }
        checkCameraOutputSpace(CameraMake.NIKON, 0, 16, 16)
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
        val task = CameraDownload("job", photo, DownloadStatus.WAITING, received = 100, preparedBytes = 100)
        assertEquals(CameraOutputAction.REPAIR_IMPORT, cameraOutputAction(task.copy(cancelRequested = true), false, 100))
        assertEquals(CameraOutputAction.PROTECT, cameraOutputAction(task, false, 99))
        val jpeg = task.copy(variant = DownloadVariant.CAMERA_JPEG, payloadBytes = 14, preparedBytes = 14, syncedBytes = 14)
        assertEquals(CameraOutputAction.REPAIR_IMPORT, cameraOutputAction(jpeg, false, 14))
        assertEquals(CameraOutputAction.PROTECT, cameraOutputAction(jpeg, false, 100))
        assertEquals(CameraOutputAction.KEEP_PENDING, cameraOutputAction(task, true, 100))
        assertEquals(CameraOutputAction.PROTECT, cameraOutputAction(task, true, 50))
        assertFalse(matchesCameraOutputName("one.NEF", "two.NEF"))
        assertEquals(cameraOutputId("content://media/external/images/media/47"),
            cameraOutputId("content://media/external_primary/images/media/47"))
    }

    @Test fun aFailedJournalCannotLeaveAnOwnerlessWriterOrAuthorizeARewrite() {
        val running = CameraDownload("job", photo, DownloadStatus.RUNNING, received = 80, outputUri = "content://media/1", syncedBytes = 32)
        val waiting = running.afterJournalFailure(cancelled = false)
        assertEquals(DownloadStatus.WAITING, waiting.status)
        assertEquals(32L, waiting.received)
        assertFalse(waiting.resumeOnConnect)
        assertTrue(waiting.protectedOutput)
        assertEquals(DownloadStatus.CANCELLED, running.afterJournalFailure(cancelled = true).status)
    }

    @Test fun aReusedHandleCannotAuthorizeAnOldCheckpoint() {
        val stopped = CameraDownload("job", photo, DownloadStatus.RUNNING, received = 60, syncedBytes = 32).awaitSource()
        assertEquals(32L, stopped.received)
        assertTrue(stopped.resumeOnConnect)
        assertFalse(stopped.canClearHistory)
        assertFalse(stopped.copy(photo = photo.copy(selectionStamp = 3L)).awaitSource().resumeOnConnect)
        assertFalse(stopped.copy(photo = photo.copy(cameraIdentity = "session:temporary")).awaitSource().resumeOnConnect)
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

    @Test fun pullFinishesBeforePushAndAResourceMissOnlyChecksOnce() = runBlocking {
        val gate = SonyTransferGate()
        assertTrue(gate.tryPull("one"))
        assertTrue(gate.accepts(CameraDownload("second", photo, batchId = "one")))
        assertFalse(gate.accepts(CameraDownload("third", photo, batchId = "two")))
        val selected = photo.copy(selectionStamp = 3L)
        val task = CameraDownload("selected", selected)
        val push = async(start = CoroutineStart.UNDISPATCHED) {
            gate.push {
                assertFalse(gate.accepts(task))
                gate.offer(selected, DownloadVariant.ORIGINAL) {
                    assertTrue(gate.accepts(task))
                    assertFalse(gate.accepts(task.copy(photo = selected.copy(selectionStamp = 4L))))
                    assertFalse(gate.accepts(task.copy(photo = selected.copy(handle = 52))))
                    assertFalse(gate.accepts(task.copy(variant = DownloadVariant.CAMERA_JPEG)))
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
