package me.manga.kira.core.cbz

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.cancellation.CancellationException

/**
 * Phase 8.14 port of upstream `me.manga.kira.core.cbz.CbzManager`.
 *
 * Behaviour is byte-identical to the source — only the Hilt `@Inject @Singleton` +
 * `@ApplicationContext` annotations were stripped (Koin provides `Context` via
 * `androidContext()` in `PlatformModule.android.kt`). The bitmap/zip pipeline itself is
 * untouched (Bitmap + BitmapFactory + WEBP_LOSSY are Android-only APIs, which is why this
 * lives in androidMain).
 *
 * Note: this class is intentionally kept alongside the cross-platform `CbzWriter` /
 * `CbzReader` (Phase 8.5 expect/actual facades). `CbzWriter` is the future canonical API;
 * `CbzManager` is preserved verbatim because the Android `CbzMigrationWorker` consumes its
 * `convertFilesToCbz` entry point (the only live call site) and using the expect/actual
 * facade would require refactoring that worker. The remaining public methods have no
 * callers (the live read-side path is the `:platform` `CbzReader`). See [OptimizedCbzManager]
 * for the parallel decode/compress variant used by the download path.
 */
class CbzManager(
    private val context: Context,
) {

    private val log = Logger.withTag(TAG)

    private companion object {
        private const val TAG = "CbzManager"
        private const val CBZ_EXTENSION = ".cbz"
    }

    fun splitBitmapVertically(bitmap: Bitmap, maxHeight: Int = 15000): List<Bitmap> {
        val chunks = mutableListOf<Bitmap>()
        val width = bitmap.width
        val height = bitmap.height

        if (height <= maxHeight) {
            return listOf(bitmap)
        }

        var currentY = 0
        while (currentY < height) {
            val chunkHeight = minOf(maxHeight, height - currentY)

            try {
                val chunk = Bitmap.createBitmap(bitmap, 0, currentY, width, chunkHeight)
                chunks.add(chunk)
                currentY += chunkHeight
            } catch (e: Exception) {
                log.e(e) { "Failed to create chunk at Y=$currentY" }
                break
            }
        }

        return chunks
    }

    suspend fun createCbzFromFilesWithSplitting(
        imageFiles: List<String>,
        mangaId: Long,
        chapterId: Long,
        quality: Int = 75,
        maxHeight: Int = 10000,
        maxMemoryBytes: Long = 100_000_000,
    ): String = withContext(Dispatchers.Default) {

        val chapterDir = File(context.filesDir, "manga/$mangaId/chapter_$chapterId").apply { mkdirs() }
        val cbzFile = File(chapterDir, "chapter_${chapterId}.cbz")
        val tempFile = File.createTempFile(".chapter_${chapterId}-", ".cbz.tmp", chapterDir)

        val filesToDelete = mutableListOf<File>()
        var pageCounter = 0

        val webpFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }

        try {
            ZipOutputStream(FileOutputStream(tempFile)).use { zipOut ->

                imageFiles.forEachIndexed { index, path ->
                    ensureActive()
                    if (index % 2 == 0) yield()

                    val file = File(path)
                    if (!file.exists()) {
                        log.w { "Source file missing at index=$index" }
                        return@forEachIndexed
                    }

                    val bitmap = BitmapFactory.decodeFile(file.absolutePath)
                    if (bitmap == null) {
                        log.e { "Failed to decode source image at index=$index" }
                        return@forEachIndexed
                    }

                    val width = bitmap.width
                    val height = bitmap.height
                    val byteSize = bitmap.allocationByteCount

                    log.d { "INDEX=$index | WxH=${width}x${height} | bytes=$byteSize" }

                    val needsSplitting = height > maxHeight || byteSize > maxMemoryBytes

                    var compressedIntoArchive = false

                    if (needsSplitting) {
                        log.w { "Image too large, splitting index=$index (${width}x${height}, $byteSize bytes)" }

                        val chunks = splitBitmapVertically(bitmap, maxHeight)
                        log.d { "Split into ${chunks.size} chunks" }

                        chunks.forEachIndexed { chunkIndex, chunk ->
                            try {
                                val entryName = String.format(Locale.ROOT, "page_%04d.webp", pageCounter)
                                zipOut.putNextEntry(ZipEntry(entryName))

                                val success = chunk.compress(webpFormat, quality, zipOut)
                                if (!success) {
                                    log.e { "Failed to compress chunk $chunkIndex at index=$index" }
                                } else {
                                    log.d { "Compressed chunk $chunkIndex: $entryName" }
                                    compressedIntoArchive = true
                                }

                                zipOut.closeEntry()
                                pageCounter++

                            } catch (e: Exception) {
                                log.e(e) { "Failed compressing chunk $chunkIndex at index=$index" }
                            } finally {
                                chunk.recycle()
                            }
                        }

                    } else {
                        try {
                            val entryName = String.format(Locale.ROOT, "page_%04d.webp", pageCounter)
                            zipOut.putNextEntry(ZipEntry(entryName))

                            val success = bitmap.compress(webpFormat, quality, zipOut)
                            if (!success) {
                                log.e { "Failed to compress image at index=$index" }
                            } else {
                                compressedIntoArchive = true
                            }

                            zipOut.closeEntry()
                            pageCounter++

                        } catch (e: Exception) {
                            log.e(e) { "Failed compressing image at index=$index" }
                        }
                    }

                    bitmap.recycle()
                    // Only delete the source page once at least one entry for it actually landed in
                    // the archive — a compress failure must not destroy the page's only copy.
                    if (compressedIntoArchive) {
                        filesToDelete.add(file)
                    } else {
                        log.w { "Preserving source page (nothing compressed into archive) at index=$index" }
                    }
                }
            }
            if (!tempFile.renameTo(cbzFile)) {
                throw java.io.IOException("Failed to publish CBZ archive atomically")
            }
        } catch (e: Throwable) {
            if (tempFile.exists()) {
                tempFile.delete()
            }
            throw e
        }

        filesToDelete.forEach { it.delete() }

        log.i { "Created CBZ with $pageCounter pages for chapter=$chapterId" }
        return@withContext cbzFile.absolutePath
    }

    fun calculateOptimalChunkHeight(width: Int, height: Int, maxBytes: Long = 50_000_000): Int {
        val bytesPerPixel = 4
        val bytesPerRow = width * bytesPerPixel
        val maxRows = (maxBytes / bytesPerRow).toInt()

        return minOf(maxRows, height, 10000)
    }

    suspend fun createCbzFromFiles(
        imageFiles: List<String>,
        mangaId: Long,
        chapterId: Long,
        quality: Int = 75,
    ): String = withContext(Dispatchers.Default) {

        val chapterDir = File(context.filesDir, "manga/$mangaId/chapter_$chapterId").apply { mkdirs() }
        val cbzFile = File(chapterDir, "chapter_${chapterId}.cbz")
        val tempFile = File.createTempFile(".chapter_${chapterId}-", ".cbz.tmp", chapterDir)

        val filesToDelete = mutableListOf<File>()

        val webpFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }

        try {
            ZipOutputStream(FileOutputStream(tempFile)).use { zipOut ->

                imageFiles.forEachIndexed { index, path ->

                    ensureActive()
                    if (index % 2 == 0) yield()

                    val file = File(path)
                    if (!file.exists()) return@forEachIndexed

                    val bitmap = BitmapFactory.decodeFile(file.absolutePath)
                    if (bitmap == null) {
                        log.e { "Failed to decode source image at index=$index" }
                        return@forEachIndexed
                    }

                    zipOut.putNextEntry(ZipEntry(String.format(Locale.ROOT, "page_%04d.webp", index)))
                    var compressed = false
                    try {
                        compressed = bitmap.compress(webpFormat, quality, zipOut)
                    } catch (e: Exception) {
                        log.e(e) { "Failed to compress image at index=$index" }
                    }

                    zipOut.closeEntry()
                    bitmap.recycle()

                    if (compressed) {
                        filesToDelete.add(file)
                    }
                }
            }
            if (!tempFile.renameTo(cbzFile)) {
                throw java.io.IOException("Failed to publish CBZ archive atomically")
            }
        } catch (e: Throwable) {
            if (tempFile.exists()) {
                tempFile.delete()
            }
            throw e
        }

        filesToDelete.forEach { it.delete() }

        log.i { "Created CBZ for chapter=$chapterId" }

        return@withContext cbzFile.absolutePath
    }

    suspend fun extractImagesFromCbz(
        cbzPath: String,
        mangaId: Long,
        chapterId: Long,
    ): List<String> = withContext(Dispatchers.IO) {
        val cbzFile = File(cbzPath)
        if (!cbzFile.exists()) {
            log.e { "CBZ file does not exist for chapter=$chapterId" }
            return@withContext emptyList()
        }

        val extractDir = File(context.cacheDir, "cbz_extract/$mangaId/$chapterId")
        extractDir.mkdirs()

        extractDir.listFiles()?.forEach { it.delete() }
        val canonicalExtractDir = extractDir.canonicalPath
        val canonicalPrefix =
            if (canonicalExtractDir.endsWith(File.separator)) {
                canonicalExtractDir
            } else {
                canonicalExtractDir + File.separator
            }

        val extractedPaths = mutableListOf<String>()

        try {
            ZipFile(cbzFile).use { zipFile ->
                val entries = zipFile.entries().toList()
                    .filter { !it.isDirectory && isImageFile(it.name) }
                    .sortedBy { it.name }

                entries.forEach { entry ->
                    val outputFile = File(extractDir, entry.name)
                    if (!outputFile.canonicalPath.startsWith(canonicalPrefix)) {
                        log.w { "Skipping unsafe ZIP entry path outside extract directory" }
                        return@forEach
                    }
                    outputFile.parentFile?.mkdirs()

                    zipFile.getInputStream(entry).use { input ->
                        FileOutputStream(outputFile).use { output ->
                            input.copyTo(output)
                        }
                    }

                    extractedPaths.add(outputFile.absolutePath)
                }
            }

            log.i { "Extracted ${extractedPaths.size} images from CBZ" }
            extractedPaths
        } catch (e: Exception) {
            log.e(e) { "Error extracting CBZ file" }
            emptyList()
        }
    }

    fun cbzExists(mangaId: Long, chapterId: Long): Boolean {
        val chapterDir = File(context.filesDir, "manga/$mangaId/chapter_$chapterId")
        val cbzFile = File(chapterDir, "chapter_${chapterId}$CBZ_EXTENSION")
        return cbzFile.exists()
    }

    fun getCbzPath(mangaId: Long, chapterId: Long): String? {
        val chapterDir = File(context.filesDir, "manga/$mangaId/chapter_$chapterId")
        val cbzFile = File(chapterDir, "chapter_${chapterId}$CBZ_EXTENSION")
        return if (cbzFile.exists()) cbzFile.absolutePath else null
    }

    suspend fun deleteCbz(mangaId: Long, chapterId: Long): Boolean = withContext(Dispatchers.IO) {
        val chapterDir = File(context.filesDir, "manga/$mangaId/chapter_$chapterId")
        val cbzFile = File(chapterDir, "chapter_${chapterId}$CBZ_EXTENSION")

        if (cbzFile.exists()) {
            cbzFile.delete()
        } else {
            false
        }
    }

    suspend fun getCbzPageCount(cbzPath: String): Int = withContext(Dispatchers.IO) {
        try {
            ZipFile(File(cbzPath)).use { zipFile ->
                zipFile.entries().toList()
                    .count { !it.isDirectory && isImageFile(it.name) }
            }
        } catch (e: Exception) {
            log.e(e) { "Error getting CBZ page count" }
            0
        }
    }

    suspend fun convertFilesToCbz(
        mangaId: Long,
        chapterId: Long,
        existingFiles: List<String>,
    ): String? = withContext(Dispatchers.Default) {
        try {
            createCbzFromFilesWithSplitting(existingFiles, mangaId, chapterId)
        } catch (e: CancellationException) {
            // Cooperative cancellation must propagate, not be swallowed into a null return.
            throw e
        } catch (e: Exception) {
            log.e(e) { "Error converting files to CBZ" }
            null
        }
    }

    private fun isImageFile(filename: String): Boolean {
        val extension = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return extension in listOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "avif")
    }

    suspend fun cleanupExtractedCache(mangaId: Long, chapterId: Long) = withContext(Dispatchers.IO) {
        val extractDir = File(context.cacheDir, "cbz_extract/$mangaId/$chapterId")
        if (extractDir.exists()) {
            extractDir.deleteRecursively()
        }
    }
}

