@file:Suppress("MagicNumber")

package me.manga.kira.platform.cbz

import kotlinx.coroutines.test.runTest
import me.manga.kira.platform.media.PageImageFormat
import me.manga.kira.platform.media.PageImageMetadata
import me.manga.kira.platform.media.PageInspection
import me.manga.kira.platform.media.PageInvalidReason
import me.manga.kira.platform.media.PageMediaInspector
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DirectCbzStoreInspectorTest {
    private val acceptingInspector =
        object : PageMediaInspector {
            override fun inspect(encoded: ByteArray): PageInspection =
                if (encoded.size >= 4 && encoded[0] == 0x89.toByte() && encoded[1] == 'P'.code.toByte()) {
                    PageInspection.Valid(PageImageMetadata(PageImageFormat.PNG, width = 1, height = 1))
                } else {
                    PageInspection.Invalid(PageInvalidReason.UNSUPPORTED_FORMAT)
                }

            override fun inspect(path: Path): PageInspection = inspect(FileSystem.SYSTEM.read(path) { readByteArray() })
        }

    @Test
    fun storeCbzStreamsExactEntryBytesWithoutDiskExtraction() =
        runTest {
            val dir = Files.createTempDirectory("kira-store-cbz-").toFile()
            try {
                val cbz = dir.resolve("chapter.cbz")
                val page1 = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1, 2, 3)
                val page2 =
                    byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 4, 5, 6, 7)
                ZipOutputStream(FileOutputStream(cbz)).use { zip ->
                    writeStoreEntry(zip, "002.png", page2)
                    writeStoreEntry(zip, "001.png", page1)
                }

                val path = cbz.absolutePath.toPath()
                val refs =
                    assertNotNull(
                        DirectCbzStoreInspector.inspectStorePages(FileSystem.SYSTEM, path, acceptingInspector),
                        "DirectCbzStoreInspector.inspectStorePages returned null for valid STORE CBZ",
                    )
                assertEquals(listOf("001.png", "002.png"), refs.map { it.entryName }, "entry order mismatch")
                assertEquals("image/png", refs[0].mimeType, "mimeType mismatch")

                val uri = refs[0].toUri()
                val parsed = assertNotNull(CbzPageRef.parseUri(uri), "parseUri returned null for $uri")
                assertEquals(refs[0], parsed, "parsed CbzPageRef mismatch")
                val handle = FileSystem.SYSTEM.openReadOnly(parsed.cbzPath.toPath())
                val streamed =
                    BoundedFileHandleSliceSource(handle, parsed.offset, parsed.size).buffer().use { it.readByteArray() }
                assertContentEquals(page1, streamed, "streamed slice bytes mismatch")
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun deflateCbzReturnsNullSoCallerFallsBackToExtraction() =
        runTest {
            val dir = Files.createTempDirectory("kira-deflate-cbz-").toFile()
            try {
                val cbz = dir.resolve("legacy.cbz")
                val page = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 9, 8, 7)
                ZipOutputStream(FileOutputStream(cbz)).use { zip ->
                    val entry = ZipEntry("001.png").apply { method = ZipEntry.DEFLATED }
                    zip.putNextEntry(entry)
                    zip.write(page)
                    zip.closeEntry()
                }
                val refs =
                    DirectCbzStoreInspector.inspectStorePages(
                        FileSystem.SYSTEM,
                        cbz.absolutePath.toPath(),
                        acceptingInspector,
                    )
                assertNull(refs)
            } finally {
                dir.deleteRecursively()
            }
        }

    private fun writeStoreEntry(
        zip: ZipOutputStream,
        name: String,
        bytes: ByteArray,
    ) {
        val crcValue = CRC32().apply { update(bytes) }.value
        val entry =
            ZipEntry(name).apply {
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                compressedSize = bytes.size.toLong()
                crc = crcValue
            }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }
}
