package org.prooftray.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.data.PreviewOrigin
import org.prooftray.app.domain.DetailViewport
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PreviewDimensions
import org.prooftray.app.domain.PreviewTransform

class ZoomDetailStatusTest {
    @Test fun missingPreviewDistinguishesReadingFromFailure() {
        assertEquals(ZoomDetailStatus.LOADING, zoomDetailStatus(hasPreview = false, previewLoading = true))
        assertEquals(ZoomDetailStatus.FAILED, zoomDetailStatus(hasPreview = false, previewLoading = false))
        assertEquals(ZoomDetailStatus.LOADING, zoomDetailStatus(hasPreview = false, detailLoading = true))
        assertEquals(ZoomDetailStatus.HIGH_RES, zoomDetailStatus(hasPreview = false, hasPatch = true))
    }

    @Test fun aCachedPreviewAloneStaysOrdinaryEvenWhenOriginalIsQueuedOrOffline() {
        assertEquals(ZoomDetailStatus.PREVIEW, zoomDetailStatus(hasPreview = true))
        assertEquals(ZoomDetailStatus.PREVIEW, zoomDetailStatus(hasPreview = true, previewLoading = true))
        assertEquals(ZoomDetailStatus.HIGH_RES, zoomDetailStatus(hasPreview = true, nativePreview = true))
    }

    @Test fun onlyAnUnscaledOriginalQualifiesWithoutDetail() {
        val size = PreviewDimensions(3200, 1800)
        assertTrue(isNativePreview(PreviewOrigin.ORIGINAL, size, size))
        assertFalse(isNativePreview(PreviewOrigin.ORIGINAL, size.copy(width = 3199), size))
        assertFalse(isNativePreview(PreviewOrigin.ORIGINAL, size.copy(height = 1799), size))
        assertFalse(isNativePreview(PreviewOrigin.CAMERA, size, size))
        assertFalse(isNativePreview(PreviewOrigin.RAW_EMBEDDED, size, size))
    }

    @Test fun readingAndFailureTakePrecedenceOverAnOlderPatchUntilZoomOut() {
        assertEquals(ZoomDetailStatus.LOADING, zoomDetailStatus(hasPreview = true, detailLoading = true))
        assertEquals(ZoomDetailStatus.HIGH_RES, zoomDetailStatus(hasPreview = true, hasPatch = true))
        assertEquals(ZoomDetailStatus.LOADING, zoomDetailStatus(hasPreview = true, hasPatch = true, detailLoading = true))
        assertEquals(ZoomDetailStatus.FAILED, zoomDetailStatus(hasPreview = true, detailFailed = true))
        assertEquals(ZoomDetailStatus.FAILED, zoomDetailStatus(hasPreview = true, hasPatch = true, detailFailed = true))
        assertEquals(ZoomDetailStatus.PREVIEW, zoomDetailStatus(hasPreview = true))
    }

    @Test fun panningBeyondOverscanOrZoomingPastSampleResolutionRequestsAnotherTile() {
        val image = PreviewDimensions(12000, 8000)
        val budget = 2_000_000L
        val view = DetailViewport(1000, 1000, PreviewTransform(3f))
        val first = checkNotNull(view.missingDetailWindow(image, null, budget))
        val smallPan = view.copy(transform = PreviewTransform(3f, x = 0.06f))
        assertNull(smallPan.missingDetailWindow(image, first, budget))
        val largePan = view.copy(transform = PreviewTransform(3f, x = 0.5f))
        val second = checkNotNull(largePan.missingDetailWindow(image, first, budget))
        assertNull(largePan.missingDetailWindow(image, second, budget))
        val zoomed = view.copy(transform = PreviewTransform(12f))
        assertTrue(first.area.contains(zoomed.visible(zoomed.frame(image))))
        assertNotNull(zoomed.missingDetailWindow(image, first, budget))
    }

    private val raw = PhotoAsset("raw", "camera://raw", "DSC0001.ARW", MediaFormat.RAW, downloadState = DownloadState.REMOTE)

    @Test fun originalImportNamesRawAndJpegAccurately() {
        val jpeg = raw.copy(format = MediaFormat.JPEG, name = "DSC0001.JPG")
        assertEquals(ViewerImportActionKind.IMPORT_RAW to "导入 RAW",
            viewerImportAction(raw, hasVisibleLibraryPhoto = false, variant = DownloadVariant.ORIGINAL,
                connected = true, canImport = true, hasLibraryJump = true, hasTasksJump = true))
        assertEquals(ViewerImportActionKind.IMPORT_ORIGINAL to "导入原片",
            viewerImportAction(jpeg, hasVisibleLibraryPhoto = false, variant = DownloadVariant.ORIGINAL,
                connected = true, canImport = true, hasLibraryJump = true, hasTasksJump = true))
    }

