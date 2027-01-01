package me.manga.kira.platform.cbz

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.manga.kira.platform.media.PageBytePolicy
import me.manga.kira.platform.media.PageImageFormat
import me.manga.kira.platform.media.PageMediaInspector
import me.manga.kira.platform.media.isPageImageName
import me.manga.kira.platform.media.requireValid
import okio.Buffer
import okio.FileHandle
import okio.FileSystem
import okio.Path
import okio.Source
import okio.Timeout
import okio.use

/**
 * Direct byte-range reference to an uncompressed (STORE) image entry inside a CBZ archive.
 *
 * Allows Coil to stream pages directly from the `.cbz` file via [FileHandle.source] without
 * extracting every page to `cacheDir/cbz_extract/`.
 */
data class CbzPageRef(
    val cbzPath: String,
    val entryName: String,
    val offset: Long,
    val size: Long,
    val mimeType: String? = null,
) {
    init {
        require(cbzPath.isNotBlank())
        require(entryName.isNotBlank())
        require(offset >= 0L)
        require(size > 0L)
    }

    /** Encodes this reference into a `cbz://` URI string for transport through `Page.url`. */
    fun toUri(): String {
        val params =
            buildList {
                add("path=${percentEncode(cbzPath)}")
                add("entry=${percentEncode(entryName)}")
                add("offset=$offset")
                add("size=$size")
                mimeType?.takeIf { it.isNotBlank() }?.let { add("mime=${percentEncode(it)}") }
            }
        return "$URI_SCHEME?${params.joinToString("&")}"
    }

    companion object {
        const val URI_SCHEME = "cbz://page"
        private const val HEX_DIGITS = "0123456789ABCDEF"
        private const val HEX_RADIX = 16
        private const val PERCENT_SEQ_LEN = 3

        fun isCbzPageUri(uri: String): Boolean = uri.startsWith("$URI_SCHEME?")

        @Suppress("ReturnCount")
        fun parseUri(uri: String): CbzPageRef? {
            if (!isCbzPageUri(uri)) return null
            val query = uri.substringAfter('?', "")
            if (query.isEmpty()) return null
            val params =
                query
                    .split('&')
                    .mapNotNull { part ->
                        val idx = part.indexOf('=')
                        if (idx <= 0) {
                            null
                        } else {
                            part.substring(0, idx) to percentDecode(part.substring(idx + 1))
                        }
                    }.toMap()
            val path = params["path"]?.takeIf { it.isNotBlank() } ?: return null
            val entry = params["entry"]?.takeIf { it.isNotBlank() } ?: return null
            val offset = params["offset"]?.toLongOrNull()?.takeIf { it >= 0L } ?: return null
            val size = params["size"]?.toLongOrNull()?.takeIf { it > 0L } ?: return null
            return CbzPageRef(
                cbzPath = path,
                entryName = entry,
                offset = offset,
                size = size,
                mimeType = params["mime"]?.takeIf { it.isNotBlank() },
            )
        }

        private fun percentEncode(input: String): String {
            val sb = StringBuilder(input.length)
            for (byte in input.encodeToByteArray()) {
                val c = byte.toInt() and BYTE_MASK
                val ch = c.toChar()
                val safe = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "-._~"
                if (safe) {
                    sb.append(ch)
                } else {
                    sb.append('%')
                    sb.append(HEX_DIGITS[c shr NIBBLE_SHIFT])
                    sb.append(HEX_DIGITS[c and NIBBLE_MASK])
                }
            }
            return sb.toString()
        }

        private fun percentDecode(input: String): String {
            if ('%' !in input) return input
            val bytes = ArrayList<Byte>(input.length)
            var i = 0
            while (i < input.length) {
                val ch = input[i]
                if (ch == '%' && i + PERCENT_SEQ_LEN <= input.length) {
                    val parsed = input.substring(i + 1, i + PERCENT_SEQ_LEN).toIntOrNull(HEX_RADIX)
                    if (parsed != null) {
                        bytes += parsed.toByte()
                        i += PERCENT_SEQ_LEN
                        continue
                    }
                }
                for (b in ch.toString().encodeToByteArray()) bytes += b
                i++
            }
            return bytes.toByteArray().decodeToString()
        }

        private const val BYTE_MASK = 0xFF
        private const val NIBBLE_SHIFT = 4
        private const val NIBBLE_MASK = 0x0F
    }
}

