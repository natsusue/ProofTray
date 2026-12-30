package org.prooftray.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailViewportTest {
    @Test fun ordinaryDoubleTapDoesNotStartALargeTransfer() {
        val doubleTap = PreviewTransform().zoomed(2.5f, 0f, 0f)
        assertFalse(doubleTap.inspect(false))
        assertEquals(doubleTap, doubleTap.zoomed(Float.NaN, 0f, 0f))
        assertTrue(doubleTap.zoomed(1.2f, 0f, 0f).inspect(false))
        assertTrue(doubleTap.inspect(true))
        assertFalse(PreviewTransform(2.4f).inspect(true))
        assertEquals(16f, doubleTap.zoomed(8f, 0f, 0f).scale, 0f)
    }

    @Test fun letterboxingCannotPanTheImageOffScreen() {
        val image = PreviewDimensions(8000, 4000)
        val view = DetailViewport(1000, 2000, PreviewTransform(3f, -1f, 1f))
        val frame = view.frame(image)
        assertEquals(250f, frame.top, 0.01f)
        assertEquals(1000f, frame.right, 0.01f)
        assertEquals(PixelArea(5333, 0, 8000, 4000), view.visible(frame))
    }

    @Test fun rotatedAndMirroredCropsUseOriginalPixelCoordinates() {
        val raw = PreviewDimensions(6000, 4000)
        val crop = PixelArea(100, 200, 500, 800)
        assertEquals(crop, crop.encoded(raw, 1))
        assertEquals(PixelArea(5500, 200, 5900, 800), crop.encoded(raw, 2))
        assertEquals(PixelArea(5500, 3200, 5900, 3800), crop.encoded(raw, 3))
        assertEquals(PixelArea(100, 3200, 500, 3800), crop.encoded(raw, 4))
        assertEquals(PixelArea(200, 100, 800, 500), crop.encoded(raw, 5))
        assertEquals(PixelArea(200, 3500, 800, 3900), crop.encoded(raw, 6))
        assertEquals(PixelArea(5200, 3500, 5800, 3900), crop.encoded(raw, 7))
        assertEquals(PixelArea(5200, 100, 5800, 500), crop.encoded(raw, 8))
    }

    @Test fun highZoomGetsNativeSamplesAndTheFirstCropCoversASmallDrag() {
        val image = PreviewDimensions(12000, 8000)
        val high = DetailViewport(1000, 1000, PreviewTransform(12f))
        val window = high.window(high.frame(image), 2_000_000L)
        assertEquals(1, window.sample)
        val tight = high.window(high.frame(image), 1_000_000L)
        assertEquals(1, tight.sample)
        assertEquals(high.visible(high.frame(image)), tight.area)
        val moved = high.copy(transform = high.transform.copy(x = 0.06f))
        assertTrue(window.area.contains(moved.visible(moved.frame(image))))
        val wide = high.copy(transform = PreviewTransform(3f))
        val limited = wide.window(wide.frame(image), 1_000_000L)
        assertTrue(limited.area.contains(wide.visible(wide.frame(image))))
        assertTrue(limited.area.width.toLong() * limited.area.height / limited.sample / limited.sample <= 1_000_000L)
    }
}
