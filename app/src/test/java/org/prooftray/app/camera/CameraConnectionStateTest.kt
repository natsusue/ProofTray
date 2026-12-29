package org.prooftray.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.camera.task.FileCheckpoint
import org.prooftray.app.camera.task.TransferOwner
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.SavedCamera
import org.prooftray.app.domain.SonyImportOptions

class CameraConnectionStateTest {
    @Test fun aManualRouteCannotCarryAnotherCamerasAutomaticWork() {
        val target = SavedCamera("selected", CameraMake.SONY, "Sony", "paired", wifiSourceId = "body")
        val active = CameraState(connected = true, make = CameraMake.SONY, sourceId = "body")
        assertTrue(active.matchesSelection(target))
        assertFalse(active.copy(make = CameraMake.NIKON).matchesSelection(target))
        assertFalse(active.copy(sourceId = "different").matchesSelection(target))
        assertFalse(active.copy(activeCameraId = "other").matchesSelection(target))
    }

    @Test fun aManualConnectionNeedsAPositiveCameraMatchBeforeAutomaticWork() {
        for (make in listOf(CameraMake.NIKON, CameraMake.SONY)) {
            val target = SavedCamera("selected", make, "camera", "ble", serial = "1234")
            val active = CameraState(connected = true, make = make, sourceId = "camera:5678")
            assertFalse(active.matchesSelection(target))
            assertFalse(active.copy(bluetoothAssisted = true).matchesSelection(target))
            assertTrue(active.copy(activeCameraId = target.id, sourceId = "camera:1234").matchesSelection(target))
        }
    }

    @Test fun catalogBusyDoesNotDisableReconnect() {
        assertTrue(CameraState(connected = false, busy = true).canConnect)
        assertTrue(CameraState(connected = true, busy = true).canConnect)
    }

    @Test fun activeConnectionAttemptDisablesDuplicateConnect() {
        assertFalse(CameraState(connecting = true, busy = true).canConnect)
    }

    @Test fun cancellingConnectionReleasesAllWorkFlags() {
        val state = CameraState(connecting = true, busy = true, generation = 2, transmissionPaused = true)
        val disconnected = state.disconnected(3)
        assertTrue(disconnected.canConnect)
        assertFalse(disconnected.connected)
        assertFalse(disconnected.busy)
        assertFalse(disconnected.transmissionPaused)
        assertEquals(3, disconnected.generation)
    }

    @Test fun lateCatalogCallbackCannotMakeDisconnectedScreenBusyAgain() {
        val disconnected = CameraState(connected = true, busy = true, generation = 2).disconnected(3)
        val oldProgress = BrowseProgress(2, 20, 100, true, true, setOf("old"))
        assertSame(disconnected, disconnected.withCatalogProgress(oldProgress))
    }

    @Test fun oldCatalogCompletionCannotChangeANewConnectionAttempt() {
        val connecting = CameraState(connecting = true, busy = true, generation = 3, stage = "选择 Wi-Fi")
        assertSame(connecting, connecting.withCatalogProgress(BrowseProgress(2, 50, 50, false, false, emptySet())))
        val connected = connecting.copy(connecting = false, connected = true)
        assertSame(connected, connected.withCatalogProgress(BrowseProgress(2, 50, 50, false, false, emptySet())))
    }

    @Test fun currentCatalogProgressStillUpdatesTheConnectedScreen() {
        val state = CameraState(connected = true, generation = 3)
        val reading = state.withCatalogProgress(BrowseProgress(3, 8, 100, true, true, setOf("photo")))
        assertTrue(reading.busy)
        assertEquals(8, reading.indexed)
        assertEquals(setOf("photo"), reading.catalogIds)
        assertFalse(reading.withCatalogProgress(BrowseProgress(3, 50, 100, false, true, setOf("photo"))).busy)
    }

    @Test fun manualImportUsesTheConnectedBodyAndCapsAnUnidentifiedPtpRouteAtOriginals() {
        val saved = SavedCamera("selected", CameraMake.SONY, "A", "ble")
        val other = SavedCamera("other", CameraMake.SONY, "B", "ble2", sonyImports = SonyImportOptions(phoneSize = DownloadVariant.ORIGINAL))
        val settings = AppSettings(manualVariant = DownloadVariant.CAMERA_JPEG_8MP).withCamera(other).withCamera(saved)
        val active = CameraState(connected = true, make = CameraMake.SONY, activeCameraId = other.id)
        assertEquals(DownloadVariant.ORIGINAL, active.manualImportChoice(settings).variant)
        assertTrue(active.manualImportChoice(settings).temporary)
        assertEquals(DownloadVariant.CAMERA_JPEG, active.manualImportChoice(settings, DownloadVariant.CAMERA_JPEG).variant)
        val selected = active.copy(activeCameraId = saved.id).manualImportChoice(settings)
        assertFalse(selected.temporary)
        assertEquals(DownloadVariant.CAMERA_JPEG, selected.variant)
        val nikon = active.copy(make = CameraMake.NIKON, activeCameraId = null)
        assertEquals(DownloadVariant.CAMERA_JPEG_8MP, nikon.manualImportChoice(settings).variant)
        val standard = nikon.copy(make = CameraMake.OTHER)
        assertEquals(DownloadVariant.ORIGINAL, standard.manualImportChoice(settings, DownloadVariant.CAMERA_JPEG).variant)
    }

    @Test fun lostConnectionPreservesTransferCheckpointAndPauseChoice() {
        val asset = PhotoAsset("photo", "content://media/external/file/7", "test.nef", MediaFormat.RAW)
        val photo = RemotePhoto(asset, 42, 1, "test-camera", "")
        val task = TransferTask("task", photo, TransferOwner(CameraMake.NIKON, null, "test-camera"),
            output = FileCheckpoint(uri = "content://media/external/file/8", synced = 262144)).snapshot()
        assertEquals(null, task.outputUri)
        val state = CameraState(connected = true, busy = true, tasks = listOf(task), paused = true, generation = 2)
        val disconnected = state.disconnected(3, "网络中断")
        assertEquals(state.tasks, disconnected.tasks)
        assertTrue(disconnected.paused)
        assertTrue(disconnected.canConnect)
        assertFalse(disconnected.busy)
        assertEquals("网络中断", disconnected.message)
    }
}
