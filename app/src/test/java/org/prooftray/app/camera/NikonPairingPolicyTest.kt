package org.prooftray.app.camera

import org.junit.Assert.*
import org.junit.Test
import org.prooftray.app.camera.nikon.BleTransportException
import org.prooftray.app.camera.nikon.NikonGattStep
import org.prooftray.app.camera.nikon.NikonOpening
import org.prooftray.app.camera.nikon.NikonSearch
import org.prooftray.app.camera.nikon.isNikonAttributeRejection
import org.prooftray.app.camera.nikon.needsNikonControlAfterBond
import org.prooftray.app.camera.nikon.nikonFeatures
import org.prooftray.app.camera.nikon.nikonPowerReported
import org.prooftray.app.camera.nikon.nikonWifiSupported
import org.prooftray.app.camera.nikon.retryableBleFailure
import org.prooftray.app.camera.nikon.retryableNikonOpening
import org.prooftray.app.camera.nikon.shouldSyncNikonPairingClock
import org.prooftray.app.domain.AppSettings

class NikonPairingPolicyTest {
    @Test fun onlyAttributeRejectionsMayBeIgnoredForOptionalPairingWrites() {
        for (status in listOf(3, 5, 8, 13, 19)) assertTrue(isNikonAttributeRejection(status))
        for (status in listOf(0, 133, 257, GattFailure.TIMEOUT, GattFailure.DISCONNECTED)) {
            assertFalse(isNikonAttributeRejection(status))
        }
    }

    @Test fun phoneRegistrationAndControlDoNotShareRetryBudgets() {
        val pairing = NikonOpening.PAIRING
        val control = NikonOpening.CONTROL
        assertEquals(11, pairing.attempts)
        assertEquals(0L, pairing.rescanDelayMs)
        assertTrue((0 until pairing.attempts).none(pairing::forceLe))
        assertEquals(5, control.attempts)
        assertEquals(1000L, control.rescanDelayMs)
        assertFalse(control.forceLe(0))
        assertTrue((1 until control.attempts).all(control::forceLe))
        assertEquals(1, NikonSearch.PAIRING.rounds)
        assertEquals(13, NikonSearch.CONTROL.rounds)
        assertEquals(4000L, NikonSearch.RETRY.timeoutMs)
    }

    @Test fun retriesDistinguishLinkLossFromAnAttributeDenial() {
        val opening = BleTransportException(0x16, step = NikonGattStep.LINK)
        assertTrue(retryableNikonOpening(opening))
        assertFalse(retryableBleFailure(opening))
        assertTrue(retryableNikonOpening(BleTransportException("incomplete profile", step = NikonGattStep.DISCOVERY)))
        assertFalse(retryableNikonOpening(BleTransportException("not started", retryable = false)))
        assertFalse(retryableNikonOpening(BleTransportException(5, step = NikonGattStep.AUTHENTICATION)))
        assertFalse(retryableNikonOpening(kotlinx.coroutines.CancellationException("cancelled")))
        assertTrue(NikonGattStep.LINK.retry(8))
        assertFalse(NikonGattStep.AUTHENTICATION.retry(8))
        assertTrue(NikonGattStep.DISCOVERY.retry(2))
        assertFalse(NikonGattStep.ATTRIBUTE.retry(2))
        assertTrue(NikonGattStep.SUBSCRIPTION.retry(0x12))
        assertFalse(NikonGattStep.SUBSCRIPTION.retry(5))
        assertTrue(NikonGattStep.SUBSCRIPTION.retry(133))
    }

    @Test fun missingCapabilitiesAreDistinctFromAReportedNegative() {
        assertNull(nikonFeatures(byteArrayOf(16)))
        assertFalse(nikonWifiSupported(requireNotNull(nikonFeatures(ByteArray(4)))))
        assertTrue(nikonWifiSupported(requireNotNull(nikonFeatures(byteArrayOf(16, 0, 0, 0)))))
        assertTrue(nikonPowerReported(byteArrayOf(2)))
        assertFalse(nikonPowerReported(byteArrayOf()))
    }

    @Test fun anIdleBondCanBeSavedBeforeControlIsNeeded() {
        assertFalse(needsNikonControlAfterBond(BleState(), AppSettings()))
        assertTrue(needsNikonControlAfterBond(BleState(wifiRequested = true), AppSettings()))
        assertTrue(needsNikonControlAfterBond(BleState(imageTransferRequested = true), AppSettings()))
        assertTrue(needsNikonControlAfterBond(BleState(), AppSettings(autoDownload = true)))
    }

    @Test fun clockIsNotWrittenMerelyBecauseAModernCameraExposesIt() {
        assertFalse(AppSettings().pairingTimeSync)
        for (name in listOf("Z_6_2_1234567", "Z 6_2_1234567", "Z6II", "Z9_123", "unknown")) {
            assertFalse(shouldSyncNikonPairingClock(name, false))
            assertTrue(shouldSyncNikonPairingClock(name, true))
        }
    }

    @Test fun identifiedLegacyPairingInitializationsRemainEnabled() {
        for (model in listOf("D850", "D500", "D7500", "D5600", "D3400", "A900", "A300", "B700", "B500",
            "W300", "W300s", "W100", "P1000", "P1100")) {
            assertTrue(shouldSyncNikonPairingClock(model + "_1234", false))
        }
    }
}
