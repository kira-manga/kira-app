@file:Suppress("MagicNumber")

package me.manga.kira.presentation.common.componants.images

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.Uri
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.toUri
import kotlinx.coroutines.test.runTest
import me.manga.kira.platform.cbz.DirectCbzStoreInspector
import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.platform.media.PageImageFormat
import me.manga.kira.platform.media.PageImageMetadata
import me.manga.kira.platform.media.PageInspection
import me.manga.kira.platform.media.PageInvalidReason
import me.manga.kira.platform.media.PageMediaInspector
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Verifies direct STORE CBZ Coil Fetcher streams exact bytes without extracting to `cbz_extract/`. */
class CbzPageFetcherTest {
    private val headerInspector =
        object : PageMediaInspector {
            override fun inspect(encoded: ByteArray): PageInspection =
                when {
                    encoded.size >= 4 && encoded[0] == 0x89.toByte() && encoded[1] == 0x50.toByte() ->
                        PageInspection.Valid(PageImageMetadata(PageImageFormat.PNG, width = 1, height = 1))
                    encoded.size >= 3 && encoded[0] == 0xFF.toByte() && encoded[1] == 0xD8.toByte() ->
                        PageInspection.Valid(PageImageMetadata(PageImageFormat.JPEG, width = 1, height = 1))
                    else -> PageInspection.Invalid(PageInvalidReason.UNSUPPORTED_FORMAT)
                }

            override fun inspect(path: Path): PageInspection = inspect(FileSystem.SYSTEM.read(path) { readByteArray() })
        }

