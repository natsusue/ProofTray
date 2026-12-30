package org.prooftray.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoBrowserState
import org.prooftray.app.domain.PhotoCollection
import org.prooftray.app.domain.SavedCamera
import org.prooftray.app.domain.cameraCaptureKey
import org.prooftray.app.domain.cameraFileKey
import org.prooftray.app.domain.collectionAssets

class OriginalStateTest {
    private fun cameraFile(id: String, name: String, format: MediaFormat, state: DownloadState): PhotoAsset {
        val source = "Z6II:sample"
        val capture = 1700000000000L
        return PhotoAsset(id, "sample:$id", name, format, sourceId = source, downloadState = state,
            cameraCaptureKey = cameraCaptureKey(source, name, capture), cameraFileKey = cameraFileKey(source, "card:1", name, 1024, capture))
    }

    private val raw = cameraFile("raw", "DSC_0002.NEF", MediaFormat.RAW, DownloadState.REMOTE)
    private val jpeg = cameraFile("jpg", "DSC_0002.JPG", MediaFormat.JPEG, DownloadState.REMOTE)

    private fun importState(asset: PhotoAsset, variant: DownloadVariant): OriginalState =
        originalStateResolver(listOf(asset), importing = true, variant = variant)(asset)

    @Test fun unimportedPhotosNameTheOriginalAndHaveNoBadge() {
        for (variant in DownloadVariant.entries) {
            assertEquals(OriginalState(null, "RAW 在相机"), importState(raw, variant))
            assertEquals(OriginalState(null, "原片在相机"), importState(jpeg, variant))
        }
    }

    @Test fun downloadedOriginalDoesNotClaimToHaveImportedAMissingCopy() {
        val local = raw.copy(downloadState = DownloadState.DOWNLOADED)
        assertEquals(OriginalState("已导入", "RAW 已在手机"), importState(local, DownloadVariant.ORIGINAL))
        val both = local.copy(importedAtMillis = 1L, jpegCopyImportedAtMillis = 2L, jpeg8MpImportedAtMillis = 3L)
        for (variant in listOf(DownloadVariant.CAMERA_JPEG, DownloadVariant.CAMERA_JPEG_8MP)) {
            assertEquals(OriginalState("已有原片", "RAW 已在手机"), importState(local, variant))
            assertEquals(OriginalState("已导入", "RAW 已在手机"), importState(both, variant))
        }
        val small = local.copy(jpegCopyImportedAtMillis = 1L)
        assertEquals(OriginalState("已有原片", "RAW 已在手机"), importState(small, DownloadVariant.CAMERA_JPEG_8MP))
    }

    @Test fun matchingLocalFileConfirmsTheOriginalButExportsAndCompanionsDoNot() {
        val remote = jpeg.copy(importedAtMillis = 1L)
        val local = jpeg.copy(id = "phone", downloadState = DownloadState.DOWNLOADED)
        val assets = listOf(remote, local)
        assertEquals(OriginalState("已导入", "原片已在手机"), originalStateResolver(assets, true)(remote))
        assertEquals(OriginalState("已有原片", "原片已在手机"), originalStateResolver(assets, true, DownloadVariant.CAMERA_JPEG)(remote))
        val copies = listOf(remote, local.copy(companionOfId = remote.id), local.copy(id = "export", derivedFromId = remote.id))
        assertEquals(OriginalState("待确认", "曾导入原片 · 手机文件待确认"), originalStateResolver(copies, true)(remote))
        assertEquals(OriginalState(null, "RAW 在相机"), originalStateResolver(assets, true)(raw))
    }

    @Test fun originalHistoryAloneDoesNotConfirmAPhoneFile() {
        val previous = raw.copy(importedAtMillis = 1L)
        for (variant in DownloadVariant.entries) {
            assertEquals(OriginalState("待确认", "曾导入原片 · 手机文件待确认"), importState(previous, variant))
        }
        val both = jpeg.copy(importedAtMillis = 1L, jpegCopyImportedAtMillis = 2L, jpeg8MpImportedAtMillis = 3L)
        assertEquals(OriginalState("待确认", "曾导入原片 · 手机文件待确认"), importState(both, DownloadVariant.ORIGINAL))
        assertEquals(OriginalState("已导副本", "曾导入约 2MP 副本 · 曾导入原片，手机文件待确认"), importState(both, DownloadVariant.CAMERA_JPEG))
        assertEquals(OriginalState("已导副本", "曾导入约 8MP 副本 · 曾导入原片，手机文件待确认"), importState(both, DownloadVariant.CAMERA_JPEG_8MP))
    }

    @Test fun portableHistoryOnlyBadgesTheCorrespondingSizeAndStillLocatesTheOriginal() {
        for ((photo, camera) in listOf(raw to "RAW 在相机", jpeg to "原片在相机")) {
            val small = photo.copy(jpegCopyImportedAtMillis = 1L)
            val large = photo.copy(jpeg8MpImportedAtMillis = 2L)
            val both = small.copy(jpeg8MpImportedAtMillis = 2L)
            val smallText = "曾导入约 2MP 副本 · $camera"
            val largeText = "曾导入约 8MP 副本 · $camera"
            assertEquals(OriginalState(null, smallText), importState(small, DownloadVariant.ORIGINAL))
            assertEquals(OriginalState(null, largeText), importState(large, DownloadVariant.ORIGINAL))
            assertEquals(OriginalState(null, smallText), importState(small, DownloadVariant.CAMERA_JPEG_8MP))
            assertEquals(OriginalState(null, largeText), importState(large, DownloadVariant.CAMERA_JPEG))
            assertEquals(OriginalState("已导副本", smallText), importState(small, DownloadVariant.CAMERA_JPEG))
            assertEquals(OriginalState("已导副本", largeText), importState(large, DownloadVariant.CAMERA_JPEG_8MP))
            assertEquals(OriginalState("已导副本", smallText), importState(both, DownloadVariant.CAMERA_JPEG))
            assertEquals(OriginalState("已导副本", largeText), importState(both, DownloadVariant.CAMERA_JPEG_8MP))
            assertEquals(OriginalState(null, "曾导入约 2MP 和 8MP 副本 · $camera"), importState(both, DownloadVariant.ORIGINAL))
        }
    }

