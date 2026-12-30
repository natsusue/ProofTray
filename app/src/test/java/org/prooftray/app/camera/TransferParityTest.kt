package org.prooftray.app.camera

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.camera.nikon.GET_LSS_IMAGE
import org.prooftray.app.camera.nikon.GET_PARTIAL_SPECIFIC_THUMB
import org.prooftray.app.camera.nikon.NikonImageProfile
import org.prooftray.app.camera.nikon.nikonDeliveredSize
import org.prooftray.app.camera.nikon.nikonWifiPolicy
import org.prooftray.app.camera.nikon.supportsNikonWmu
import org.prooftray.app.camera.runtime.transferKeys
import org.prooftray.app.camera.sony.SonyFileRef
import org.prooftray.app.camera.sony.SonyMediaFile
import org.prooftray.app.camera.sony.SonyOffer
import org.prooftray.app.camera.sony.SonyTransferGate
import org.prooftray.app.camera.sony.matchesOffer
import org.prooftray.app.camera.sony.sonyOfferResult
import org.prooftray.app.camera.sony.sonyOpeningTimeout
import org.prooftray.app.camera.sony.sonyResumeAction
import org.prooftray.app.camera.task.FileCheckpoint
import org.prooftray.app.camera.task.ResumeAction
import org.prooftray.app.camera.task.TransferOwner
import org.prooftray.app.camera.task.TransferRecordCodec
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.data.decodeSettings
import org.prooftray.app.data.encodeCameras
import org.prooftray.app.data.encodeSettings
import org.prooftray.app.data.migrateSettings
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.SavedCamera

class TransferParityTest {
    private val body = SavedCamera("s", CameraMake.SONY, "A", "ble")
    private val asset = PhotoAsset("p", "prooftray-remote://p", "A.ARW", MediaFormat.RAW, 500, sourceId = "camera",
        downloadState = DownloadState.REMOTE, cameraFileKey = "file", cameraContentKey = "item", rating = 3)
    private val photo = RemotePhoto(asset, 245, 1, "camera", "20261201T120000", catalogVersion = 1)
    private val task = TransferTask("a", photo, TransferOwner(CameraMake.SONY, body.id, photo.cameraIdentity), batchId = "batch",
        status = DownloadStatus.RUNNING, output = FileCheckpoint(synced = 128), onDisconnect = sonyResumeAction(photo, false))
    private val large = DownloadVariant.CAMERA_JPEG_8MP
    private val small = DownloadVariant.CAMERA_JPEG

    @Test fun aRedactedWifiCallbackCannotReplaceTheCamerasBssidOrProveTheOldRouteReturned() {
        val hotspot = WifiRouteId("Camera", "12:34:56:78:9A:BC")
        val hidden = WifiRouteId.observed("\"Camera\"", "02:00:00:00:00:00")
        val same = WifiRouteId.observed("Camera", "12:34:56:78:9a:bc")
        val other = WifiRouteId.observed("Camera", "12:34:56:78:9a:bd")
        val original = hotspot.confirmedBy(hidden)
        assertNull(WifiRouteId.observed("<unknown ssid>", null))
        assertTrue(WifiRouteId("Camera", null).matches(hidden))
        assertTrue(original.matches(same))
        assertFalse(original.matches(hidden))
        assertFalse(original.matches(other))
        assertThrows(CameraNetworkLost::class.java) { original.confirmedBy(other) }
        assertThrows(CameraNetworkLost::class.java) { original.confirmedBy(WifiRouteId("Other", null)) }
    }

    @Test fun recoveryRechecksUserIntentWhileWaitingForTheOriginalNetwork() {
        val owner = WifiRecoveryOwner("camera", body.id, 1000, false, false)
        val options = AppSettings().withCamera(body).copy(keepSonyWifi = true)
        val waiting = CameraState(connecting = true, recovering = true, connectionMake = CameraMake.SONY)
        assertTrue(owner.canContinue(waiting, options, false, pending = task.canTransfer))
        assertFalse(owner.canContinue(waiting, options, false, pending = false))
        assertFalse(owner.canContinue(waiting.copy(paused = true), options, true))
        assertFalse(owner.canContinue(waiting.copy(manuallyDisconnected = true), options, true))
        assertFalse(owner.canContinue(waiting, options.copy(selectedCameraId = "second"), true))
        assertFalse(owner.copy(registration = true).canContinue(waiting, options, true))
        assertFalse(owner.canContinue(waiting.copy(recovering = false), options, true))
    }

