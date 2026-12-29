package org.prooftray.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.camera.nikon.BluetoothLinkFailure
import org.prooftray.app.camera.nikon.BluetoothRetryBudget

class BluetoothRetryBudgetTest {
    @Test fun communicationCanRetryTenTimesWithoutRetryingLocalStorageFailures() {
        val budget = BluetoothRetryBudget()
        val transport = BluetoothLinkFailure("lost", java.io.EOFException())
        repeat(10) {
            assertFalse(budget.failed(1000, transport).exhausted)
            assertEquals(1000L, budget.state().delayMillis(1000))
        }
        budget.failed(1000, transport)
        assertTrue(budget.state().exhausted)
        budget.reset()
        assertFalse(budget.state().exhausted)
        assertTrue(budget.failed(1000, java.io.IOException("storage")).exhausted)
    }

    @Test fun unsupportedPendingItemsRequireAnExplicitRearm() {
        val budget = BluetoothRetryBudget()
        budget.block("unsupported pending items")
        assertTrue(budget.state().exhausted)
        assertEquals("unsupported pending items", budget.state().blockedReason)
        budget.reset()
        assertFalse(budget.state().exhausted)
    }
}