    @Test
    fun storeCbzFetcherStreamsExactEntryBytesWithoutExtractingToCacheDir() =
        runTest {
            val tempRoot = Files.createTempDirectory("kira-cbz-fetcher-")
            try {
                val appFs = testAppFileSystem(tempRoot)
                val cbzPath = appFs.filesDir / "manga" / "1" / "chapter_1" / "chapter_1.cbz"
                FileSystem.SYSTEM.createDirectories(checkNotNull(cbzPath.parent))
                val page0 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
                val page1 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 9, 8, 7, 6, 5)
                FileSystem.SYSTEM.write(cbzPath) {
                    write(buildZip(ZipEntry.STORED, listOf("001.png" to page0, "002.jpg" to page1)))
                }

                val refs =
                    assertNotNull(
                        DirectCbzStoreInspector.inspectStorePages(FileSystem.SYSTEM, cbzPath, headerInspector),
                    )
                assertEquals(2, refs.size)

                val loader = ImageLoader.Builder(PlatformContext.INSTANCE).build()
                try {
                    val uriFactory = CbzPageFetcher.UriFactory(appFs)
                    val uri: Uri = refs[0].toUri().toUri()
                    val fetcher = assertNotNull(uriFactory.create(uri, Options(PlatformContext.INSTANCE), loader))
                    val result = assertIs<SourceFetchResult>(fetcher.fetch())
                    assertEquals("image/png", result.mimeType)
                    val actual0 = result.source.source().use { it.readByteArray() }
                    assertContentEquals(page0, actual0)

                    val refFetcher =
                        CbzPageFetcher.RefFactory(appFs).create(refs[1], Options(PlatformContext.INSTANCE), loader)
                    val result1 = assertIs<SourceFetchResult>(refFetcher.fetch())
                    assertEquals("image/jpeg", result1.mimeType)
                    val actual1 = result1.source.source().use { it.readByteArray() }
                    assertContentEquals(page1, actual1)

                    assertFalse(
                        FileSystem.SYSTEM.exists(appFs.cacheDir / "cbz_extract"),
                        "direct STORE CBZ fetcher must not extract files into cacheDir/cbz_extract",
                    )
                } finally {
                    loader.shutdown()
                }
            } finally {
                check(tempRoot.toFile().deleteRecursively())
            }
        }

    @Test
    fun deflateCbzReturnsNullFromInspectorSoCallerFallsBackCleanly() =
        runTest {
            val tempRoot = Files.createTempDirectory("kira-cbz-deflate-")
            try {
                val cbzPath = tempRoot.resolve("legacy_deflate.cbz").toString().toPath()
                FileSystem.SYSTEM.write(cbzPath) {
                    write(buildZip(ZipEntry.DEFLATED, listOf("001.png" to ByteArray(64) { it.toByte() })))
                }
                assertNull(DirectCbzStoreInspector.inspectStorePages(FileSystem.SYSTEM, cbzPath, headerInspector))
            } finally {
                check(tempRoot.toFile().deleteRecursively())
            }
        }

    @Test
    fun cbzFetcherRejectsArbitraryAbsolutePathsTraversalAndOversizedSlicesFailClosed() =
        runTest {
            val tempRoot = Files.createTempDirectory("kira-cbz-confinement-")
            try {
                val appFs = testAppFileSystem(tempRoot)
                FileSystem.SYSTEM.createDirectories(appFs.filesDir / "manga")
                val outsideSecret = tempRoot.resolve("outside_secret.txt")
                Files.writeString(outsideSecret, "TOP_SECRET_DATA")

                val loader = ImageLoader.Builder(PlatformContext.INSTANCE).build()
                try {
                    val uriFactory = CbzPageFetcher.UriFactory(appFs)
                    val options = Options(PlatformContext.INSTANCE)

                    val etcPasswdUri =
                        "cbz://page?path=/etc/passwd&entry=001.png&offset=0&size=10&mime=image/png".toUri()
                    val etcFetcher = assertNotNull(uriFactory.create(etcPasswdUri, options, loader))
                    assertFailsWith<IllegalArgumentException> { etcFetcher.fetch() }

                    val outsideUri =
                        "cbz://page?path=$outsideSecret&entry=001.png&offset=0&size=10&mime=image/png".toUri()
                    val outsideFetcher = assertNotNull(uriFactory.create(outsideUri, options, loader))
                    assertFailsWith<IllegalArgumentException> { outsideFetcher.fetch() }

                    val traversalPath = "${appFs.filesDir}/manga/../../outside_secret.txt"
                    val traversalUri =
                        "cbz://page?path=$traversalPath&entry=001.png&offset=0&size=10&mime=image/png".toUri()
                    val traversalFetcher = assertNotNull(uriFactory.create(traversalUri, options, loader))
                    assertFailsWith<IllegalArgumentException> { traversalFetcher.fetch() }

                    val validFile = appFs.filesDir / "manga" / "valid.cbz"
                    FileSystem.SYSTEM.write(validFile) { write(ByteArray(32) { 1 }) }
                    val oversizedBytes = CbzPageFetcher.MAX_ENCODED_PAGE_BYTES + 1
                    val oversizedUri =
                        "cbz://page?path=$validFile&entry=001.png&offset=0&size=$oversizedBytes&mime=image/png".toUri()
                    val oversizedFetcher = assertNotNull(uriFactory.create(oversizedUri, options, loader))
                    assertFailsWith<IllegalArgumentException> { oversizedFetcher.fetch() }

                    val outOfBoundsUri =
                        "cbz://page?path=$validFile&entry=001.png&offset=16&size=32&mime=image/png".toUri()
                    val oobFetcher = assertNotNull(uriFactory.create(outOfBoundsUri, options, loader))
                    assertFailsWith<IllegalArgumentException> { oobFetcher.fetch() }
                } finally {
                    loader.shutdown()
                }
            } finally {
                check(tempRoot.toFile().deleteRecursively())
            }
        }

    private fun buildZip(
        method: Int,
        entries: List<Pair<String, ByteArray>>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            entries.forEach { (name, bytes) -> writeZipEntry(zos, method, name, bytes) }
        }
        return out.toByteArray()
    }

    private fun writeZipEntry(
        zos: ZipOutputStream,
        method: Int,
        name: String,
        bytes: ByteArray,
    ) {
        val entry = ZipEntry(name).apply { this.method = method }
        if (method == ZipEntry.STORED) {
            entry.size = bytes.size.toLong()
            entry.compressedSize = bytes.size.toLong()
            entry.crc = CRC32().apply { update(bytes) }.value
        }
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun testAppFileSystem(root: java.nio.file.Path): AppFileSystem =
        object : AppFileSystem {
            override val filesDir: Path = root.resolve("files").toString().toPath()
            override val cacheDir: Path = root.resolve("cache").toString().toPath()

            override fun fileSystem(): FileSystem = FileSystem.SYSTEM
        }
}
