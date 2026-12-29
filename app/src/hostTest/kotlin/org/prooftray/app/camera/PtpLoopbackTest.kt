package org.prooftray.app.camera

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.camera.nikon.GET_LSS_IMAGE
import org.prooftray.app.camera.nikon.nikon
import org.prooftray.app.camera.nikon.nikonPtpLink
import org.prooftray.app.camera.sony.SONY_CHUNK
import org.prooftray.app.camera.sony.SONY_CONTROL_RESULT
import org.prooftray.app.camera.sony.SONY_PROPERTIES_CHANGED
import org.prooftray.app.camera.sony.SONY_RESOURCE_STATUS
import org.prooftray.app.camera.sony.SONY_SELECT_EVENT
import org.prooftray.app.camera.sony.SONY_SELECT_STATUS
import org.prooftray.app.camera.sony.SONY_SLOT_ONE
import org.prooftray.app.camera.sony.SonyDescription
import org.prooftray.app.camera.sony.SonySelectionState
import org.prooftray.app.camera.sony.sony
import org.prooftray.app.camera.sony.sonyPtpLink

/** Opt-in desktop test: both sockets and PTP commands use the same transport and JNI codec as the app. */
class PtpLoopbackTest {
    private fun link(peer: Camera, make: CameraMake) = when (make) {
        CameraMake.SONY -> sonyPtpLink(null, "127.0.0.1", peer.port, CameraMode.STA, info = SonyDescription(4.0, "Enable"))
        CameraMake.NIKON -> nikonPtpLink(null, "127.0.0.1", peer.port, CameraMode.STA)
        CameraMake.OTHER -> error("Expected a test camera")
    }

    @Test(timeout = 20_000) fun sonyAcknowledgesOnlyD30fByEventAndReleasesOnceAfterMultipleChunks() = runBlocking {
        Camera(sony = true).use { peer ->
            link(peer, CameraMake.SONY).use { session ->
                session.connect(UUID.randomUUID())
                val selection = session.sony.selectionSession()
                val signal = selection.current
                assertTrue(selection.enable(signal))
                val selected = selection.begin(signal).single().file
                val browse = CameraBrowseSession(session, "body", "Synthetic", 1)
                val photo = checkNotNull(cameraPhoto(selected.info(), selected.ref.id, browse) { null }).copy(selectionStamp = selected.modifiedUtc)
                val verified = session.confirmDownload(photo, photo, browse, false)
                val image = ByteArrayOutputStream()
                var offset = 0L
                while (offset < selected.size) {
                    val count = minOf(session.chunkSize.toLong(), selected.size - offset).toInt()
                    offset += session.partial(verified.handle, offset, count, image, offset == 0L)
                }
                assertArrayEquals(peer.image, image.toByteArray())
                assertEquals(listOf(0, SONY_CHUNK), peer.offsets.toList())
                assertEquals(1, peer.finished.get())
                selection.disable()
                assertEquals(listOf(0xd30f to 2, 0xd310 to 2, 0xd310 to 1, 0xd30f to 1), peer.buttons.toList())
                assertEquals(2, peer.commands.count { it == 0x1001 })
                session.finishImportSession()
            }
            peer.checkServer()
        }
    }

    @Test(timeout = 20_000) fun nikonReplacesOnlyFailedEventSocketAndAcceptsNewObjects() = runBlocking {
        Camera(sony = false).use { peer ->
            link(peer, CameraMake.NIKON).use { session ->
                session.captureObjectEvents = true
                session.connect(UUID.randomUUID())
                assertArrayEquals(longArrayOf(1), session.storageIds())
                peer.loseEvents()
                withTimeout(3000) { while (!session.protocol.catalogDegraded) delay(10) }
                assertTrue(session.connected)
                assertArrayEquals(longArrayOf(1), session.storageIds())
                assertTrue(session.protocol.restoreEvents { true })
                assertFalse(session.protocol.catalogDegraded)
                val sequence = session.catalogSequence
                peer.event(0x4002, 88)
                withTimeout(3000) { session.awaitCatalogChange(sequence, null) }
                assertEquals(setOf(88L), session.catalogInbox.drain().added)
                peer.loseEvents()
                withTimeout(3000) { while (!session.protocol.catalogDegraded) delay(10) }
                assertFalse(session.protocol.restoreEvents { false })
                assertTrue(session.protocol.restoreEvents { true })
                assertEquals(1, peer.commands.count { it == 0x1002 })
                assertEquals(3, peer.eventConnections.get())
                session.finishImportSession()
            }
            peer.checkServer()
        }
    }

