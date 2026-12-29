package org.prooftray.app.camera

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.prooftray.app.camera.nikon.BleTransportException
import org.prooftray.app.camera.nikon.NikonWifiHandoff
import org.prooftray.app.camera.nikon.NikonWifiTransport
import org.prooftray.app.camera.nikon.prepareNikonWifi
import org.prooftray.app.camera.nikon.retryableBleFailure
import org.prooftray.app.camera.nikon.subscribeNikonProfile

class NikonGattProfileTest {
    @Test fun fullProfileEnablesNotificationsBeforeIndications() = runBlocking {
        val packets = mutableListOf<Pair<String, Boolean>>()
        subscribeNikonProfile({ true }) { id, indication -> packets += id to indication; 0 }
        assertEquals(listOf("2008" to false, "200a" to false, "2081" to false,
            "2000" to true, "2020" to true, "2021" to true), packets)
    }

    @Test fun requiredSubscriptionsWaitForAcknowledgementAndSkipAnOrphanControlCharacteristic() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val acknowledge = CompletableDeferred<Unit>()
        val packets = mutableListOf<String>()
        val setup = launch {
            subscribeNikonProfile({ it == "2021" }) { id, _ ->
                packets += id
                if (id == "2008") { entered.complete(Unit); acknowledge.await() }
                0
            }
        }
        entered.await()
        assertEquals(listOf("2008"), packets)
        acknowledge.complete(Unit)
        setup.join()
        assertEquals(listOf("2008", "2000"), packets)
    }

    @Test fun controlBusyUsesTheReferenceRecoveryWindow() = runBlocking {
        var controlWrites = 0
        var authenticationIndications = 0
        subscribeNikonProfile({ false }) { id, _ ->
            if (id == "2000") { authenticationIndications++; 0 }
            else if (++controlWrites == 1) 0x81 else 0
        }
        assertEquals(51, controlWrites)
        assertEquals(1, authenticationIndications)
    }

    @Test fun rejectedControlNotificationStopsBeforeAuthentication() {
        val packets = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            runBlocking { subscribeNikonProfile({ true }) { id, _ -> packets += id; 5 } }
        }
        assertEquals(listOf("2008"), packets)
    }

    @Test fun cancellationDuringControlSubscriptionNeverStartsTheNextDescriptor() = runBlocking {
        val pending = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val packets = mutableListOf<String>()
        val job = launch {
            subscribeNikonProfile({ true }) { id, _ -> packets += id; entered.complete(Unit); pending.await(); 0 }
        }
        entered.await()
        job.cancelAndJoin()
        assertEquals(listOf("2008"), packets)
    }

    @Test fun onlyTransientFailuresRestartTheWifiPreparationOnce() = runBlocking {
        val calls = mutableListOf<String>()
        val result = prepareNikonWifi(reset = { calls += "reset" }) {
            calls += "prepare"
            if (calls.size == 1) throw BleTransportException(133)
            "ready"
        }
        assertEquals("ready", result)
        assertEquals(listOf("prepare", "reset", "prepare"), calls)
        for (status in listOf(2, 5, 22)) assertFalse(retryableBleFailure(BleTransportException(status)))
        assertThrows(BleTransportException::class.java) {
            runBlocking { prepareNikonWifi<Unit>(reset = { calls += "retry" }) { throw BleTransportException(62) } }
        }
        assertEquals(1, calls.count { it == "retry" })
    }

    @Test fun scanFailureAfterStartupStillReachesWifiRetryPolicy() = runBlocking {
        val scan = CameraScan()
        scan.started.complete(Unit)
        scan.started.await()
        scan.fail(CameraScanFailed(3))
        var resets = 0
        prepareNikonWifi(reset = { resets++ }) {
            if (resets == 0) scan.checkResult()
        }
        assertEquals(1, resets)
        assertThrows(CameraScanFailed::class.java) {
            runBlocking { prepareNikonWifi<Unit>(reset = { resets++ }) { throw CameraScanFailed(4) } }
        }
        assertEquals(1, resets)
    }

    @Test fun anUnacknowledgedClassicMigrationCannotBeRetriedAsANewHotspotRequest() {
        val calls = mutableListOf<String>()
        val link = object : NikonWifiTransport {
            override fun readWifiConfiguration() = CameraWifiSettings("test", "", CameraWifiSecurity.OPEN)
            override fun migrateToWifi() { calls += "migrate"; throw IOException("no acknowledgement") }
            override fun close() { calls += "closed" }
        }
        val handoff = NikonWifiHandoff(link, "selected", "control", "transfer", null)
        assertThrows(IOException::class.java) { runBlocking { handoff.migrate { calls += "validated" } } }
        assertThrows(IllegalStateException::class.java) { runBlocking { handoff.migrate { } } }
        handoff.close()
        handoff.close()
        assertEquals(listOf("validated", "migrate", "closed"), calls)
    }

    @Test fun optionalNotificationCanBeAbsentButAuthenticationDescriptorMustComplete() {
        val packets = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            runBlocking { subscribeNikonProfile({ true }) { id, _ -> packets += id; if (id == "2008") 0 else null } }
        }
        assertEquals(listOf("2008", "200a", "2081", "2000"), packets)
    }
}