    @Test fun wifiRecoveryRejectsAnonymousSwitchedPausedAndDisconnectedSessions() {
        val active = CameraState(connected = true, make = CameraMake.SONY, sourceId = "camera", activeCameraId = body.id, wifiMode = CameraMode.AP)
        val owner = WifiRecoveryOwner("camera", body.id, 1000, false, false)
        val settings = AppSettings().withCamera(body)
        val lost = CameraNetworkLost()
        assertTrue(owner.allows(active, settings, true, 2000, lost))
        assertFalse(owner.allows(active.copy(paused = true), settings, true, 2000, lost))
        assertFalse(owner.allows(active.copy(manuallyDisconnected = true), settings, true, 2000, lost))
        assertFalse(owner.allows(active.copy(sourceId = "other"), settings, true, 2000, lost))
        assertFalse(owner.allows(active, settings.withCamera(body.copy(id = "other")), true, 2000, lost))
        assertFalse(owner.copy(registration = true).allows(active, settings, true, 2000, lost))
        assertFalse(owner.copy(sourceId = "session:1").allows(active.copy(sourceId = "session:1"), settings, true, 2000, lost))
        assertFalse(owner.allows(active, settings, true, 2000, PtpResponseException(0x1008, 0x2019)))
        assertFalse(owner.allows(active, settings, true, 2000, CameraOutputException("disk full")))
    }

    @Test fun foregroundAndBackgroundRecoveryRespectExplicitSettingsAndTheSecondFailureLimit() {
        val active = CameraState(connected = true, make = CameraMake.SONY, sourceId = "camera", activeCameraId = body.id)
        val owner = WifiRecoveryOwner("camera", body.id, 1000, true, false)
        val settings = AppSettings().withCamera(body)
        val lost = java.net.SocketTimeoutException()
        assertFalse(owner.allows(active, settings, true, 60_999, lost))
        assertTrue(owner.allows(active, settings, true, 61_000, lost))
        assertFalse(owner.allows(active, settings, false, 61_000, lost))
        assertTrue(owner.allows(active, settings.copy(keepSonyWifi = true), false, 61_000, lost, pending = task.canTransfer))
        assertFalse(owner.allows(active, settings.copy(keepSonyWifi = true), false, 61_000, lost,
            pending = task.copy(cancelRequested = true).canTransfer))
        assertFalse(settings.keepWifiInBackground(CameraMake.NIKON, CameraMode.AP))
        assertTrue(settings.keepWifiInBackground(CameraMake.NIKON, CameraMode.STA))
    }

    @Test fun onlyInterruptedManualContentsTransfersWaitForBatchConfirmation() {
        val paused = task.waitForSource()
        assertTrue(paused.snapshot().confirmResume)
        assertEquals(ResumeAction.CONFIRM_BATCH, paused.resume)
        assertFalse(paused.canClearHistory)
        assertTrue(TransferRecordCodec.decode(TransferRecordCodec.encode(paused)).snapshot().confirmResume)
        assertEquals(ResumeAction.RECONNECT, sonyResumeAction(photo, true))
        assertEquals(ResumeAction.NEW_OFFER, sonyResumeAction(photo.copy(selectionStamp = 4L), true))
    }

    @Test fun sonySettingsArePerBodyAndIndependentFromNikon() {
        val withSony = AppSettings(autoDownload = true, nikonAuto8Mp = true).withCamera(body)
            .updateSonyImports(body.id) { it.copy(notifications = true, difference = true, phoneSize = DownloadVariant.ORIGINAL) }
        val both = withSony.withCamera(body.copy(id = "second", controlAddress = "other"))
        assertFalse(both.sonyTransferNotifications)
        assertFalse(both.sonyDifferenceEnabled)
        assertEquals(small, both.effectiveManualVariant)
        val restored = decodeSettings(JSONObject(encodeSettings(both).toString())).copy(selectedCameraId = body.id)
        assertTrue(restored.sonyDifferenceEnabled && restored.sonyTransferNotifications && restored.nikonAuto8Mp)
        assertEquals(DownloadVariant.ORIGINAL, restored.effectiveManualVariant)
        assertEquals(small, restored.sonyOptions.differenceSize)
        assertTrue(restored.updateSonyImports(body.id) { it.copy(difference = false) }.sonyTransferNotifications)
    }

