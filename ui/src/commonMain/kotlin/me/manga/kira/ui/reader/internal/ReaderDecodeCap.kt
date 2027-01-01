package me.manga.kira.ui.reader.internal

import coil3.size.Dimension
import coil3.size.Size

/**
 * Decode-width and tall-strip pixel-dimension budget for reader pages.
 *
 * The reader lifts Coil's 4096×4096 `maxBitmapSize` so tall webtoon strips don't collapse to a
 * blurry narrow bitmap, while enforcing BOTH:
 * - width capped at `windowWidthPx × READER_DECODE_WIDTH_HEADROOM` (bounded by [READER_DECODE_MAX_PIXEL_DIMENSION]),
 * - height capped at [READER_DECODE_MAX_PIXEL_DIMENSION] (12,000 px, matching iOS
 *   `ReaderImageDecode.maxPixelDimension`), preventing 100–200 MB single-bitmap OOMs on
 *   Android/Skia for extreme webtoon strips.
 */
internal const val READER_DECODE_WIDTH_HEADROOM: Float = 2.5f

/** Maximum pixel edge on either axis, matching iOS `ReaderImageDecode.maxPixelDimension`. */
internal const val READER_DECODE_MAX_PIXEL_DIMENSION: Int = 12_000

/**
 * The decode-width cap in pixels for the given window width (clamped to
 * [READER_DECODE_MAX_PIXEL_DIMENSION]), or null when the window size is not yet known.
 */
internal fun readerDecodeMaxWidthPx(windowWidthPx: Int): Int? =
    windowWidthPx
        .takeIf { it > 0 }
        ?.let { minOf((it * READER_DECODE_WIDTH_HEADROOM).toInt(), READER_DECODE_MAX_PIXEL_DIMENSION) }

/**
 * Coil `maxBitmapSize` constraint combining the window-width headroom cap with the 12,000 px
 * tall-strip ceiling.
 */
internal fun readerDecodeMaxBitmapSize(windowWidthPx: Int): Size {
    val maxWidth = readerDecodeMaxWidthPx(windowWidthPx)
    val maxHeight = Dimension.Pixels(READER_DECODE_MAX_PIXEL_DIMENSION)
    return if (maxWidth != null) {
        Size(Dimension.Pixels(maxWidth), maxHeight)
    } else {
        Size(Dimension.Undefined, maxHeight)
    }
}
