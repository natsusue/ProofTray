package org.prooftray.app.camera

import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.prooftray.app.camera.sony.SonyDescription
import org.prooftray.app.camera.sony.SonyDescriptionFile
import org.prooftray.app.camera.sony.SonyEntry
import org.prooftray.app.camera.sony.SonyFunction
import org.prooftray.app.camera.sony.SonySocketLoop
import org.prooftray.app.camera.sony.SonyWifiPairing
import org.prooftray.app.camera.sony.SonyWifiRecovery
import org.prooftray.app.camera.sony.SonyWifiRegistration
import org.prooftray.app.camera.sony.selectSonyWifi
import org.prooftray.app.camera.sony.sonyClientGuid
import org.prooftray.app.camera.sony.sonyResponderId
import org.prooftray.app.camera.sony.sonyWifiKey

class SonyConnectionTest {
    private val id = UUID.fromString("00000000-0000-0000-0000-000000000123")

    @Test fun partialDiscoveryFetchesOnlyTheMissingDescriptionAndChecksCapabilities() {
        val device = SonyDescription(deviceId = id, hasDevice = true)
        val reads = mutableListOf<SonyDescriptionFile>()
        val imaging = device.complete { file ->
            reads += file
            ("<X_DigitalImagingDeviceInfo><X_ServerVersion>4.0</X_ServerVersion><X_PTP_Versions>1</X_PTP_Versions>" +
                "<X_PTP_ContentsTransferSupport>Enable</X_PTP_ContentsTransferSupport>" +
                "<X_PTP_PairingNecessity>Necessary</X_PTP_PairingNecessity></X_DigitalImagingDeviceInfo>").toByteArray()
        }
        assertEquals(listOf(SonyDescriptionFile.IMAGING), reads)
        assertTrue(imaging.pairingRequired == true)
        imaging.checkImport(null, SonyEntry.PAIRED)
        assertEquals(imaging, imaging.complete { error("The description is already complete") })
        assertTrue(imaging.function(SonyFunction.TRANSFER).supports(SonyFunction.REMOTE))
        assertFalse(SonyFunction.TRANSFER.supports(SonyFunction.REMOTE))
        val old = imaging.copy(server = 3.0, mediaServer = "Enable")
        assertThrows(IllegalStateException::class.java) { old.checkImport(null, SonyEntry.PAIRED) }
        old.checkImport(null)
        val other = imaging.copy(hasDevice = false, deviceId = null).complete { file ->
            assertEquals(SonyDescriptionFile.DEVICE, file)
            "<root><device><UDN>uuid:$id</UDN></device></root>".toByteArray()
        }
        assertEquals(id, other.deviceId)
    }

    @Test fun importChecksWaitForMissingFieldsAndSeparatePairedOneTimeAndManualEntries() {
        val absent = SonyDescription()
        absent.checkImport(null, SonyEntry.PAIRED, finalCheck = false)
        assertThrows(IllegalStateException::class.java) { absent.checkImport(null, SonyEntry.PAIRED) }
        absent.checkImport(null, SonyEntry.MANUAL)
        val partial = SonyDescription(server = 3.0, mediaServer = "Enable")
        assertNull(partial.supportsControl)
        assertEquals(false, partial.copy(server = 2.99).supportsControl)
        partial.checkImport(null, SonyEntry.ONE_TIME, finalCheck = false)
        assertThrows(IllegalStateException::class.java) { partial.checkImport(null, SonyEntry.ONE_TIME) }
        val complete = partial.complete { file ->
            assertEquals(SonyDescriptionFile.IMAGING, file)
            "<root><X_PTP_Versions>1</X_PTP_Versions></root>".toByteArray()
        }
        assertEquals(true, complete.supportsControl)
        complete.checkImport(null, SonyEntry.ONE_TIME)
        assertThrows(IllegalStateException::class.java) { complete.checkImport(null, SonyEntry.PAIRED) }
        complete.copy(server = 3.01).checkImport(null, SonyEntry.PAIRED)
        assertThrows(IllegalStateException::class.java) { complete.copy(server = 4.0).checkImport(null, SonyEntry.PAIRED) }
        complete.copy(server = 4.0, transfer = "Enable").checkImport(null, SonyEntry.PAIRED)
    }

    @Test fun wifiRegistrationOnlyCommitsAfterSuccessAndCannotPromptDuringRecovery() = runBlocking {
        val registered = mutableSetOf<String>()
        fun attempt(restoring: Boolean = false) = SonyWifiPairing(id, restoring, {
            if (sonyWifiKey(it) in registered) SonyWifiRegistration.REGISTERED else SonyWifiRegistration.UNKNOWN
        }) { device, accepted ->
            if (accepted) registered.add(sonyWifiKey(device)) else registered.remove(sonyWifiKey(device))
        }
        val info = SonyDescription(deviceId = id, pairingRequired = true)
        val first = attempt()
        var prompts = 0
        repeat(2) { first.authorize(info) { prompts++ } }
        assertEquals(1, prompts)
        assertTrue(registered.isEmpty())
        first.accepted()
        val retry = attempt(restoring = true)
        retry.authorize(info) { error("Registration should have been reused") }
        retry.rejected()
        assertTrue(registered.isEmpty())
        assertThrows(IllegalStateException::class.java) {
            runBlocking { attempt(restoring = true).authorize(info) { prompts++ } }
        }
        assertEquals(1, prompts)
        assertEquals(sonyWifiKey(id), sonyWifiKey(UUID.fromString("12345678-0000-0000-0000-000000000123")))
        assertEquals(id, sonyResponderId(ByteArray(4) + sonyClientGuid(id), UUID(1, 1)))
    }