    @Test fun oldSelectionChoiceCannotSilentlyEnableAnotherBody() {
        val old = mapOf("savedCameras" to encodeCameras(listOf(body)), "selectedCameraId" to body.id,
            "autoDownload" to true, "autoKind" to "SONY_SELECTED")
        val restored = migrateSettings(old)
        assertTrue(restored.sonyTransferNotifications)
        assertFalse(restored.sonyDifferenceEnabled)
        assertFalse(restored.withCamera(SavedCamera("n", CameraMake.NIKON, "Z", "other")).automaticEnabled)
        val raw = migrateSettings(old + ("autoKind" to "RAW"))
        assertTrue(raw.sonyDifferenceEnabled)
        assertEquals(setOf(MediaFormat.RAW), raw.sonyOptions.formats)
        assertEquals(DownloadVariant.ORIGINAL, raw.sonyOptions.differenceSize)
    }

    @Test fun controlAndStandbyStateCrossTheProcessBoundaryWithoutLosingSelectionIdentity() {
        val camera = BleCamera("one", "Synthetic", make = CameraMake.SONY, sonyBackgroundTransfer = true, sonyPowered = true)
        assertEquals(30_000L, sonyOpeningTimeout(false, camera.sonyPowered))
        assertEquals(30_000L, sonyOpeningTimeout(true, null))
        assertEquals(60_000L, sonyOpeningTimeout(false, false))
        assertEquals(60_000L, sonyOpeningTimeout(false, null))
        val ble = BleState(listOf(camera), authenticated = true, connectedAddress = camera.address, imageTransferRequested = true,
            modelNumber = "Test", history = listOf("scan", "open"), systemPaired = true, locationRequested = true)
        assertEquals(ble, decodeBle(JSONObject(encodeBle(ble).toString())))
        val event = CameraState(sonyPtpReady = true, pairingTarget = camera, activeCameraId = body.id, manuallyDisconnected = false)
        assertEquals(event, decodeStatus(JSONObject(encodeStatus(event).toString())))
        val automatic = AutoDownloadState(true, "ready", 42L, false, "complete", true)
        assertEquals(automatic, decodeAuto(JSONObject(encodeAuto(automatic).toString())))
        assertEquals(CameraConnection(), decodeConnection(JSONObject(encodeConnection(CameraConnection()).toString())))
    }

    @Test fun locationStatePreservesResultsAndOptionalMetadataAcrossProcesses() {
        val failed = LocationSyncState(true, "位置同步失败：定位超时", 4.5f, 37L, phase = LocationSyncPhase.FAILED,
            lastRoute = "索尼蓝牙", lastError = "定位超时", eventSeq = 4_000_000_001L, updatedAtMillis = 1_800_000_000_000L)
        val synced = failed.copy(message = "已同步", phase = LocationSyncPhase.SYNCED, lastError = null)
        val waiting = synced.copy(message = "等待相机连接", phase = LocationSyncPhase.WAITING, waitingForCamera = true)
        val standby = waiting.copy(message = "等待机身请求", waitingForCamera = false)
        val startup = failed.copy(running = false, accuracyMetres = null, lastSentMillis = 0L, lastRoute = null)
        for (value in listOf(failed, synced, waiting, standby, startup, LocationSyncState())) {
            assertEquals(value, decodeLocation(JSONObject(encodeLocation(value).toString())))
        }
    }

    @Test fun explicitNullLocationAccuracyDecodesAsAbsent() {
        val data = JSONObject().put("running", true).put("message", "ok").put("accuracy", JSONObject.NULL).put("sent", 1L)
        assertNull(decodeLocation(data).accuracyMetres)
    }