/**
 * Streams an exact `[offset, offset + size)` slice from an open [FileHandle] and closes the handle
 * when closed. Zero intermediate disk extraction.
 */
class BoundedFileHandleSliceSource(
    private val handle: FileHandle,
    offset: Long,
    size: Long,
) : Source {
    private val delegate: Source = handle.source(offset)
    private var remaining: Long = size

    override fun read(
        sink: Buffer,
        byteCount: Long,
    ): Long {
        require(byteCount >= 0L)
        if (remaining == 0L) return -1L
        val toRead = minOf(byteCount, remaining)
        val read = delegate.read(sink, toRead)
        if (read > 0L) remaining -= read
        return read
    }

    override fun timeout(): Timeout = delegate.timeout()

    override fun close() {
        try {
            delegate.close()
        } finally {
            handle.close()
        }
    }
}

/**
 * Inspects a CBZ ZIP archive directly via Okio [FileHandle] and returns [CbzPageRef] slices when
 * every validated image entry uses ZIP STORE (`method == 0`).
 *
 * Returns `null` when any image entry uses DEFLATE (or ZIP64 / unsupported structure), signaling
 * the caller to fall back cleanly to [CbzReader.extractImages].
 */
internal object DirectCbzStoreInspector {
    private const val EOCD_SIGNATURE = 0x06054b50
    private const val CD_SIGNATURE = 0x02014b50
    private const val LFH_SIGNATURE = 0x04034b50
    private const val EOCD_MIN_SIZE = 22
    private const val MAX_EOCD_SCAN = 65_557L
    private const val CD_FIXED_HEADER_SIZE = 46
    private const val LFH_FIXED_HEADER_SIZE = 30
    private const val ZIP64_U16_SENTINEL = 0xFFFF
    private const val ZIP64_U32_SENTINEL = 0xFFFFFFFFL
    private const val METHOD_STORE = 0
    private const val EOCD_ENTRIES_OFFSET = 10
    private const val EOCD_CD_SIZE_OFFSET = 12
    private const val EOCD_CD_OFFSET = 16
    private const val CD_METHOD_OFFSET = 10
    private const val CD_COMP_SIZE_OFFSET = 20
    private const val CD_UNCOMP_SIZE_OFFSET = 24
    private const val CD_NAME_LEN_OFFSET = 28
    private const val CD_EXTRA_LEN_OFFSET = 30
    private const val CD_COMMENT_LEN_OFFSET = 32
    private const val CD_LFH_OFFSET = 42
    private const val LFH_NAME_LEN_OFFSET = 26
    private const val LFH_EXTRA_LEN_OFFSET = 28
    private const val MAX_CD_BYTES = 16 * 1024 * 1024

