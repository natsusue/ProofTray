package org.prooftray.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.SavedCamera
import org.prooftray.app.ui.CameraAction
import org.prooftray.app.ui.LibraryUiState
import org.prooftray.app.ui.cameraConnectionSummary
import org.prooftray.app.ui.cameraPrimaryAction

class CameraConnectionSummaryTest {
    @Test fun bondAloneDoesNotClaimAWorkingTransferLink() {
        val summary = cameraConnectionSummary(LibraryUiState(ble = BleState(systemPaired = true)))
        assertFalse(summary.bluetoothReady)
        assertFalse(summary.title.contains("就绪"))
    }

    @Test fun savedNikonBondDoesNotOfferAnUnsupportedHotspotWake() {
        val body = SavedCamera(make = CameraMake.NIKON, name = "Nikon", controlAddress = "ble", transferAddress = "btc", nikonWifiSupported = false)
        val state = LibraryUiState(settings = AppSettings().withCamera(body), ble = BleState(systemPaired = true, classicAddress = "btc"))
        assertFalse(cameraConnectionSummary(state).bluetoothReady)
        assertTrue(cameraConnectionSummary(state).title.contains("已配对"))
        assertEquals(CameraAction.MANUAL, cameraPrimaryAction(state).action)
    }

    @Test fun wifiSetupRemainsBusyUntilPtpSessionSucceeds() {
        val state = LibraryUiState(camera = CameraState(connecting = true, connectionPhase = ConnectionPhase.PTP,
            stage = "正在建立相机传图会话"), ble = BleState(authenticated = true, systemPaired = true))
        assertTrue(cameraConnectionSummary(state).busy)
        val connected = state.copy(camera = state.camera.copy(connecting = false, connected = true, connectionPhase = ConnectionPhase.READY))
        assertEquals("Wi-Fi 原片通道已就绪", cameraConnectionSummary(connected).title)
    }

    @Test fun bluetoothDataHandoffIsNotShownAsAConnectionFailure() {
        val state = LibraryUiState(ble = BleState(systemPaired = true), automatic = AutoDownloadState(transferring = true))
        assertEquals("蓝牙传图中", cameraConnectionSummary(state).title)
    }
}
