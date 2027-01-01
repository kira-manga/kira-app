package me.manga.kira.ui.reader.internal

import coil3.size.Dimension
import coil3.size.Size
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Verifies the reader's decode-width budget (window width × zoom headroom) and the 12,000 px
 * tall-strip maximum pixel dimension ceiling matching iOS `ReaderImageDecode.maxPixelDimension`.
 */
class ReaderDecodeCapTest {
    @Test
    fun capIsWindowWidthTimesZoomHeadroom() {
        assertEquals(
            (PHONE_PORTRAIT_WIDTH_PX * READER_DECODE_WIDTH_HEADROOM).toInt(),
            readerDecodeMaxWidthPx(PHONE_PORTRAIT_WIDTH_PX),
        )
        assertEquals(
            (PHONE_PRO_WIDTH_PX * READER_DECODE_WIDTH_HEADROOM).toInt(),
            readerDecodeMaxWidthPx(PHONE_PRO_WIDTH_PX),
        )
    }

    @Test
    fun unknownWindowSizeYieldsNoWidthCapButStillCapsTallStripHeightAt12000() {
        assertNull(readerDecodeMaxWidthPx(0))
        assertNull(readerDecodeMaxWidthPx(-1))
        assertEquals(
            Size(Dimension.Undefined, Dimension.Pixels(READER_DECODE_MAX_PIXEL_DIMENSION)),
            readerDecodeMaxBitmapSize(0),
        )
    }

    @Test
    fun maxBitmapSizeEnforces12000PixelCeilingOnTallStripsAndUltraWideScreens() {
        assertEquals(MAX_STRIP_PX, READER_DECODE_MAX_PIXEL_DIMENSION)
        assertEquals(
            Size(
                Dimension.Pixels((PHONE_PORTRAIT_WIDTH_PX * READER_DECODE_WIDTH_HEADROOM).toInt()),
                Dimension.Pixels(MAX_STRIP_PX),
            ),
            readerDecodeMaxBitmapSize(PHONE_PORTRAIT_WIDTH_PX),
        )
        assertEquals(MAX_STRIP_PX, readerDecodeMaxWidthPx(ULTRA_WIDE_WIDTH_PX))
        assertEquals(
            Size(Dimension.Pixels(MAX_STRIP_PX), Dimension.Pixels(MAX_STRIP_PX)),
            readerDecodeMaxBitmapSize(ULTRA_WIDE_WIDTH_PX),
        )
    }

    private companion object {
        const val PHONE_PORTRAIT_WIDTH_PX = 1080
        const val PHONE_PRO_WIDTH_PX = 1170
        const val ULTRA_WIDE_WIDTH_PX = 8000
        const val MAX_STRIP_PX = 12_000
    }
}