    suspend fun inspectStorePages(
        system: FileSystem,
        archive: Path,
        inspector: PageMediaInspector,
        bytePolicy: PageBytePolicy = PageBytePolicy(),
    ): List<CbzPageRef>? {
        if (!system.exists(archive)) return null
        return system.openReadOnly(archive).use { handle ->
            val fileSize = handle.size()
            val eocd = findEocd(handle, fileSize) ?: return@use null
            val rawEntries = readCentralDirectory(handle, eocd, fileSize) ?: return@use null
            buildValidatedRefs(handle, archive, fileSize, rawEntries, inspector, bytePolicy)
        }
    }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun buildValidatedRefs(
        handle: FileHandle,
        archive: Path,
        fileSize: Long,
        rawEntries: List<CentralEntry>,
        inspector: PageMediaInspector,
        bytePolicy: PageBytePolicy,
    ): List<CbzPageRef>? {
        val imageEntries =
            rawEntries
                .filter { !it.name.endsWith("/") && isPageImageName(it.name.substringAfterLast('/')) }
                .sortedBy { "/${it.name.trimStart('/')}" }
        if (imageEntries.isEmpty()) return null
        val refs = ArrayList<CbzPageRef>(imageEntries.size)
        for (entry in imageEntries) {
            currentCoroutineContext().ensureActive()
            val ref = validateAndResolveEntry(handle, archive, fileSize, entry, inspector, bytePolicy) ?: return null
            refs += ref
        }
        return refs
    }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun validateAndResolveEntry(
        handle: FileHandle,
        archive: Path,
        fileSize: Long,
        entry: CentralEntry,
        inspector: PageMediaInspector,
        bytePolicy: PageBytePolicy,
    ): CbzPageRef? {
        if (entry.method != METHOD_STORE || entry.compressedSize != entry.uncompressedSize) return null
        if (entry.uncompressedSize <= 0L || entry.uncompressedSize > bytePolicy.maxEncodedBytes) return null
        val dataOffset = resolveLocalDataOffset(handle, entry.localHeaderOffset, fileSize) ?: return null
        if (dataOffset > fileSize - entry.uncompressedSize) return null
        val bytes = ByteArray(entry.uncompressedSize.toInt())
        if (!readExact(handle, dataOffset, bytes)) return null
        val metadata = inspector.inspect(bytes).requireValid()
        currentCoroutineContext().ensureActive()
        return CbzPageRef(
            cbzPath = archive.toString(),
            entryName = entry.name,
            offset = dataOffset,
            size = entry.uncompressedSize,
            mimeType = metadata.format.toMimeType(),
        )
    }