    @Test(timeout = 20_000) fun nikonWmuReleasesListOnBusyAndSendsOnlyFhdRequestsForTheCopy() = runBlocking {
        Camera(sony = false, wmu = true).use { peer ->
            nikonPtpLink(null, "127.0.0.1", peer.port, CameraMode.AP).use { session ->
                session.connect(UUID.randomUUID())
                assertTrue(session.nikon.wmu)
                val busy = assertThrows(PtpResponseException::class.java) { session.nikon.markedHandles() }
                assertEquals(0x2019, busy.response)
                assertEquals(listOf(3, 0), peer.locks.toList())
                assertArrayEquals(longArrayOf(93), session.nikon.markedHandles())
                assertEquals(listOf(3, 0, 3, 0), peer.locks.toList())
                val bytes = session.portableImage(93, null, false) {}
                assertArrayEquals(byteArrayOf(1, 2, 3), bytes)
                assertEquals(listOf(3, 3), peer.sizes.toList())
                assertEquals(1, peer.commands.count { it == 0x1001 })
                session.finishImportSession()
            }
            peer.checkServer()
        }
    }

    @Test(timeout = 20_000) fun sonyResourceTimeoutReleasesTheButtonAndAcceptsTheNextNotification() = runBlocking {
        Camera(sony = true, dropFirstEnableResult = true).use { peer ->
            link(peer, CameraMake.SONY).use { session ->
                session.connect(UUID.randomUUID())
                val selection = session.sony.selectionSession()
                try {
                    selection.enable(selection.current)
                    error("Missing result must not be accepted")
                } catch (_: IOException) {
                    selection.disable()
                }
                assertEquals(listOf(0xd30f to 2, 0xd30f to 1), peer.buttons.toList())
                peer.event(SONY_SELECT_EVENT, 1)
                withTimeout(3000) { while (selection.current.state != SonySelectionState.START) delay(10) }
                val next = selection.current
                assertTrue(selection.enable(next))
                assertEquals(1, selection.begin(next).size)
                selection.disable()
                session.finishImportSession()
            }
            peer.checkServer()
        }
    }