    @Test fun queuedTakesPriorityOverBothImportHistories() {
        val queued = raw.copy(downloadState = DownloadState.QUEUED, importedAtMillis = 1L,
            jpegCopyImportedAtMillis = 2L, jpeg8MpImportedAtMillis = 3L)
        val assets = listOf(queued, raw.copy(id = "phone", downloadState = DownloadState.DOWNLOADED))
        assertEquals(OriginalState("等待导入", "RAW 等待导入"), originalStateResolver(assets, true)(queued))
        assertEquals(OriginalState.QUEUED, originalStateResolver(assets, false)(queued))
        assertEquals(OriginalState.QUEUED, importState(jpeg.copy(downloadState = DownloadState.QUEUED), DownloadVariant.ORIGINAL))
        for (variant in listOf(DownloadVariant.CAMERA_JPEG, DownloadVariant.CAMERA_JPEG_8MP)) {
            assertEquals(OriginalState("等待导入", "副本等待导入"), originalStateResolver(assets, true, variant)(queued))
        }
    }

    @Test fun sonyUsesItsOwnPhoneSizeForTheBadgeAndNewFilter() {
        val photo = raw.copy(inImportList = true, jpegCopyImportedAtMillis = 1L)
        val browser = PhotoBrowserState(collection = PhotoCollection.CAMERA_IMPORT)
        val settings = AppSettings(manualVariant = DownloadVariant.CAMERA_JPEG)
        fun newPhotos(variant: DownloadVariant) = collectionAssets(listOf(photo), browser, photo.sourceId, setOf(photo.id), variant)

        assertEquals(emptyList<PhotoAsset>(), newPhotos(settings.effectiveManualVariant))
        val connected = settings.withCamera(SavedCamera("1", CameraMake.SONY, "Sony", "sony"))
        assertEquals(DownloadVariant.CAMERA_JPEG, connected.effectiveManualVariant)
        val sony = connected.updateSonyImports("1") { it.copy(phoneSize = DownloadVariant.ORIGINAL) }.effectiveManualVariant
        assertEquals(DownloadVariant.ORIGINAL, sony)
        assertEquals(OriginalState(null, "曾导入约 2MP 副本 · RAW 在相机"), importState(photo, sony))
        assertEquals(listOf(photo), newPhotos(sony))
    }

    @Test fun importingPairedJpegDoesNotCountAsImportingNef() {
        val nef = cameraFile("nef", "DSC_0001.NEF", MediaFormat.RAW, DownloadState.REMOTE)
        val jpeg = cameraFile("jpeg", "DSC_0001.JPG", MediaFormat.JPEG, DownloadState.DOWNLOADED)
        val copy = jpeg.copy(id = "portable", companionOfId = nef.id, cameraFileKey = "portable-key")
        assertEquals(nef.cameraCaptureKey, jpeg.cameraCaptureKey)
        assertEquals(OriginalState.JPEG_ONLY, originalStateResolver(listOf(nef, jpeg, copy), false)(copy))
        assertEquals(OriginalState.JPEG_ONLY, originalStateResolver(listOf(jpeg, copy), false)(copy))
        val orphan = copy.copy(cameraCaptureKey = null)
        assertEquals(OriginalState.JPEG_ONLY, originalStateResolver(listOf(orphan), false)(orphan))
        val localNef = nef.copy(downloadState = DownloadState.DOWNLOADED)
        assertEquals(OriginalState.LOCAL, originalStateResolver(listOf(localNef, jpeg, copy), false)(copy))
        assertEquals(OriginalState.LOCAL, originalStateResolver(listOf(nef, localNef.copy(id = "wifi"), jpeg, copy), false)(copy))
        assertEquals(OriginalState.LOCAL, originalStateResolver(listOf(localNef.copy(id = "wifi"), jpeg, copy), false)(copy))
        val copyOfJpeg = copy.copy(companionOfId = jpeg.id)
        assertEquals(OriginalState.LOCAL, originalStateResolver(listOf(nef, jpeg, copyOfJpeg), false)(copyOfJpeg))
    }

    @Test fun appExportsAreNotLabeledAsCameraJpegCompanions() {
        val exported = cameraFile("export", "edited.jpg", MediaFormat.JPEG, DownloadState.DOWNLOADED).copy(derivedFromId = raw.id)
        assertEquals(OriginalState.NO_ORIGINAL, originalStateResolver(listOf(raw, exported), false)(exported))
    }

    @Test fun libraryKeepsHeifCompanionsAndStandalonePhoneFilesDistinct() {
        val heif = jpeg.copy(format = MediaFormat.HEIF, downloadState = DownloadState.DOWNLOADED, companionOfId = raw.id)
        val standalone = jpeg.copy(id = "local", downloadState = DownloadState.DOWNLOADED)
        val resolve = originalStateResolver(listOf(raw, heif, standalone), importing = false)
        assertEquals(OriginalState.HEIF_ONLY, resolve(heif))
        assertEquals(OriginalState.LOCAL, resolve(standalone))
    }
}
