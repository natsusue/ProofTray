package org.prooftray.app.camera

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.camera.nikon.GET_PARTIAL_SPECIFIC_THUMB
import org.prooftray.app.camera.nikon.NikonEvent
import org.prooftray.app.camera.nikon.NikonImagePart
import org.prooftray.app.camera.nikon.NikonInstruction
import org.prooftray.app.camera.nikon.nikonCommandSeconds
import org.prooftray.app.camera.nikon.nikonEventOperation
import org.prooftray.app.camera.nikon.nikonEventRecords
import org.prooftray.app.camera.nikon.nikonPartialImage
import org.prooftray.app.camera.nikon.nikonSppLength
import org.prooftray.app.camera.nikon.stationEndpoint
import org.prooftray.app.camera.sony.SONY_CONTENT_VERSION
import org.prooftray.app.camera.sony.SONY_CONTROL_RESULT
import org.prooftray.app.camera.sony.SONY_PROPERTIES_CHANGED
import org.prooftray.app.camera.sony.SONY_SELECT_EVENT
import org.prooftray.app.camera.sony.SONY_SLOT_ONE
import org.prooftray.app.camera.sony.SONY_SLOT_TWO
import org.prooftray.app.camera.sony.SONY_TRANSFER_ENABLED
import org.prooftray.app.camera.sony.SONY_VIRTUAL_MEDIA
import org.prooftray.app.camera.sony.SonyCatalogNotReady
import org.prooftray.app.camera.sony.SonyDescription
import org.prooftray.app.camera.sony.SonyFileRef
import org.prooftray.app.camera.sony.SonyImportSession
import org.prooftray.app.camera.sony.SonyProbeSchedule
import org.prooftray.app.camera.sony.SonyReply
import org.prooftray.app.camera.sony.SonyScalar
import org.prooftray.app.camera.sony.SonySelectionSession
import org.prooftray.app.camera.sony.SonyVirtualMedia
import org.prooftray.app.camera.sony.sonyClientGuid
import org.prooftray.app.camera.sony.sonySelectedFiles

class PtpSessionTest {
    @Test fun guidOrderIsSpecificToTheInitiatorProtocol() {
        val identity = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d0e0f")
        assertArrayEquals(ByteArray(16) { it.toByte() }, ptpClientGuid(identity))
        assertArrayEquals(byteArrayOf(7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8), sonyClientGuid(identity))
    }

    @Test fun sonyProbeOnlyRunsInsideACommandAndCannotExtendItsTimeout() {
        val schedule = SonyProbeSchedule()
        assertNull(schedule.deadline)
        schedule.start(100)
        assertEquals(1100L, schedule.deadline)
        schedule.sent(1100)
        assertEquals(11_100L, schedule.deadline)
        schedule.answered()
        assertEquals(30_100L, schedule.deadline)
        schedule.progress(12_000)
        assertEquals(13_000L, schedule.deadline)
        schedule.sent(13_000)
        schedule.progress(13_100)
        schedule.answered()
        assertEquals(14_100L, schedule.deadline)
        schedule.progress(29_800)
        assertEquals(30_100L, schedule.deadline)
        schedule.stop()
        schedule.answered()
        assertNull(schedule.deadline)
    }

    @Test fun sonyInitializationClosesAnOldSessionEvenWhenDeviceInfoFails() {
        val closed = CountDownLatch(1)
        val operations = mutableListOf<Int>()
        val session = SonyImportSession(Any(), closed, { op, _ ->
            operations += op
            throw PtpResponseException(op, 0xa101)
        }, {
            operations += 0x1001
            throw PtpResponseException(0x1001, 0x201e)
        }, {}, closed::countDown, { error("A failed CloseSession must stop the retry") })
        session.use {
            val failure = assertThrows(PtpResponseException::class.java) { it.open(null, null, null) }
            assertEquals(0x1003, failure.operation)
            assertEquals(listOf(0x1001, 0x1003), operations)
        }
    }

    @Test fun sonyContentsUsesDiscoveryAndInitializesPropertiesBeforeBrowsing() {
        val requests = mutableListOf<Pair<Int, List<Long>>>()
        val commands = Any()
        val closed = CountDownLatch(1)
        val session = SonyImportSession(commands, closed, { op, parameters ->
            requests.add(op to parameters.toList())
            when (op) {
                0x9216 -> SonyReply(byteArrayOf(), longArrayOf(310))
                0x9202 -> SonyReply(ByteArray(10), longArrayOf())
                0x9209 -> SonyReply(properties(SONY_SLOT_ONE to 1, SONY_SLOT_TWO to 0, SONY_CONTENT_VERSION to 101), longArrayOf())
                else -> SonyReply(byteArrayOf(), longArrayOf())
            }
        }, {
            requests.add(0x1001 to emptyList())
            setOf(0x923a, 0x9216, 0x9209)
        }, {}, closed::countDown, {})
        session.use {
            assertTrue(it.open(null, SonyDescription(4.0, "Enable"), null))
            assertEquals(listOf(0x1001, 0x9210, 0x9201, 0x9201, 0x9216, 0x9202, 0x9201, 0x9209, 0x1001), requests.map { call -> call.first })
            assertEquals(listOf(1L, 2L), requests[1].second)
            assertEquals(listOf(0L, 1L), requests[7].second)
            assertEquals(listOf(1), it.slots())
            assertTrue(it.reportFileSize)
        }
    }