    @Test fun rejectedRegistrationRequiresOneExplicitRenewalAndNeverUsesAnIpAsAnIdentity() = runBlocking {
        val known = mutableMapOf(id to SonyWifiRegistration.REGISTERED)
        fun attempt(target: UUID?, restoring: Boolean = false) = SonyWifiPairing(target, restoring, {
            known[it] ?: SonyWifiRegistration.UNKNOWN
        }) { device, accepted -> known[device] = if (accepted) SonyWifiRegistration.REGISTERED else SonyWifiRegistration.REJECTED }
        assertEquals(SonyWifiRecovery.REDISCOVER, attempt(null).rejected())
        assertEquals(SonyWifiRegistration.REGISTERED, known[id])
        val info = SonyDescription(deviceId = id, pairingRequired = true)
        val unrelated = attempt(id)
        unrelated.authorize(info.copy(pairingRequired = false)) { fail("no registration required") }
        assertEquals(SonyWifiRecovery.STOP, unrelated.rejected())
        assertEquals(SonyWifiRegistration.REGISTERED, known[id])
        val active = attempt(id)
        active.authorize(info) { fail("already registered") }
        assertEquals(SonyWifiRecovery.RENEW, active.rejected())
        assertEquals(SonyWifiRegistration.REJECTED, known[id])
        assertThrows(IllegalStateException::class.java) {
            runBlocking { attempt(id, restoring = true).authorize(info) { fail("unexpected prompt") } }
        }
        active.authorize(info, repair = true) { assertTrue(it) }
        active.authorize(info) { fail("duplicate prompt") }
        assertEquals(SonyWifiRecovery.STOP, active.rejected())
        val next = attempt(null)
        next.authorize(info) { assertTrue(it) }
        assertEquals(SonyWifiRegistration.REJECTED, known[id])
        next.accepted()
        assertEquals(SonyWifiRegistration.REGISTERED, known[id])
    }

    @Test fun reuseDoesNotConfuseAnAmbiguousSsidOrDifferentNetworkAndBody() {
        val target = WifiRouteId("Camera", "12:34:56:78:9a:bc")
        val other = WifiRouteId("Camera", "12:34:56:78:9a:bd")
        val hidden = WifiRouteId("Camera", null)
        assertEquals("a", selectSonyWifi(target, listOf("a" to target, "b" to hidden), null))
        assertEquals("a", selectSonyWifi(target, listOf("a" to hidden), null))
        assertNull(selectSonyWifi(target, listOf("a" to hidden, "b" to hidden), null))
        assertNull(selectSonyWifi(target, listOf("a" to hidden, "b" to other), null))
        assertNull(selectSonyWifi(target, listOf("a" to other), null))
        val request = CameraConnection(ssid = "Camera", make = CameraMake.SONY, bssid = "12:34:56:78:9a:bc")
        assertTrue(request.matchesLiveRoute(request, "192.0.2.1", target))
        assertFalse(request.matchesLiveRoute(request, "192.0.2.1", other))
        assertFalse(request.copy(make = CameraMake.NIKON).matchesLiveRoute(request, "192.0.2.1", target))
        val station = CameraEndpoint("Camera", "192.0.2.1", make = CameraMake.SONY, sonyWifiPairing = true)
        val manual = CameraConnection(mode = CameraMode.STA, host = station.host, make = CameraMake.SONY)
        assertFalse(manual.needsSonyControl(true, manual.station(listOf(decodeEndpoint(encodeEndpoint(station))))))
    }

    @Test(timeout = 5000) fun blockedEventsDoNotStallCommandsAndClosingReleasesTheReader() {
        val local = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        ServerSocket(0, 2, local).use { server ->
            val address = InetSocketAddress(local, server.localPort)
            SonySocketLoop().use { loop ->
                val events = loop.connect(address, 1000).pipe(1000)
                server.accept().use { eventPeer ->
                    events.setReadTimeoutMillis(0)
                    val blocked = CompletableFuture.supplyAsync {
                        try { events.input.readFully(ByteArray(8)); false }
                        catch (_: IOException) { true }
                    }
                    val command = loop.connect(address, 1000).pipe(1000)
                    server.accept().use { peer ->
                        val bytes = byteArrayOf(1, 2, 3, 4)
                        command.output.write(bytes)
                        command.output.flush()
                        val back = ByteArray(4)
                        java.io.DataInputStream(peer.getInputStream()).readFully(back)
                        assertArrayEquals(bytes, back)
                        peer.getOutputStream().write(bytes, 0, 2)
                        peer.getOutputStream().write(bytes, 2, 2)
                        command.input.readFully(back)
                        assertArrayEquals(bytes, back)
                        peer.shutdownOutput()
                        assertThrows(EOFException::class.java) { command.input.readFully(ByteArray(1)) }
                    }
                    assertTrue(eventPeer.isConnected)
                    loop.close()
                    assertTrue(blocked.get(1, TimeUnit.SECONDS))
                }
            }
        }
    }
}