    @Test fun legacyAndUnknownLocationPhasesFallBackToRunningState() {
        val legacy = JSONObject().put("running", true).put("message", "ready").put("accuracy", 4.5).put("sent", 37L)
        val waiting = LocationSyncState(true, "ready", 4.5f, 37L, phase = LocationSyncPhase.WAITING)
        assertEquals(waiting, decodeLocation(legacy))
        assertEquals(waiting, decodeLocation(legacy.put("phase", "UNKNOWN")))
        assertEquals(waiting.copy(running = false, phase = LocationSyncPhase.OFF), decodeLocation(legacy.put("running", false)))
    }

    @Test fun repeatedConfirmationsHaveDistinctIdsAndDoNotSurviveDisconnect() {
        val prompt = CameraConfirmation(CameraPrompt.NIKON_STATION, "0123")
        val pending = CameraState(connecting = true, prompt = prompt)
        val restored = decodeStatus(JSONObject(encodeStatus(pending).toString()))
        assertEquals(prompt, restored.prompt)
        assertFalse(prompt.id == CameraConfirmation(prompt.kind, prompt.target).id)
        assertNull(restored.disconnected(1).prompt)
    }

    @Test fun cameraProtocolPagesCommitAtomicallyAndRetainOnlySyncedBytesOnDisk() = runBlocking {
        val writer = CameraStatusWriter()
        val reader = CameraStatusReader()
        val original = CameraState(connected = true, catalogBatchSize = null, sourceId = "camera", generation = 18,
            tasks = List(136) { task.copy(id = "job-$it").snapshot(200) }, catalogIds = (0..4800).map { "item-$it" }.toSet(),
            catalogDates = listOf(CameraCaptureDay(1, 1000)), sonyBatch = 4, wifiMode = CameraMode.STA, sonyTransferReady = true)
        suspend fun roundTrip(input: CameraState): Int {
            val received = mutableListOf<CameraState>()
            var changed = 0
            writer.write(input) { value ->
                val packet = JSONObject(value.toString())
                changed += packet.optJSONArray("tasks")?.length() ?: 0
                reader.apply(packet)?.let(received::add)
            }
            assertEquals(input, received.single())
            return changed
        }
        assertEquals(136, roundTrip(original))
        val progressed = original.copy(tasks = original.tasks.toMutableList().apply { this[3] = this[3].copy(received = 247) })
        assertEquals(1, roundTrip(progressed))
        assertEquals(0, roundTrip(CameraState()))
        val restored = TransferRecordCodec.decode(TransferRecordCodec.encode(task))
        assertEquals(128L, restored.output.synced)
        assertEquals(1, restored.photo.catalogVersion)
        assertEquals("batch", restored.batchId)
        assertThrows(CameraFileChanged::class.java) { validateCameraFile(photo, photo.copy(catalogVersion = 2), true) }
        assertFalse(photo.matchesOffer(photo.copy(catalogVersion = 2)))
        assertTrue(photo.matchesOffer(photo.copy(handle = 91)))
        Unit
    }

    @Test fun liveOffersAndCatalogRowsShareOnlyTheSameMaterialAndSize() {
        val file = SonyMediaFile(SonyFileRef(1, 3, 1), "DCIM/101/A.ARW", 4096, 1, 1, 1730000000000L, 1730000000000L,
            1730000000000L, "card", 4000, 3000, "material", 1)
        fun mapped(item: SonyMediaFile) = requireNotNull(cameraPhoto(item.info(), item.ref.id, "body", "camera"))
        val catalog = mapped(file)
        val selection = mapped(file.copy(media = "selection:8", createdUtc = 0, createdLocal = 0, managementVersion = null))
        assertFalse(catalog.asset.id == selection.asset.id)
        assertTrue(catalog.transferKeys(DownloadVariant.ORIGINAL).intersect(selection.transferKeys(DownloadVariant.ORIGINAL)).isNotEmpty())
        assertTrue(catalog.transferKeys(small).intersect(selection.transferKeys(small)).isNotEmpty())
        assertTrue(catalog.transferKeys(small).intersect(selection.transferKeys(DownloadVariant.ORIGINAL)).isEmpty())
        val jpeg = mapped(file.copy(path = "DCIM/101/A.JPG"))
        assertTrue(jpeg.transferKeys(DownloadVariant.ORIGINAL).intersect(selection.transferKeys(DownloadVariant.ORIGINAL)).isEmpty())
    }