    @Test fun sonySelectionNotificationMayArriveBeforeTheModeResponse() {
        val closed = CountDownLatch(1)
        val modes = mutableListOf<Long>()
        lateinit var session: SonyImportSession
        session = SonyImportSession(Any(), closed, { op, args ->
            val data = when (op) {
                0x9202 -> ByteArray(10)
                0x9209 -> {
                    modes += args.first()
                    properties(SONY_TRANSFER_ENABLED to args.first().toInt())
                }
                0x9212 -> {
                    session.onEvent(SONY_PROPERTIES_CHANGED, null)
                    byteArrayOf()
                }
                else -> byteArrayOf()
            }
            SonyReply(data, longArrayOf())
        }, { setOf(0x9209, 0x9212) }, {}, closed::countDown, {})
        session.use {
            assertFalse(it.open(null, SonyDescription(3.0, mediaServer = "Enable"), null))
            assertEquals(listOf(0L, 1L), modes)
        }
    }

    @Test fun legacySelectionOwnsVirtualStorageUntilClosedAndNeverUsesTheModernButtons() = runBlocking {
        val modes = mutableListOf<List<Long>>()
        val commands = Any()
        val closed = CountDownLatch(1)
        val session = SonyImportSession(commands, closed, { op, args ->
            if (op == 0x9212) modes += args.toList()
            SonyReply(if (op == 0x9209) properties(SONY_TRANSFER_ENABLED to 1) else ByteArray(10), longArrayOf())
        }, { setOf(0x1004, 0x9209, 0x9212) }, {}, closed::countDown, {})
        val selection = SonySelectionSession(commands, { _, _ -> error("Unexpected control") }, { _, _ -> error("Unexpected read") })
        val media = SonyVirtualMedia(commands, session, selection) { longArrayOf(SONY_VIRTUAL_MEDIA) }
        session.use {
            assertFalse(it.open(null, SonyDescription(3.0, mediaServer = "Enable"), null, media::detect))
            assertTrue(modes.isEmpty())
            val signal = selection.current
            assertArrayEquals(longArrayOf(73), media.begin(signal) { longArrayOf(73) })
            media.validate(73, signal.version.toLong())
            assertThrows(IllegalStateException::class.java) { media.validate(74, signal.version.toLong()) }
            assertThrows(SonyCatalogNotReady::class.java) { media.requirePhoneMode() }
            media.finish(cancelled = false)
            selection.disable()
            media.removed()
            media.requirePhoneMode()
            it.finish()
        }
        assertEquals(listOf(listOf(1L, 1L, 0L), listOf(1L, 0L, 0L), listOf(2L, 1L, 0L), listOf(2L, 0L, 0L)), modes)
    }

    private fun properties(vararg values: Pair<Int, Int>): ByteArray {
        val bytes = ByteBuffer.allocate(8 + values.size * 9).order(ByteOrder.LITTLE_ENDIAN).putLong(values.size.toLong())
        for ((code, value) in values) bytes.putShort(code.toShort()).putShort(2).put(0).put(1).put(0).put(value.toByte()).put(0)
        return bytes.array()
    }

    @Test fun selectedFilesWaitForBothPhasesAndAnAppendDoesNotInvalidateTheCurrentFile() = runBlocking {
        val path = "A:/DCIM/one.JPG".toByteArray()
        val selection = ByteBuffer.allocate(84 + path.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1).putLong(1234).putInt(1).putInt(2).putInt(45).putShort(3).putInt(path.size).put(path)
            .putInt(0x3801).putLong(42).put(ByteArray(32)).put(1).putInt(0).put(0).putInt(0).array()
        val controls = mutableListOf<Pair<Int, Boolean>>()
        lateinit var session: SonySelectionSession
        session = SonySelectionSession(Any(), { code, down ->
            controls += code to down
            if (down && code == 0xd30f) session.event(SONY_CONTROL_RESULT, 0x9207_0000L or code.toLong(), 1)
            if (code == 0xd30f && down) session.update(SonyScalar(1, 1), SonyScalar(1, 2))
        }, { op, args ->
            assertEquals(0x923f, op)
            assertTrue(args.isEmpty())
            selection
        })
        session.use {
            it.update(SonyScalar(1, 1), SonyScalar(1, 1))
            val signal = it.current
            assertTrue(it.enable(signal))
            val item = it.begin(signal).single()
            assertTrue(item.reduced)
            assertEquals(SonyFileRef(2, 45, 3), item.file.ref)
            it.event(SONY_SELECT_EVENT, 1, null)
            assertEquals(item, it.selected(item.file.ref.id, 1234))
            assertTrue(it.takeAppend(signal))
            it.event(SONY_SELECT_EVENT, 3, null)
            assertThrows(IllegalStateException::class.java) { session.selected(item.file.ref.id, 1234) }
            it.disable()
        }
        assertEquals(listOf(0xd30f to true, 0xd310 to true, 0xd310 to false, 0xd30f to false), controls)
        assertThrows(IllegalArgumentException::class.java) { sonySelectedFiles(selection.copyOf(selection.size - 1)) }
        Unit
    }