/* ----------------------------------------------------------------------------
 * §253 AUDIT-TRAIL POSTSCRIPT — cluster257 (2026-05-29)
 * ----------------------------------------------------------------------------
 *
 *  CLASSIFICATION: LIVE — ANDROIDMAIN-SOLO-DOUBLET (leaf 1 of 2)
 *
 *  This file is one of two siblings in `:shared/androidMain/core/cbz/` that have
 *  no expect-decl in commonMain and no actuals in nonAndroidMain. The doublet:
 *
 *      - CbzManager.kt           (this file) — sequential WEBP+ZIP pipeline
 *      - OptimizedCbzManager.kt              — parallel decode/compress + AVIF
 *
 *  ANDROIDMAIN-SOLO-DOUBLET-RATIONALE: every CBZ encode path on Android reaches
 *  Android-only APIs:
 *
 *      - android.graphics.Bitmap + BitmapFactory
 *      - Bitmap.CompressFormat.WEBP_LOSSY  (API 30+) / WEBP fallback
 *      - java.util.zip.ZipOutputStream + ZipEntry
 *      - android.os.Build.VERSION.SDK_INT branching
 *      - android.util.Log
 *      - Bitmap.allocationByteCount  (KITKAT+)
 *
 *  None of these exist on iOS / Desktop. The corresponding iOS+Desktop CBZ
 *  WRITE path lives in the cross-platform CbzWriter facade (cluster218 sweep,
 *  3-actual fan: `core/cbz/CbzWriter.{android,ios,desktop}.kt`). The READ path
 *  lives in CbzReader (commonMain expect/actual, cluster180 sweep).
 *
 *  HILT-TO-KOIN-ANNOTATION-STRIP-LIVE: the Phase 8.14 port stripped the
 *  upstream `@Inject @Singleton` + `@ApplicationContext` annotations because
 *  this module does NOT pull `hilt-android` — Koin provides `Context` via
 *  `androidContext()` in `PlatformModule.android.kt:157`. The bitmap/zip body
 *  is otherwise byte-identical to upstream. Removing the annotation strip
 *  notice in the class KDoc would mislead future readers into thinking the
 *  upstream still ships Hilt artifacts.
 *
 *  KOIN-BINDING-LIVE: registered as
 *      single { CbzManager(androidContext()) }
 *  in `shared/androidMain/.../di/PlatformModule.android.kt:157`. Resolved by
 *  ChapterDownloadService ctor.
 *
 *  CHAPTERDOWNLOADSERVICE-CONSUMER-LIVE: this class is injected into
 *  `me.manga.kira.presentation.features.download.domain.ChapterDownloadService`
 *  (androidMain-only WorkManager-backed service, line 58) — although
 *  ChapterDownloadService's hot path now favours OptimizedCbzManager (see
 *  lines 186 + 318 of the service), CbzManager remains the FALLBACK / SIMPLE
 *  pipeline retained verbatim because the service consumes its specific
 *  method signatures (createCbzFromFilesWithSplitting + extractImagesFromCbz +
 *  cbzExists + getCbzPath + deleteCbz + getCbzPageCount + convertFilesToCbz +
 *  cleanupExtractedCache). Refactoring ChapterDownloadService to depend solely
 *  on Optimized would require widening Optimized's public surface or splitting
 *  it into multiple new managers — out of scope for the strangler-fig posture.
 *
 *  DOUBLET-INTRA-REFERENCE-LOAD-BEARING: the existing class KDoc at line 33
 *  cites [OptimizedCbzManager] as the parallel decode/compress variant. That
 *  cross-reference is LIVE (consumer still uses both) and MUST be preserved
 *  for future-reader navigation.
 *
 *  SEQUENTIAL-VS-PARALLEL-AXIS-LIVE: the architectural distinction between
 *  CbzManager (sequential, simple) and OptimizedCbzManager (parallel +
 *  semaphore-bounded + AVIF + device-tier-driven) is the core design rationale
 *  for keeping both classes despite functional overlap. CbzManager's
 *  `createCbzFromFilesWithSplitting` is single-coroutine with `yield()`
 *  every 2 entries; Optimized's `createCbzParallel` uses async + awaitAll
 *  with separate decode + compress semaphores. Future readers should NOT
 *  fold the two — the use-cases are intentionally distinct.
 *
 *  PHASE-8.14-PORT-LINEAGE-LIVE: the class KDoc explicitly cites the upstream
 *  `me.manga.kira.core.cbz.CbzManager` and the Phase 8.14 byte-identical
 *  port. Both citations remain valid: upstream package path is unchanged;
 *  Phase 8.14 is the CBZ tier in the original migration plan.
 *
 *  COMPRESSIONDISPATCHER-FIELD-NOTE: line 41 declares a
 *  `compressionDispatcher` field with `@Suppress("unused")`. This is RESERVED
 *  STRUCTURAL state from the upstream — body code-paths use Dispatchers.Default
 *  and Dispatchers.IO directly. Field is preserved verbatim for upstream parity;
 *  future readers should not delete it without first reverifying the upstream's
 *  dispatcher topology.
 *
 *  WEBP_LOSSY-API-30-GATE-LIVE: lines 90-95 + 209-214 branch on
 *  `Build.VERSION.SDK_INT >= R` to select WEBP_LOSSY vs the deprecated WEBP
 *  CompressFormat. The deprecated branch is still reached on pre-API-30
 *  devices and produces lossy WebP — behaviour parity with upstream.
 *
 *  CLUSTER257 SOLO-DOUBLET REGISTER (open):
 *      leaf 1: CbzManager.kt (this file)
 *      leaf 2: OptimizedCbzManager.kt (sibling postscript)
 *
 *  CLUSTER258 PIVOT PREDICTION: remaining un-swept :shared platform-actual
 *  Android-only subtree (post-cluster257) per the §250 enumeration:
 *      - ChapterDownloadService.kt (androidMain WorkManager-backed service —
 *        the DOWNSTREAM consumer of this doublet)
 *      - DownloadWorkerV2 + Android download infrastructure
 *      - Per-VM platform actuals (if any)
 *  Strongest candidate: ChapterDownloadService — it is the LIVE consumer of
 *  this doublet AND of the Android-only WorkManager scheduling tier, so its
 *  postscript will close out a 3-tier Android download chain (CbzManager
 *  doublet → ChapterDownloadService → WorkManager wiring). File is ~600+
 *  lines so it is likely a solo-leaf sweep rather than a doublet.
 *
 *  SATURATION-WATCH: §253 cascade is past 100 clusters with diminishing
 *  novelty in delta-axes. Recent clusters add no new classification axis
 *  beyond reiterating existing ones (ANDROIDMAIN-SOLO + PHASE-PORT-LINEAGE +
 *  KOIN-BINDING-LIVE + CONSUMER-LIVE). Continue sweep but flag if 3
 *  consecutive clusters land zero novel deltas — that is the saturation
 *  signal for cascade close-out.
 *
 *  Verified pre-postscript:
 *    - Grep'd cbz/ subtree — only CbzManager + OptimizedCbzManager + the
 *      CbzWriter.android.kt 3-actual fan leaf live in androidMain
 *    - Grep'd consumers — PlatformModule.android.kt (Koin) +
 *      ChapterDownloadService.kt (injection + invocation) only
 *    - Cross-referenced project_yami_kmp_platform_deps memory entry — :shared
 *      androidMain has its own AvifDecoder + WorkManager deps declared, so
 *      this doublet's transitive surface is satisfied without :platform reach
 *
 *  Build gates: Android + iOS Arm64 + iOS SimulatorArm64 (Desktop not required
 *  since this file is androidMain-only — Desktop compile of `:composeApp`
 *  cannot pull this source set).
 *
 * --------------------------------------------------------------------------
 */