    @Test fun onlyAnExplicitCancelCanSkipACameraOfferAfterALocalFailure() {
        val waiting = task.waitForSource()
        assertEquals(SonyOffer.DEFERRED, sonyOfferResult(waiting, CameraOutputException("disk full")))
        assertEquals(SonyOffer.INTERRUPTED, sonyOfferResult(waiting, CameraNetworkLost()))
        assertEquals(SonyOffer.CANCELLED, sonyOfferResult(waiting.copy(cancelRequested = true)))
        assertEquals(SonyOffer.SAVED, sonyOfferResult(task.copy(status = DownloadStatus.COMPLETED)))
    }

    @Test fun pushCannotInterruptFilesInOnePhoneSelection() = runBlocking {
        val gate = SonyTransferGate()
        assertTrue(gate.tryPull(task.batchId))
        val events = mutableListOf<String>()
        val push = async(start = CoroutineStart.UNDISPATCHED) { gate.push { events.add("push") } }
        repeat(3) {
            assertTrue(gate.accepts(task.copy(id = it.toString())))
            assertFalse(gate.accepts(task.copy(id = "four", batchId = "later")))
            events.add("pull$it")
            assertFalse(push.isCompleted)
        }
        gate.endPull(task.batchId)
        push.await()
        assertEquals(listOf("pull0", "pull1", "pull2", "push"), events)
    }

    @Test fun nikonStationCopiesAndOriginalExtensionAreSeparate() {
        val option = AppSettings(autoDownload = true)
        assertEquals(WifiImportPolicy(small, setOf(MediaFormat.JPEG, MediaFormat.HEIF)), option.nikonWifiPolicy(station = true))
        assertNull(option.nikonWifiPolicy(station = false))
        val legacy = setOf(0x9407, 0x9408, GET_LSS_IMAGE)
        assertTrue(supportsNikonWmu(legacy))
        assertFalse(supportsNikonWmu(legacy + 0x9521))
        assertFalse(supportsNikonWmu(legacy - 0x9407))
        assertEquals(WifiImportPolicy(small, setOf(MediaFormat.JPEG)), option.nikonWifiPolicy(false, legacyForeground = true))
        val original = option.copy(autoKind = AutoDownloadKind.RAW, nikonHotspotImport = true)
        assertEquals(WifiImportPolicy(DownloadVariant.ORIGINAL, setOf(MediaFormat.RAW)), original.nikonWifiPolicy(station = false))
        assertNull(option.withCamera(body).nikonWifiPolicy(station = true))
    }

    @Test fun capabilitiesAndToneAreReadOnDemandAndCachedPerSession() {
        val commands = mutableListOf<Int>()
        val operations = setOf(0x944c, GET_LSS_IMAGE, GET_PARTIAL_SPECIFIC_THUMB, 0x943b)
        val profile = NikonImageProfile("NIKON Z f", "1.00") { op, args ->
            commands += op
            if (op == 0x943b) byteArrayOf(2)
            else ByteArray(32).apply { if (args[0].toInt() == GET_PARTIAL_SPECIFIC_THUMB) this[4] = 1 }
        }
        assertEquals(small, profile.choose(small, MediaFormat.JPEG, operations))
        assertTrue(commands.isEmpty())
        assertEquals(small, profile.choose(large, MediaFormat.RAW, operations))
        repeat(2) { assertEquals(large, profile.choose(large, MediaFormat.JPEG, operations)) }
        assertEquals(listOf(0x943b, 0x944c, 0x944c), commands)
        assertFalse(profile.supportsEight(GET_LSS_IMAGE, operations))
        assertEquals(small, nikonDeliveredSize(large, MediaFormat.RAW, MediaFormat.HEIF))
        assertEquals(large, nikonDeliveredSize(large, MediaFormat.HEIF, MediaFormat.HEIF))
        val old = NikonImageProfile("NIKON Z 9", "C 1.11") { _, _ -> error("Old firmware") }
        assertEquals(small, old.choose(large, MediaFormat.JPEG, operations))
        val current = NikonImageProfile("NIKON Z 9", "C 2.00") { _, _ -> error("No command feature") }
        assertEquals(large, current.choose(large, MediaFormat.JPEG, setOf(GET_LSS_IMAGE)))
    }
}