    @Test fun sppLengthIsAfterAnyWifiConfiguration() {
        assertEquals(512, nikonSppLength(byteArrayOf(2, 0, 2, 0, 0)))
        val combined = ByteBuffer.allocate(102).order(ByteOrder.LITTLE_ENDIAN).put(3).putInt(98, 4096).array()
        assertEquals(4096, nikonSppLength(combined))
        assertThrows(IllegalArgumentException::class.java) { nikonSppLength(combined.copyOf(100)) }
    }

    @Test fun nikonEventSupportIncludesTheD3300ProfileAndRequiresCompleteRecords() {
        assertNull(nikonEventOperation(emptySet()))
        assertEquals(0x90c7, nikonEventOperation(emptySet(), "NIKON D3300"))
        assertNull(nikonEventOperation(emptySet(), "D3300s"))
        assertEquals(60L, nikonCommandSeconds(0x941c))
        assertEquals(180L, nikonCommandSeconds(0x101b))
        assertEquals(0x941c, nikonEventOperation(setOf(0x90c7, 0x941c)))
        val legacy = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putShort(1).putShort(0x4002).putInt(7).array()
        assertEquals(listOf(0x4002), nikonEventRecords(0x90c7, legacy)?.map { it.code })
        val extended = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).putInt(2)
            .putShort(0x4002).putShort(2).putInt(7).putInt(8).putShort(0x400d).putShort(0).array()
        assertEquals(listOf(0x4002, 0x400d), nikonEventRecords(0x941c, extended)?.map { it.code })
        assertNull(nikonEventRecords(0x941c, extended.copyOf(19)))
        assertArrayEquals(longArrayOf(7, 8), nikonEventRecords(0x941c, extended)!!.first().parameters)
        assertEquals(NikonInstruction.END_TRANSFER, NikonEvent(0xc700, longArrayOf(1, 0x22)).instruction)
        assertNull(NikonEvent(0xc700, longArrayOf(1)).instruction)
    }

    @Test fun aDiscoveredNikonStationDoesNotRequestTheSelectedSonysAccessInfo() {
        val pairing = stationEndpoint("D3300", "192.0.2.10", 15740, "NSPP".toByteArray())
        val control = stationEndpoint("D3300", "192.0.2.10", 15740, "NSCC".toByteArray())
        assertTrue(pairing.registration)
        assertFalse(control.registration)
        assertEquals(CameraMake.NIKON, control.make)
        assertFalse(CameraConnection(mode = CameraMode.STA, make = control.make).needsSonyControl(sonySelected = true))
        assertEquals(CameraMake.OTHER, stationEndpoint("Unknown", "192.0.2.11", 15740, null).make)
    }

    @Test fun nikonPartialPreviewFollowsActualOffsetsAndRetriesOnlyTheBusyChunk() {
        val calls = mutableListOf<List<Long>>()
        val image = nikonPartialImage(42, 3, { true }) { params ->
            calls.add(params.toList())
            when (calls.size) {
                1 -> NikonImagePart(byteArrayOf(1, 2), 5)
                2 -> throw PtpResponseException(GET_PARTIAL_SPECIFIC_THUMB, 0x2019)
                else -> NikonImagePart(byteArrayOf(3, 4, 5), 5)
            }
        }
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), image)
        assertEquals(listOf(42L, 3L, 0L, 10240L), calls[0])
        assertEquals(listOf(42L, 3L, 2L, 3L), calls[1])
        assertEquals(calls[1], calls[2])
        assertThrows(IllegalStateException::class.java) {
            nikonPartialImage(1, 1, { false }) { NikonImagePart(byteArrayOf(), 12) }
        }
        assertThrows(IllegalStateException::class.java) {
            nikonPartialImage(1, 1, { false }) { args -> NikonImagePart(byteArrayOf(1), 2 + args[2]) }
        }
    }
}
