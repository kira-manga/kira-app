package me.manga.kira.fixture

import me.manga.kira.platform.cbz.CbzWriter
import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.platform.filesystem.chapterDir
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

/**
 * Materializes deterministic offline PNG covers, manga pages, CBZ archive, and loose downloaded
 * PNGs inside the app's sandboxed directories.
 */
internal class FixtureAssets(
    private val appFileSystem: AppFileSystem,
) {
    private val fs get() = appFileSystem.fileSystem()
    private val rootDir: Path get() = appFileSystem.cacheDir / FIXTURE_DIR

    private var cachedCovers: List<String>? = null
    private var cachedPages: List<String>? = null

    fun ensureGenerated(): GeneratedAssets {
        val covers = cachedCovers
        val pages = cachedPages
        if (covers != null && pages != null && allExist(covers) && allExist(pages)) {
            return GeneratedAssets(coverUrls = covers, pageUrls = pages)
        }
        fs.createDirectories(rootDir)
        val coverUrls =
            (1..COVER_COUNT).map { idx ->
                val path = rootDir / "cover_$idx.png"
                writeIfMissing(path) { FixturePngGenerator.generateCoverPng(idx - 1) }
                toFileUrl(path)
            }
        val pageUrls =
            (1..PAGE_COUNT).map { idx ->
                val path = rootDir / "page_$idx.png"
                writeIfMissing(path) { FixturePngGenerator.generatePagePng(idx) }
                toFileUrl(path)
            }
        cachedCovers = coverUrls
        cachedPages = pageUrls
        return GeneratedAssets(coverUrls = coverUrls, pageUrls = pageUrls)
    }

    fun pageFilePaths(): List<Path> {
        ensureGenerated()
        return (1..PAGE_COUNT).map { idx -> rootDir / "page_$idx.png" }
    }

    suspend fun writeCbzChapter(
        cbzWriter: CbzWriter,
        mangaId: Long,
        chapterId: Long,
    ): DownloadedChapterAsset {
        val dir = appFileSystem.chapterDir(mangaId, chapterId)
        fs.createDirectories(dir)
        val stagedPages =
            pageFilePaths().mapIndexed { idx, sourcePath ->
                val dest = dir / "stage_${idx + 1}.png"
                copyFile(sourcePath, dest)
                dest
            }
        val archivePath =
            runCatching {
                cbzWriter.createCbz(
                    imagePaths = stagedPages,
                    mangaId = mangaId,
                    chapterId = chapterId,
                )
            }.getOrElse {
                stagedPages.first()
            }
        val sizeBytes = fs.metadataOrNull(archivePath)?.size ?: DEFAULT_DOWNLOAD_SIZE_BYTES
        return DownloadedChapterAsset(
            localPaths = listOf(archivePath.toString()),
            sizeBytes = sizeBytes,
        )
    }

    fun writeLoosePngChapter(
        mangaId: Long,
        chapterId: Long,
    ): DownloadedChapterAsset {
        val dir = appFileSystem.chapterDir(mangaId, chapterId)
        fs.createDirectories(dir)
        var totalSize = 0L
        val paths =
            pageFilePaths().mapIndexed { idx, sourcePath ->
                val dest = dir / "image_00${idx + 1}.png"
                copyFile(sourcePath, dest)
                totalSize += fs.metadataOrNull(dest)?.size ?: 0L
                dest.toString()
            }
        return DownloadedChapterAsset(
            localPaths = paths,
            sizeBytes = totalSize.coerceAtLeast(DEFAULT_DOWNLOAD_SIZE_BYTES),
        )
    }

    private fun writeIfMissing(
        path: Path,
        bytesProvider: () -> ByteArray,
    ) {
        val existingSize = fs.metadataOrNull(path)?.size ?: 0L
        if (existingSize > 0L) return
        val bytes = bytesProvider()
        fs.sink(path).buffer().use { sink -> sink.write(bytes) }
    }

    private fun copyFile(
        source: Path,
        target: Path,
    ) {
        val bytes = fs.source(source).buffer().use { it.readByteArray() }
        fs.sink(target).buffer().use { it.write(bytes) }
    }

    private fun allExist(urls: List<String>): Boolean =
        urls.all { url ->
            val rawPath = url.removePrefix("file://")
            (fs.metadataOrNull(rawPath.toPath())?.size ?: 0L) > 0L
        }

    data class GeneratedAssets(
        val coverUrls: List<String>,
        val pageUrls: List<String>,
    )

    data class DownloadedChapterAsset(
        val localPaths: List<String>,
        val sizeBytes: Long,
    )

    companion object {
        private const val FIXTURE_DIR = "ui_fixtures"
        private const val COVER_COUNT = 6
        private const val PAGE_COUNT = 3
        private const val DEFAULT_DOWNLOAD_SIZE_BYTES = 1_240_000L
        private const val HEX = "0123456789ABCDEF"

        fun toFileUrl(path: Path): String {
            val normalized = path.toString().replace('\\', '/')
            val withSlash = if (normalized.startsWith("/")) normalized else "/$normalized"
            val encoded = withSlash.split("/").joinToString("/") { encodeSegment(it) }
            return "file://$encoded"
        }

        private fun encodeSegment(segment: String): String {
            if (segment.isEmpty()) return segment
            val sb = StringBuilder(segment.length)
            for (byte in segment.encodeToByteArray()) {
                val c = byte.toInt() and 0xFF
                val ch = c.toChar()
                val safe =
                    ch in 'A'..'Z' ||
                        ch in 'a'..'z' ||
                        ch in '0'..'9' ||
                        ch in "-._~!$&'()*+,;=:@"
                if (safe) {
                    sb.append(ch)
                } else {
                    sb.append('%')
                    sb.append(HEX[c shr 4])
                    sb.append(HEX[c and 0x0F])
                }
            }
            return sb.toString()
        }
    }
}