    @Suppress("ReturnCount")
    private fun findEocd(
        handle: FileHandle,
        fileSize: Long,
    ): Eocd? {
        if (fileSize < EOCD_MIN_SIZE) return null
        val scanLen = minOf(fileSize, MAX_EOCD_SCAN).toInt()
        val tailStart = fileSize - scanLen
        val tail = ByteArray(scanLen)
        if (!readExact(handle, tailStart, tail)) return null
        var pos = scanLen - EOCD_MIN_SIZE
        while (pos >= 0) {
            if (readIntLe(tail, pos) == EOCD_SIGNATURE) {
                val entryCount = readUShortLe(tail, pos + EOCD_ENTRIES_OFFSET)
                val cdSize = readUIntLe(tail, pos + EOCD_CD_SIZE_OFFSET)
                val cdOffset = readUIntLe(tail, pos + EOCD_CD_OFFSET)
                val valid =
                    entryCount != ZIP64_U16_SENTINEL &&
                        cdSize != ZIP64_U32_SENTINEL &&
                        cdOffset != ZIP64_U32_SENTINEL &&
                        cdSize <= MAX_CD_BYTES &&
                        cdOffset + cdSize <= tailStart + pos
                return if (valid) Eocd(entryCount, cdOffset, cdSize.toInt()) else null
            }
            pos--
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun readCentralDirectory(
        handle: FileHandle,
        eocd: Eocd,
        fileSize: Long,
    ): List<CentralEntry>? {
        if (eocd.cdOffset + eocd.cdSize > fileSize) return null
        val cdBytes = ByteArray(eocd.cdSize)
        if (!readExact(handle, eocd.cdOffset, cdBytes)) return null
        val result = ArrayList<CentralEntry>(eocd.entryCount)
        var cursor = 0
        repeat(eocd.entryCount) {
            if (cursor + CD_FIXED_HEADER_SIZE > cdBytes.size) return null
            if (readIntLe(cdBytes, cursor) != CD_SIGNATURE) return null
            val method = readUShortLe(cdBytes, cursor + CD_METHOD_OFFSET)
            val compSize = readUIntLe(cdBytes, cursor + CD_COMP_SIZE_OFFSET)
            val uncompSize = readUIntLe(cdBytes, cursor + CD_UNCOMP_SIZE_OFFSET)
            val nameLen = readUShortLe(cdBytes, cursor + CD_NAME_LEN_OFFSET)
            val extraLen = readUShortLe(cdBytes, cursor + CD_EXTRA_LEN_OFFSET)
            val commentLen = readUShortLe(cdBytes, cursor + CD_COMMENT_LEN_OFFSET)
            val lfhOffset = readUIntLe(cdBytes, cursor + CD_LFH_OFFSET)
            val nameStart = cursor + CD_FIXED_HEADER_SIZE
            val nextCursor = nameStart + nameLen + extraLen + commentLen
            if (nextCursor > cdBytes.size) return null
            val name = cdBytes.decodeToString(nameStart, nameStart + nameLen)
            result += CentralEntry(name, method, compSize, uncompSize, lfhOffset)
            cursor = nextCursor
        }
        return result
    }

    @Suppress("ReturnCount")
    private fun resolveLocalDataOffset(
        handle: FileHandle,
        localHeaderOffset: Long,
        fileSize: Long,
    ): Long? {
        if (localHeaderOffset < 0L || localHeaderOffset + LFH_FIXED_HEADER_SIZE > fileSize) return null
        val header = ByteArray(LFH_FIXED_HEADER_SIZE)
        if (!readExact(handle, localHeaderOffset, header)) return null
        if (readIntLe(header, 0) != LFH_SIGNATURE) return null
        val nameLen = readUShortLe(header, LFH_NAME_LEN_OFFSET)
        val extraLen = readUShortLe(header, LFH_EXTRA_LEN_OFFSET)
        val dataOffset = localHeaderOffset + LFH_FIXED_HEADER_SIZE + nameLen + extraLen
        return dataOffset.takeIf { it <= fileSize }
    }

    private fun readExact(
        handle: FileHandle,
        offset: Long,
        dest: ByteArray,
    ): Boolean {
        var total = 0
        while (total < dest.size) {
            val count = handle.read(offset + total, dest, total, dest.size - total)
            if (count <= 0) return false
            total += count
        }
        return true
    }

    private data class Eocd(
        val entryCount: Int,
        val cdOffset: Long,
        val cdSize: Int,
    )

    private data class CentralEntry(
        val name: String,
        val method: Int,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
    )
}

private const val ZIP_BYTE_OFFSET_3 = 3
private const val ZIP_BYTE_MASK = 0xFF
private const val ZIP_SHIFT_8 = 8
private const val ZIP_SHIFT_16 = 16
private const val ZIP_SHIFT_24 = 24
private const val ZIP_UINT_MASK = 0xFFFFFFFFL

private fun readUShortLe(
    bytes: ByteArray,
    offset: Int,
): Int = (bytes[offset].toInt() and ZIP_BYTE_MASK) or ((bytes[offset + 1].toInt() and ZIP_BYTE_MASK) shl ZIP_SHIFT_8)

private fun readIntLe(
    bytes: ByteArray,
    offset: Int,
): Int =
    (bytes[offset].toInt() and ZIP_BYTE_MASK) or
        ((bytes[offset + 1].toInt() and ZIP_BYTE_MASK) shl ZIP_SHIFT_8) or
        ((bytes[offset + 2].toInt() and ZIP_BYTE_MASK) shl ZIP_SHIFT_16) or
        ((bytes[offset + ZIP_BYTE_OFFSET_3].toInt() and ZIP_BYTE_MASK) shl ZIP_SHIFT_24)

private fun readUIntLe(
    bytes: ByteArray,
    offset: Int,
): Long = readIntLe(bytes, offset).toLong() and ZIP_UINT_MASK

private fun PageImageFormat.toMimeType(): String =
    when (this) {
        PageImageFormat.JPEG -> "image/jpeg"
        PageImageFormat.PNG -> "image/png"
        PageImageFormat.WEBP -> "image/webp"
        PageImageFormat.GIF -> "image/gif"
        PageImageFormat.BMP -> "image/bmp"
        PageImageFormat.AVIF -> "image/avif"
    }
