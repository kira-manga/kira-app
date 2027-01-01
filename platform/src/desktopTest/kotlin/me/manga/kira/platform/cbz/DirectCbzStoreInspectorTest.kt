package me.manga.kira.platform.cbz

import kotlinx.coroutines.test.runTest
import me.manga.kira.platform.media.PageImageFormat
import me.manga.kira.platform.media.PageImageMetadata
import me.manga.kira.platform.media.PageMediaInspection
import me.manga.kira.platform.media.PageMediaInspector
import okio.FileSystem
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
        PageMediaInspector { bytes ->
            if (bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte()) {
                PageMediaInspection.Valid(PageImageMetadata(PageImageFormat.PNG, width = 1, height = 1))
            } else {
                PageMediaInspection.Invalid("not png")
            }
        }

    @Test
    fun store_cbz_streams_exact_entry_bytes_without_disk_extraction() =
        runTest {
            val dir = Files.createTempDirectory("kira-store-cbz-").toFile()
            try {
                val cbz = dir.resolve("chapter.cbz")
                val page1 = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1, 2, 3)
                val page2 = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 4, 5, 6, 7)
                ZipOutputStream(FileOutputStream(cbz)).use { zip ->
                    writeStoreEntry(zip, "002.png", page2)
                    writeStoreEntry(zip, "001.png", page1)
                }

                val path = cbz.absolutePath.toPath()
                val refs =
                    assertNotNull(
                        DirectCbzStoreInspector.inspectStorePages(FileSystem.SYSTEM, path, acceptingInspector),
                    )
                assertEquals(listOf("001.png", "002.png"), refs.map { it.entryName })
                assertEquals("image/png", refs[0].mimeType)

                // Verify URI round-trip and direct BoundedFileHandleSliceSource read.
                val parsed = assertNotNull(CbzPageRef.parseUri(refs[0].toUri()))
                assertEquals(refs[0], parsed)
                val handle = FileSystem.SYSTEM.openReadOnly(parsed.cbzPath.toPath())
                val streamed =
                    BoundedFileHandleSliceSource(handle, parsed.offset, parsed.size).buffer().use { it.readByteArray() }
                assertContentEquals(page1, streamed)
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun deflate_cbz_returns_null_so_caller_falls_back_to_extraction() =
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
        val crc = CRC32().apply { update(bytes) }
        val entry =
            ZipEntry(name).apply {
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                compressedSize = bytes.size.toLong()
                this.crc = crc.value
            }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }
}
