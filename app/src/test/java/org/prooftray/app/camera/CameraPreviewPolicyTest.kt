package org.prooftray.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.camera.nikon.GET_FHD_PICTURE
import org.prooftray.app.camera.nikon.GET_LARGE_THUMB
import org.prooftray.app.camera.nikon.GET_LSS_IMAGE
import org.prooftray.app.camera.nikon.GET_PARTIAL_SPECIFIC_THUMB
import org.prooftray.app.camera.nikon.nikonPortableCommands
import org.prooftray.app.camera.nikon.nikonPreviewCommands
import org.prooftray.app.camera.sony.sonyPreviewRequests
import org.prooftray.app.domain.PreviewDimensions

class CameraPreviewPolicyTest {
    @Test fun nikonDoesNotProbeLargeThumbnailWhenDeviceInfoOmitsIt() {
        val commands = nikonPreviewCommands(false, setOf(GET_THUMB), rejected = emptySet())
        assertEquals(listOf(GET_THUMB), commands.map { it.operation })
        assertTrue(commands.first().parameters(42).contentEquals(longArrayOf(42)))
    }

    @Test fun unknownVendorDoesNotReceiveAnUnadvertisedNikonCommand() {
        val (operation, params) = thumbnailRequest(42)
        assertEquals(GET_THUMB, operation)
        assertTrue(params.contentEquals(longArrayOf(42)))
    }

    @Test fun explicitlyUnsupportedOperationsAreNotRetriedForEachPhoto() {
        val commands = nikonPreviewCommands(true, setOf(GET_LARGE_THUMB, GET_FHD_PICTURE), setOf(GET_LARGE_THUMB))
        assertEquals(listOf(GET_FHD_PICTURE, GET_THUMB), commands.map { it.operation })
    }

    @Test fun gridUsesVgaAndDetailedViewUsesFullHdPortableCopy() {
        val supported = setOf(GET_LARGE_THUMB, GET_FHD_PICTURE, GET_LSS_IMAGE)
        val grid = nikonPreviewCommands(false, supported, emptySet())
        val detail = nikonPreviewCommands(true, supported, emptySet())
        assertTrue(grid.single { it.operation == GET_LSS_IMAGE }.parameters(42).contentEquals(longArrayOf(42, 1, 0)))
        assertTrue(detail.single { it.operation == GET_LSS_IMAGE }.parameters(42).contentEquals(longArrayOf(42, 3, 0)))
        assertEquals(GET_LARGE_THUMB, grid.first().operation)
        assertEquals(GET_LSS_IMAGE, detail.first().operation)
    }

    @Test fun partialThumbnailsAreNikonOnlyAndRequireAnAdvertisedCommand() {
        val operations = setOf(GET_LSS_IMAGE, GET_PARTIAL_SPECIFIC_THUMB)
        assertEquals(GET_PARTIAL_SPECIFIC_THUMB, nikonPortableCommands(operations, preferPartial = true).first().operation)
        assertEquals(GET_LSS_IMAGE, nikonPortableCommands(operations, preferPartial = false).first().operation)
        assertTrue(nikonPortableCommands(operations, true, eightMp = true).all { it.size == 4 })
        assertEquals(1, nikonPreviewCommands(false, operations, emptySet()).single { it.operation == GET_PARTIAL_SPECIFIC_THUMB }.size)
        assertTrue(sonyPreviewRequests(42, null, true, emptySet()).none { it.first == GET_PARTIAL_SPECIFIC_THUMB })
        assertTrue(nikonPreviewCommands(true, emptySet(), emptySet()).none { it.operation == GET_PARTIAL_SPECIFIC_THUMB })
    }

    @Test fun successfulTinyImageStillNeedsAnUpgrade() {
        assertFalse(PreviewDimensions(190, 60).sufficient(false))
        assertFalse(PreviewDimensions(190, 60).sufficient(true))
        assertTrue(PreviewDimensions(640, 424).sufficient(false))
        assertFalse(PreviewDimensions(640, 424).sufficient(true))
        assertTrue(PreviewDimensions(1920, 1280).sufficient(true))
        assertTrue(PreviewDimensions(1080, 1620).sufficient(true))
        assertFalse(PreviewDimensions(1920, 60).sufficient(true))
    }

    @Test fun smallerDetailCacheMustNotReplaceLargerGridCache() {
        val tinyDetail = PreviewDimensions(160, 120)
        val largeGrid = PreviewDimensions(640, 424)
        assertTrue(largeGrid.improves(tinyDetail))
        assertFalse(tinyDetail.improves(largeGrid))
        assertFalse(PreviewDimensions(-1, -1).improves(null))
    }

    @Test fun missingPreviewCanFallBackButConnectionAndBusyErrorsCannot() {
        assertTrue(canTryAnotherPreview(0x2010))
        assertTrue(canTryAnotherPreview(0xa00f))
        assertFalse(canTryAnotherPreview(0x2019))
        assertFalse(canTryAnotherPreview(0x2009))
        assertFalse(canTryAnotherPreview(0x2003))
    }
}