    @Test fun cameraCopiesKeepTheirSizeEvenWhenTheOriginalIsLocal() {
        val local = raw.copy(downloadState = DownloadState.DOWNLOADED)
        assertEquals(ViewerImportActionKind.IMPORT_2MP to "导入 2MP 副本",
            viewerImportAction(local, hasVisibleLibraryPhoto = true, variant = DownloadVariant.CAMERA_JPEG,
                connected = true, canImport = true, hasLibraryJump = true, hasTasksJump = true))
        assertEquals(ViewerImportActionKind.IMPORT_8MP to "导入 8MP 副本",
            viewerImportAction(local, hasVisibleLibraryPhoto = true, variant = DownloadVariant.CAMERA_JPEG_8MP,
                connected = true, canImport = true, hasLibraryJump = true, hasTasksJump = true))
    }

    @Test fun libraryJumpRequiresConfirmedVisibilityAndHiddenOriginalsStayImportable() {
        val local = raw.copy(downloadState = DownloadState.DOWNLOADED)
        val hidden = local.copy(hiddenFromLibrary = true)
        val hiddenHasMatch = visibleLibraryPhotoId(listOf(hidden), hidden) != null
        val library = ViewerImportActionKind.VIEW_LIBRARY to "在图库查看"
        val importRaw = ViewerImportActionKind.IMPORT_RAW to "导入 RAW"
        assertEquals(library, viewerImportAction(local, hasVisibleLibraryPhoto = true, variant = DownloadVariant.ORIGINAL,
            connected = false, canImport = true, hasLibraryJump = true, hasTasksJump = false))
        assertEquals(library, viewerImportAction(raw, hasVisibleLibraryPhoto = true, variant = DownloadVariant.ORIGINAL,
            connected = false, canImport = false, hasLibraryJump = true, hasTasksJump = false))
        assertEquals(importRaw, viewerImportAction(hidden, hasVisibleLibraryPhoto = hiddenHasMatch, variant = DownloadVariant.ORIGINAL,
            connected = false, canImport = true, hasLibraryJump = true, hasTasksJump = false))
        assertEquals(importRaw, viewerImportAction(local, hasVisibleLibraryPhoto = false, variant = DownloadVariant.ORIGINAL,
            connected = false, canImport = true, hasLibraryJump = true, hasTasksJump = false))
        assertEquals(importRaw, viewerImportAction(local, hasVisibleLibraryPhoto = true, variant = DownloadVariant.ORIGINAL,
            connected = false, canImport = true, hasLibraryJump = false, hasTasksJump = false))
    }

    @Test fun queuedPhotoPrefersTasksOverLibraryAndConnectionWhenAvailable() {
        val queued = raw.copy(downloadState = DownloadState.QUEUED)
        assertEquals(ViewerImportActionKind.VIEW_TASKS to "查看任务",
            viewerImportAction(queued, hasVisibleLibraryPhoto = true, variant = DownloadVariant.ORIGINAL,
                connected = false, canImport = false, hasLibraryJump = true, hasTasksJump = true))
        assertEquals(ViewerImportActionKind.CONNECT_CAMERA to "连接相机",
            viewerImportAction(queued, hasVisibleLibraryPhoto = false, variant = DownloadVariant.CAMERA_JPEG,
                connected = false, canImport = false, hasLibraryJump = true, hasTasksJump = false))
    }

    @Test fun connectionActionRequiresBothDisconnectionAndAnUnavailableImport() {
        assertEquals(ViewerImportActionKind.CONNECT_CAMERA to "连接相机",
            viewerImportAction(raw, hasVisibleLibraryPhoto = false, variant = DownloadVariant.ORIGINAL,
                connected = false, canImport = false, hasLibraryJump = true, hasTasksJump = true))
        assertEquals(ViewerImportActionKind.IMPORT_RAW to "导入 RAW",
            viewerImportAction(raw, hasVisibleLibraryPhoto = false, variant = DownloadVariant.ORIGINAL,
                connected = true, canImport = false, hasLibraryJump = true, hasTasksJump = true))
    }
}