    private class Camera(
        private val sony: Boolean, private val wmu: Boolean = false, private var dropFirstEnableResult: Boolean = false
    ) : Closeable {
        private val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        val image = ByteArray(SONY_CHUNK + 143) { (it * 13).toByte() }
        val offsets = CopyOnWriteArrayList<Int>()
        val locks = CopyOnWriteArrayList<Int>()
        val sizes = CopyOnWriteArrayList<Int>()
        val commands = CopyOnWriteArrayList<Int>()
        val buttons = CopyOnWriteArrayList<Pair<Int, Int>>()
        val finished = AtomicInteger()
        val eventConnections = AtomicInteger()
        private val failure = AtomicReference<Throwable?>()
        @Volatile private var eventSocket: Socket? = null
        @Volatile private var command: Socket? = null
        private var acquired = false

        init {
            thread(isDaemon = true, name = "Simulated-PTP") {
                try {
                    val data = server.accept().also { command = it; it.tcpNoDelay = true }
                    check(data.receive().first == 1)
                    data.send(2, buffer(24).putInt(7).array())
                    thread(isDaemon = true, name = "Simulated-events") { eventServer() }
                    process(data)
                } catch (error: Throwable) { fail(error) }
            }
        }

        private fun eventServer() {
            try {
                while (!server.isClosed) {
                    server.accept().use { socket ->
                        socket.tcpNoDelay = true
                        val (type, request) = socket.receive()
                        check(type == 3 && request.int == 7)
                        eventSocket = socket
                        eventConnections.incrementAndGet()
                        socket.send(4)
                        try {
                            while (!socket.isClosed) if (socket.receive().first == 13) socket.send(14)
                        } catch (_: IOException) { /* Simulated event-channel loss or end of session. */ }
                    }
                }
            } catch (error: Throwable) { fail(error) }
        }

        fun loseEvents() = checkNotNull(eventSocket).close()
        fun event(code: Int, vararg params: Int) {
            val bytes = buffer(6 + 4 * params.size).putShort(code.toShort()).putInt(0)
            params.forEach { bytes.putInt(it) }
            checkNotNull(eventSocket).send(8, bytes.array())
        }

        private fun fail(error: Throwable) {
            if (!server.isClosed) failure.compareAndSet(null, error)
            close()
        }
        fun checkServer() { failure.get()?.let { throw AssertionError(it) } }
        override fun close() { server.close(); command?.close(); eventSocket?.close() }

        private fun process(socket: Socket) {
            while (!server.isClosed) {
                val (type, message) = socket.receive()
                check(type == 6)
                val phase = message.int
                val op = message.short.toInt() and 0xffff
                val id = message.int
                val params = IntArray(message.remaining() / 4) { message.int }
                commands.add(op)
                if (phase == 2) {
                    check(socket.receive().first == 9)
                    val (end, bytes) = socket.receive()
                    check(end == 12 && bytes.int == id && op == 0x9207)
                    val button = params.first()
                    val value = bytes.short.toInt()
                    buttons += button to value
                    if (button == 0xd30f && value == 2) {
                        if (dropFirstEnableResult) dropFirstEnableResult = false
                        else {
                            acquired = true
                            event(SONY_CONTROL_RESULT, 0x92070000.toInt() or button, 1)
                            event(SONY_PROPERTIES_CHANGED)
                        }
                    }
                }
                if (op == GET_LSS_IMAGE) sizes.add(params[1])
                if ((op == 0x9408 || op == GET_LSS_IMAGE) && commands.count { it == op } == 1) {
                    socket.send(7, buffer(6).putShort(0x2019).putInt(id).array())
                    continue
                }
                val response: ByteArray? = when (op) {
                    0x9407 -> { locks.add(params.single()); null }
                    0x9408 -> buffer(8).putInt(1).putInt(93).array()
                    GET_LSS_IMAGE -> byteArrayOf(1, 2, 3)
                    0x1001 -> device()
                    0x1004 -> buffer(8).putInt(1).putInt(1).array()
                    0x1002, 0x1003, 0x9201, 0x9207, 0x9210 -> null
                    0x9202 -> buffer(14).putShort(300).putInt(0).putInt(2).putShort(0xd30f.toShort()).putShort(0xd310.toShort()).array()
                    0x9209 -> properties()
                    0x923f -> selection()
                    0x923d -> if (params[4] == 0x80000001.toInt()) {
                        finished.incrementAndGet()
                        null
                    } else {
                        val offset = params[2]
                        offsets += offset
                        image.copyOfRange(offset, offset + params[4])
                    }
                    else -> error("Unexpected operation " + op.toString(16))
                }
                if (response != null) {
                    socket.send(9, buffer(12).putInt(id).putLong(response.size.toLong()).array())
                    var offset = 0
                    while (offset < response.size) {
                        val size = minOf(48 * 1024, response.size - offset)
                        val packet = buffer(size + 4).putInt(id).put(response, offset, size)
                        offset += size
                        socket.send(if (offset == response.size) 12 else 10, packet.array())
                    }
                }
                socket.send(7, buffer(6).putShort(0x2001).putInt(id).array())
                if (op == 0x1003) return
            }
        }

        private fun device(): ByteArray {
            val out = buffer(256).putShort(100).putInt(if (sony) 17 else 10).putShort(1).put(0).putShort(0)
            val operations = when {
                sony -> listOf(0x9210, 0x9201, 0x9209, 0x923d, 0x923f)
                wmu -> listOf(0x1004, 0x1008, 0x101b, 0x9407, 0x9408, GET_LSS_IMAGE)
                else -> listOf(0x1004, 0x1008, 0x101b)
            }
            out.putInt(operations.size)
            operations.forEach { out.putShort(it.toShort()) }
            repeat(4) { out.putInt(0) }
            listOf(if (sony) "Sony" else "Nikon", "Synthetic", "2.00", "Simulated").forEach {
                out.put((it.length + 1).toByte()).put(it.toByteArray(Charsets.UTF_16LE)).putShort(0)
            }
            return out.array().copyOf(out.position())
        }
        private fun properties(): ByteArray {
            val props = listOf(SONY_SLOT_ONE to 1, SONY_SELECT_STATUS to 1, SONY_RESOURCE_STATUS to if (acquired) 2 else 1)
            val out = buffer(8 + props.size * 9).putLong(props.size.toLong())
            props.forEach { (key, value) -> out.putShort(key.toShort()).putShort(2).put(0).put(1).put(0).put(value.toByte()).put(0) }
            return out.array()
        }
        private fun selection(): ByteArray {
            val path = "A:/DCIM/one.JPG".toByteArray()
            return buffer(84 + path.size).putInt(1).putLong(1234).putInt(1)
                .putInt(1).putInt(45).putShort(3).putInt(path.size).put(path)
                .putInt(0x3801).putLong(image.size.toLong()).put(ByteArray(32)).put(0).putInt(0).put(0).putInt(0).array()
        }
        private fun Socket.receive(): Pair<Int, ByteBuffer> {
            val reader = DataInputStream(getInputStream())
            val size = Integer.reverseBytes(reader.readInt())
            val type = Integer.reverseBytes(reader.readInt())
            check(size in 8..65536)
            return type to buffer(size - 8).apply { reader.readFully(array()) }
        }
        private fun Socket.send(type: Int, payload: ByteArray = byteArrayOf()) = synchronized(this) {
            getOutputStream().apply {
                write(buffer(8).putInt(payload.size + 8).putInt(type).array())
                write(payload)
                flush()
            }
        }
        private fun buffer(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    }
}
