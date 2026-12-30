package org.prooftray.app.domain

import kotlin.math.ceil
import kotlin.math.floor

internal const val DETAIL_ZOOM = 3f
internal const val MAX_PHOTO_ZOOM = 16f

/** Fractions of the viewport measured from its centre, shared when comparing several images. */
internal data class PreviewTransform(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f) {
    fun zoomed(zoom: Float, focusX: Float, focusY: Float, panX: Float = 0f, panY: Float = 0f): PreviewTransform {
        if (!zoom.isFinite() || zoom <= 0f || !focusX.isFinite() || !focusY.isFinite() || !panX.isFinite() || !panY.isFinite()) return this
        val next = (scale * zoom).coerceIn(1f, MAX_PHOTO_ZOOM)
        val ratio = next / scale
        val limit = (next - 1f) / 2f
        return PreviewTransform(next, (focusX + (x - focusX) * ratio + panX).coerceIn(-limit, limit),
            (focusY + (y - focusY) * ratio + panY).coerceIn(-limit, limit))
    }

    fun inspect(previouslyActive: Boolean): Boolean = scale >= if (previouslyActive) 2.5f else DETAIL_ZOOM
}

internal data class PixelArea(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top

    fun contains(other: PixelArea) = left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom

    /** Inverse EXIF transform of a half-open display rectangle, before decoding any pixels. */
    fun encoded(size: PreviewDimensions, orientation: Int): PixelArea {
        val w = size.width
        val h = size.height
        return when (orientation) {
            2 -> PixelArea(w - right, top, w - left, bottom)
            3 -> PixelArea(w - right, h - bottom, w - left, h - top)
            4 -> PixelArea(left, h - bottom, right, h - top)
            5 -> PixelArea(top, left, bottom, right)
            6 -> PixelArea(top, h - right, bottom, h - left)
            7 -> PixelArea(w - bottom, h - right, w - top, h - left)
            8 -> PixelArea(w - bottom, left, w - top, right)
            else -> this
        }
    }
}

internal data class DetailWindow(val area: PixelArea, val sample: Int)
internal data class PhotoFrame(val left: Float, val top: Float, val ratio: Float, val size: PreviewDimensions) {
    val right get() = left + size.width * ratio
    val bottom get() = top + size.height * ratio
}

/** The quick preview and the native-resolution crop use exactly the same fitted image bounds. */
internal data class DetailViewport(val width: Int, val height: Int, val transform: PreviewTransform) {
    fun constrained(image: PreviewDimensions): PreviewTransform {
        if (width <= 0 || height <= 0 || !image.valid) return transform
        val ratio = minOf(width.toFloat() / image.width, height.toFloat() / image.height) * transform.scale
        val dx = ((image.width * ratio / width - 1f) * 0.5f).coerceAtLeast(0f)
        val dy = ((image.height * ratio / height - 1f) * 0.5f).coerceAtLeast(0f)
        return transform.copy(x = transform.x.coerceIn(-dx, dx), y = transform.y.coerceIn(-dy, dy))
    }

    fun frame(image: PreviewDimensions): PhotoFrame {
        val bounded = constrained(image)
        val ratio = minOf(width.toFloat() / image.width, height.toFloat() / image.height) * bounded.scale
        return PhotoFrame((width - image.width * ratio) / 2 + bounded.x * width,
            (height - image.height * ratio) / 2 + bounded.y * height, ratio, image)
    }

    fun visible(frame: PhotoFrame): PixelArea = PixelArea(
        floor(-frame.left / frame.ratio).toInt().coerceIn(0, frame.size.width - 1),
        floor(-frame.top / frame.ratio).toInt().coerceIn(0, frame.size.height - 1),
        ceil((width - frame.left) / frame.ratio).toInt().coerceIn(1, frame.size.width),
        ceil((height - frame.top) / frame.ratio).toInt().coerceIn(1, frame.size.height)
    )

    /** Decode some extra image around the viewport to absorb small drags. Always bound output even on tablets. */
    fun window(frame: PhotoFrame, budget: Long): DetailWindow {
        require(width > 0 && height > 0 && budget > 0)
        val seen = visible(frame)
        fun pixels(area: PixelArea, sample: Int) =
            ((area.width + sample - 1L) / sample) * ((area.height + sample - 1L) / sample)
        var sample = 1
        while (sample < 65536 && (sample * 2 * frame.ratio <= 1f || pixels(seen, sample) > budget)) sample *= 2
        // Sacrifice overscan before sacrificing detail in the visible part of the photo.
        var dx = seen.width / 8
        var dy = seen.height / 8
        var area = seen
        while (dx > 0 || dy > 0) {
            val padded = PixelArea(maxOf(0, seen.left - dx), maxOf(0, seen.top - dy),
                minOf(frame.size.width, seen.right + dx), minOf(frame.size.height, seen.bottom + dy))
            if (pixels(padded, sample) <= budget) {
                area = padded
                break
            }
            dx /= 2
            dy /= 2
        }
        return DetailWindow(area, sample)
    }
}
