@file:Suppress("MagicNumber", "TooManyFunctions")

package me.manga.kira.fixture

/**
 * Pure-Kotlin spec-compliant 8-bit RGB PNG encoder using stored (uncompressed) zlib blocks.
 *
 * Produces valid PNGs with IEEE 802.3 CRC-32 per chunk and Adler-32 over the raw scanlines so
 * Android (Coil/Skia/BitmapFactory), iOS (`ReaderPngValidation` + `ImageIO` + `UIImage`), and
 * Desktop decode them identically with zero external libraries and zero network access.
 */
internal object FixturePngGenerator {
    private const val COVER_WIDTH = 300
    private const val COVER_HEIGHT = 450
    private const val PAGE_WIDTH = 600
    private const val PAGE_HEIGHT = 900
    private const val MAX_DEFLATE_BLOCK = 65_535
    private const val ADLER_MOD = 65_521
    private const val CHANNELS = 3

    private val pngSignature =
        byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
        )

    private val crcTable: IntArray = buildCrcTable()

    private val coverPalettes: List<CoverPalette> =
        listOf(
            CoverPalette(0x1E1B2E, 0xFF5B6E, 0xFFB86C, 0xF8F8F2),
            CoverPalette(0x112238, 0x38BDF8, 0x818CF8, 0xE2E8F0),
            CoverPalette(0x122B24, 0x34D399, 0xFBBF24, 0xECFDF5),
            CoverPalette(0x28162E, 0xC084FC, 0xFB7185, 0xFAF5FF),
            CoverPalette(0x2B1E12, 0xF59E0B, 0xEF4444, 0xFFFBEB),
            CoverPalette(0x2B1422, 0xF43F5E, 0xFB923C, 0xFFF1F2),
        )

    private val pageAccents: List<Int> =
        listOf(
            0xFF5B6E,
            0x3B82F6,
            0x10B981,
        )

    fun generateCoverPng(index: Int): ByteArray {
        val palette = coverPalettes[index.mod(coverPalettes.size)]
        val raw =
            buildRawScanlines(COVER_WIDTH, COVER_HEIGHT) { x, y ->
                coverPixel(x, y, palette, index)
            }
        return encodeRgbPng(COVER_WIDTH, COVER_HEIGHT, raw)
    }

    fun generatePagePng(pageNumber: Int): ByteArray {
        val accent = pageAccents[(pageNumber - 1).mod(pageAccents.size)]
        val raw =
            buildRawScanlines(PAGE_WIDTH, PAGE_HEIGHT) { x, y ->
                pagePixel(x, y, accent, pageNumber)
            }
        return encodeRgbPng(PAGE_WIDTH, PAGE_HEIGHT, raw)
    }

    private fun coverPixel(
        x: Int,
        y: Int,
        palette: CoverPalette,
        index: Int,
    ): Int {
        val border = 12
        val inOuterFrame = x < border || x >= COVER_WIDTH - border || y < border || y >= COVER_HEIGHT - border
        val inTopBand = y in 28..88 && x in 24..(COVER_WIDTH - 24)
        val inBottomBand = y in (COVER_HEIGHT - 96)..(COVER_HEIGHT - 28) && x in 24..(COVER_WIDTH - 24)
        val dx = x - COVER_WIDTH / 2
        val dy = y - COVER_HEIGHT / 2
        val stripeOffset = index * 17
        val inEmblem = dx * dx + dy * dy <= 52 * 52
        val inDiagonal = ((x + y + stripeOffset) / 28) % 2 == 0 && y in 110..330
        return when {
            inOuterFrame -> palette.accent
            inTopBand -> palette.highlight
            inBottomBand -> palette.textBand
            inEmblem -> palette.accent
            inDiagonal -> palette.secondary
            else -> palette.background
        }
    }

    private fun pagePixel(
        x: Int,
        y: Int,
        accent: Int,
        pageNumber: Int,
    ): Int {
        val paper = 0xF7F5F0
        val ink = 0x1A1D24
        val panelBg = 0xFFFFFF
        val subtle = 0xE5E7EB
        val outerMargin = 24
        val frameWidth = 6
        val inPanelOne = inPanelRect(x, y, outerMargin, 36, PAGE_WIDTH - outerMargin, 280)
        val inPanelTwo = inPanelRect(x, y, outerMargin, 304, PAGE_WIDTH - outerMargin, 588)
        val inPanelThree = inPanelRect(x, y, outerMargin, 612, PAGE_WIDTH - outerMargin, 864)
        val panelHit =
            when {
                inPanelOne ->
                    panelFill(x, y, outerMargin, 36, PAGE_WIDTH - outerMargin, 280, frameWidth, accent, panelBg, ink)
                inPanelTwo ->
                    panelFill(x, y, outerMargin, 304, PAGE_WIDTH - outerMargin, 588, frameWidth, subtle, panelBg, ink)
                inPanelThree ->
                    panelFill(x, y, outerMargin, 612, PAGE_WIDTH - outerMargin, 864, frameWidth, accent, panelBg, ink)
                else -> paper
            }
        val markerStart = PAGE_WIDTH - 120
        val inPageMarker = y in 54..90 && x in markerStart..(markerStart + pageNumber * 26)
        return if (inPageMarker) ink else panelHit
    }

    private fun inPanelRect(
        x: Int,
        y: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ): Boolean = x in left..right && y in top..bottom

    @Suppress("LongParameterList")
    private fun panelFill(
        x: Int,
        y: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        stroke: Int,
        bandColor: Int,
        panelBg: Int,
        ink: Int,
    ): Int {
        val onBorder = x < left + stroke || x > right - stroke || y < top + stroke || y > bottom - stroke
        if (onBorder) return ink
        val midY = (top + bottom) / 2
        return if (y in (midY - 26)..(midY + 26)) bandColor else panelBg
    }

    private inline fun buildRawScanlines(
        width: Int,
        height: Int,
        pixelAt: (x: Int, y: Int) -> Int,
    ): ByteArray {
        val rowStride = 1 + width * CHANNELS
        val raw = ByteArray(height * rowStride)
        var offset = 0
        for (y in 0 until height) {
            raw[offset++] = 0
            for (x in 0 until width) {
                val rgb = pixelAt(x, y)
                raw[offset++] = ((rgb ushr 16) and 0xFF).toByte()
                raw[offset++] = ((rgb ushr 8) and 0xFF).toByte()
                raw[offset++] = (rgb and 0xFF).toByte()
            }
        }
        return raw
    }

    private fun encodeRgbPng(
        width: Int,
        height: Int,
        rawScanlines: ByteArray,
    ): ByteArray {
        val ihdr = buildIhdrData(width, height)
        val idat = wrapStoredZlib(rawScanlines)
        val ihdrChunk = buildChunk("IHDR", ihdr)
        val idatChunk = buildChunk("IDAT", idat)
        val iendChunk = buildChunk("IEND", ByteArray(0))
        val out = ByteArray(pngSignature.size + ihdrChunk.size + idatChunk.size + iendChunk.size)
        var pos = 0
        pngSignature.copyInto(out, pos)
        pos += pngSignature.size
        ihdrChunk.copyInto(out, pos)
        pos += ihdrChunk.size
        idatChunk.copyInto(out, pos)
        pos += idatChunk.size
        iendChunk.copyInto(out, pos)
        return out
    }

    private fun buildIhdrData(
        width: Int,
        height: Int,
    ): ByteArray {
        val data = ByteArray(13)
        writeIntBe(data, 0, width)
        writeIntBe(data, 4, height)
        data[8] = 8
        data[9] = 2
        data[10] = 0
        data[11] = 0
        data[12] = 0
        return data
    }

    private fun wrapStoredZlib(raw: ByteArray): ByteArray {
        val blockCount = ((raw.size + MAX_DEFLATE_BLOCK - 1) / MAX_DEFLATE_BLOCK).coerceAtLeast(1)
        val out = ByteArray(2 + raw.size + blockCount * 5 + 4)
        var pos = 0
        out[pos++] = 0x78
        out[pos++] = 0x01
        var src = 0
        while (src < raw.size || (raw.isEmpty() && pos == 2)) {
            val len = (raw.size - src).coerceAtMost(MAX_DEFLATE_BLOCK)
            val isFinal = src + len >= raw.size
            out[pos++] = if (isFinal) 0x01 else 0x00
            out[pos++] = (len and 0xFF).toByte()
            out[pos++] = ((len ushr 8) and 0xFF).toByte()
            val nlen = len.inv() and 0xFFFF
            out[pos++] = (nlen and 0xFF).toByte()
            out[pos++] = ((nlen ushr 8) and 0xFF).toByte()
            if (len > 0) {
                raw.copyInto(out, pos, src, src + len)
                pos += len
                src += len
            }
            if (isFinal) break
        }
        writeIntBe(out, pos, adler32(raw))
        return out
    }

    private fun buildChunk(
        type: String,
        data: ByteArray,
    ): ByteArray {
        val typeBytes = type.encodeToByteArray()
        val chunk = ByteArray(12 + data.size)
        writeIntBe(chunk, 0, data.size)
        typeBytes.copyInto(chunk, 4)
        data.copyInto(chunk, 8)
        val crc = crc32(chunk, offset = 4, length = 4 + data.size)
        writeIntBe(chunk, 8 + data.size, crc)
        return chunk
    }

    private fun adler32(bytes: ByteArray): Int {
        var s1 = 1
        var s2 = 0
        for (b in bytes) {
            s1 = (s1 + (b.toInt() and 0xFF)) % ADLER_MOD
            s2 = (s2 + s1) % ADLER_MOD
        }
        return (s2 shl 16) or s1
    }

    private fun crc32(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        var crc = 0xFFFFFFFF.toInt()
        for (i in offset until offset + length) {
            val idx = (crc xor (bytes[i].toInt() and 0xFF)) and 0xFF
            crc = (crc ushr 8) xor crcTable[idx]
        }
        return crc xor 0xFFFFFFFF.toInt()
    }

    private fun buildCrcTable(): IntArray =
        IntArray(256) { n ->
            var c = n
            repeat(8) {
                c = if ((c and 1) != 0) (c ushr 1) xor 0xEDB88320.toInt() else (c ushr 1)
            }
            c
        }

    private fun writeIntBe(
        target: ByteArray,
        offset: Int,
        value: Int,
    ) {
        target[offset] = ((value ushr 24) and 0xFF).toByte()
        target[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 3] = (value and 0xFF).toByte()
    }

    private data class CoverPalette(
        val background: Int,
        val accent: Int,
        val secondary: Int,
        val textBand: Int,
    ) {
        val highlight: Int = accent
    }
}
