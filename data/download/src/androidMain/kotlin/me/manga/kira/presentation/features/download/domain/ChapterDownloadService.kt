package me.manga.kira.presentation.features.download.domain

import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.manga.kira.core.cbz.OptimizedCbzManager
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.data.download.artifacts.ChapterDownloadArtifacts
import me.manga.kira.data.local.entity.ChapterArtifactClaim
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.platform.media.PageByteLimitExceeded
import me.manga.kira.platform.media.PageBytePolicy
import me.manga.kira.platform.media.PageInspection
import me.manga.kira.platform.media.PageMediaException
import me.manga.kira.platform.media.PageMediaInspector
import me.manga.kira.platform.media.publishPageSnapshot
import me.manga.kira.platform.storage.DataStoreHelper
import me.manga.kira.presentation.features.download.data.DownloadState
import me.manga.kira.presentation.features.download.domain.clean.DownloadHttpStatusFailure
import me.manga.kira.presentation.features.download.domain.clean.DownloadPage
import me.manga.kira.presentation.features.download.domain.clean.HeaderRefreshRules
import me.manga.kira.presentation.features.download.domain.clean.PageDownloadHttpException
import me.manga.kira.presentation.features.download.domain.clean.PageDownloadRequest
import me.manga.kira.presentation.features.download.domain.clean.PageDownloadTransfer
import me.manga.kira.presentation.features.download.domain.clean.PageFileNames
import me.manga.kira.presentation.features.download.domain.clean.downloadValidatedPage
import me.manga.kira.presentation.features.download.domain.clean.requireUncachedPageClient
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

/**
 * Phase 8.14 port of upstream `presentation/features/download/domain/ChapterDownloadService`.
 *
 * Replaces upstream's OkHttp client with the shared Ktor [HttpClient] (Phase 8 networking
 * layer). The Ktor client is bound as a singleton in `SharedModule.kt` so it's already
 * configured with the project's UA / logging / timeouts. Special header handling for
 * `MangamelloPlusRepository` is preserved.
 *
 * Hilt `@Inject @Singleton` + `@ApplicationContext` + `@MainOkHttpClient` annotations
 * stripped; Koin provides everything via `PlatformModule.android.kt`. Behaviour is
 * otherwise identical to upstream.
 */
@Suppress("LongParameterList")
class ChapterDownloadService(
    private val context: Context,
    private val persistence: ChapterDownloadPersistence,
    pageTransfer: PageDownloadTransfer,
    archive: ChapterDownloadArchive,
    private val artifacts: ChapterDownloadArtifacts,
    private val downloadDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(DOWNLOAD_PARALLELISM),
    private val pageConcurrency: Int = DEFAULT_PAGE_CONCURRENCY,
    private val maxPageAttempts: Int = DEFAULT_MAX_PAGE_ATTEMPTS,
) {
    private val httpClient: HttpClient = pageTransfer.httpClient
    private val mediaInspector: PageMediaInspector = pageTransfer.mediaInspector
    private val pageBytePolicy: PageBytePolicy = pageTransfer.pageBytePolicy
    private val hostTrust: SourceHostTrust = pageTransfer.hostTrust
    private val optimizedCbzManager: OptimizedCbzManager = archive.manager
    private val dataStoreHelper: DataStoreHelper = archive.preferences

    init {
        requireUncachedPageClient(httpClient)
        require(pageConcurrency >= 1) { "pageConcurrency must be at least 1" }
        require(maxPageAttempts >= 1) { "maxPageAttempts must be at least 1" }
    }

    fun downloadChapterC(
        chapter: SavedChapterEntity,
        pages: List<DownloadPage>,
        claim: ChapterArtifactClaim,
        api: String? = null,
    ): Flow<DownloadState> =
        flow {
            artifacts.ownership.producing(claim) {
                downloadChapterBatch(chapter, pages, claim, api).collect { emit(it) }
            }
        }.flowOn(downloadDispatcher)

    @Suppress("LongParameterList")
    suspend fun downloadImage(
        imageUrl: String,
        mangaId: Long,
        chapterId: Long,
        imageIndex: Int,
        pageHeaders: Map<String, String>,
        claim: ChapterArtifactClaim,
        api: String? = null,
    ): String {
        val directory = chapterDirectory(context, mangaId, chapterId)
        return downloadValidatedPage(
            httpClient,
            PageDownloadRequest(imageUrl, pageHeaders, directory, imageIndex, api = api),
            FileSystem.SYSTEM,
            mediaInspector,
            pageBytePolicy,
            hostTrust = hostTrust,
            publish = { temporary, metadata ->
                artifacts.ownership.files(claim) {
                    publishPageSnapshot(FileSystem.SYSTEM, temporary, imageIndex, metadata)
                } ?: throw CancellationException("Download attempt retired")
            },
        ).toString()
    }

    private fun downloadChapterBatch(
        chapter: SavedChapterEntity,
        pages: List<DownloadPage>,
        claim: ChapterArtifactClaim,
        api: String?,
    ): Flow<DownloadState> =
        flow {
            require(pages.isNotEmpty()) { "No images to download" }

            val useCbz = dataStoreHelper.useCbzFormatFlow.first()
            val chapterDir = chapterDirectory(context, chapter.mangaId, chapter.id)
            val resumeEnabled = prepareResumeManifestState(FileSystem.SYSTEM, chapterDir, chapter.url, pages)
            val batch = ChapterBatchContext(chapter, pages, claim, api, chapterDir, resumeEnabled)

            // Cancellation propagates to the sole collector, which owns cleanup after flowOn
            // unwinds. Producer-side deletion would race an already-committed Complete.
            if (pageConcurrency == 1) {
                downloadPagesSequentially(batch)
            } else {
                downloadPagesConcurrently(batch).collect { emit(it) }
            }

            val paths = batch.orderedPaths.map { checkNotNull(it) { "Missing downloaded page path" } }
            val manifestPath = batch.chapterDir / RESUME_MANIFEST_FILE_NAME
            if (FileSystem.SYSTEM.exists(manifestPath)) {
                artifacts.ownership.files(claim) { FileSystem.SYSTEM.delete(manifestPath, mustExist = false) }
            }
            finalizeChapter(chapter, claim, paths, useCbz)
        }.catch { e ->
            if (e is CancellationException) throw e
            artifacts.fail(claim, HeaderRefreshRules.persistedFailureMessage(e))
            emit(DownloadState.Error(e, 0, pages.size))
        }

    private suspend fun FlowCollector<DownloadState>.downloadPagesSequentially(batch: ChapterBatchContext) {
        val total = batch.pages.size
        for ((index, page) in batch.pages.withIndex()) {
            currentCoroutineContext().ensureActive()
            emit(DownloadState.InProgress(total, index, page.url))
            batch.orderedPaths[index] = resolveOrDownloadPage(batch, index, page)
            batch.completedCount.incrementAndGet()
        }
    }

    private fun downloadPagesConcurrently(batch: ChapterBatchContext): Flow<DownloadState> =
        channelFlow {
            val total = batch.pages.size
            val semaphore = Semaphore(pageConcurrency)
            val progressMutex = Mutex()
            coroutineScope {
                val jobs =
                    batch.pages.mapIndexed { index, page ->
                        async(downloadDispatcher) {
                            semaphore.withPermit {
                                currentCoroutineContext().ensureActive()
                                val path = resolveOrDownloadPage(batch, index, page)
                                batch.orderedPaths[index] = path
                                progressMutex.withLock {
                                    val completed = batch.completedCount.incrementAndGet()
                                    send(DownloadState.InProgress(total, completed, page.url))
                                }
                            }
                        }
                    }
                jobs.awaitAll()
            }
        }

    private suspend fun resolveOrDownloadPage(
        batch: ChapterBatchContext,
        index: Int,
        page: DownloadPage,
    ): String {
        if (batch.resumeEnabled) {
            val cached =
                findReusablePage(
                    system = FileSystem.SYSTEM,
                    directory = batch.chapterDir,
                    pageIndex = index,
                    policy = pageBytePolicy,
                    inspector = mediaInspector,
                )
            if (cached != null) return cached
        }
        return downloadImageWithRetry(batch, index, page)
    }

    private suspend fun downloadImageWithRetry(
        batch: ChapterBatchContext,
        imageIndex: Int,
        page: DownloadPage,
    ): String {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            attempt++
            val result =
                runCatching {
                    downloadValidatedPage(
                        httpClient,
                        PageDownloadRequest(page.url, page.headers, batch.chapterDir, imageIndex, api = batch.api),
                        FileSystem.SYSTEM,
                        mediaInspector,
                        pageBytePolicy,
                        hostTrust = hostTrust,
                        publish = { temporary, metadata ->
                            artifacts.ownership.files(batch.claim) {
                                val published = publishPageSnapshot(FileSystem.SYSTEM, temporary, imageIndex, metadata)
                                if (batch.manifestWritten.compareAndSet(false, true)) {
                                    writeResumeManifestBestEffort(
                                        FileSystem.SYSTEM,
                                        batch.chapterDir,
                                        batch.chapter.url,
                                        batch.pages,
                                        batch.manifestWritten,
                                    )
                                }
                                published
                            } ?: throw CancellationException("Download attempt retired")
                        },
                    ).toString()
                }
            val failure = result.exceptionOrNull() ?: return result.getOrThrow()
            if (!isRetryableTransportFailure(failure) || attempt >= maxPageAttempts) throw failure
            delay(RETRY_BASE_DELAY_MS * attempt)
        }
    }

    private suspend fun FlowCollector<DownloadState>.finalizeChapter(
        chapter: SavedChapterEntity,
        claim: ChapterArtifactClaim,
        paths: List<String>,
        useCbz: Boolean,
    ) {
        if (!useCbz) {
            artifacts.preparePaths(claim) { persistence.savePaths(chapter.id, paths) }
            emit(DownloadState.Complete(paths))
            return
        }
        emit(DownloadState.Compressing(paths.size))
        try {
            currentCoroutineContext().ensureActive()
            val cbzPath =
                artifacts.ownership.files(claim) {
                    optimizedCbzManager.createCbzParallel(paths, chapter.mangaId, chapter.id)
                } ?: throw CancellationException("Download attempt retired")
            currentCoroutineContext().ensureActive()
            artifacts.preparePaths(claim) { persistence.savePaths(chapter.id, listOf(cbzPath)) }
            emit(DownloadState.Complete(listOf(cbzPath)))
        } catch (e: CancellationException) {
            // This branch must precede Throwable: a system stop is not a compression error.
            throw e
        } catch (e: Throwable) {
            // A native fault or an exception mentioning "memory" is not permission to
            // report success. Preserve original pages/previous archive; the collector owns
            // cancellation cleanup, and only a typed preflight policy can allow fallback.
            artifacts.fail(claim, "Compression failed: ${e.message}")
            emit(DownloadState.Error(e, paths.size, paths.size))
        }
    }

    fun deleteChapterFiles(
        mangaId: Long,
        chapterId: Long,
    ) {
        persistence.deleteChapterFiles(mangaId, chapterId)
    }

    suspend fun deleteMangaFiles(mangaId: Long) {
        persistence.deleteMangaFiles(mangaId)
    }
}

private fun chapterDirectory(
    context: Context,
    mangaId: Long,
    chapterId: Long,
): Path = File(context.filesDir, "manga/$mangaId/chapter_$chapterId").absolutePath.toPath()

private class ChapterBatchContext(
    val chapter: SavedChapterEntity,
    val pages: List<DownloadPage>,
    val claim: ChapterArtifactClaim,
    val api: String?,
    val chapterDir: Path,
    val resumeEnabled: Boolean,
) {
    val orderedPaths: Array<String?> = arrayOfNulls(pages.size)
    val completedCount: AtomicInteger = AtomicInteger(0)
    val manifestWritten: AtomicBoolean = AtomicBoolean(resumeEnabled)
}

@Serializable
private data class ChapterResumeManifest(
    val chapterUrl: String,
    val pageUrls: List<String>,
)

private fun isRetryableTransportFailure(failure: Throwable): Boolean =
    when (failure) {
        is CancellationException -> false
        is PageDownloadHttpException -> false
        is DownloadHttpStatusFailure -> false
        is PageMediaException -> false
        is PageByteLimitExceeded -> false
        is HttpRequestTimeoutException -> true
        is IOException -> true
        else -> false
    }

private fun prepareResumeManifestState(
    system: FileSystem,
    chapterDir: Path,
    chapterUrl: String,
    pages: List<DownloadPage>,
): Boolean {
    val manifestPath = chapterDir / RESUME_MANIFEST_FILE_NAME
    val metadata = system.metadataOrNull(manifestPath)
    if (metadata?.isRegularFile != true) return false
    val decoded =
        runCatching {
            val text = system.source(manifestPath).buffer().use { it.readUtf8() }
            resumeManifestJson.decodeFromString(ChapterResumeManifest.serializer(), text)
        }.getOrNull()
    val matches = decoded != null && decoded.chapterUrl == chapterUrl && decoded.pageUrls == pages.map { it.url }
    if (!matches) {
        runCatching { system.delete(manifestPath, mustExist = false) }
    }
    return matches
}

private fun writeResumeManifestBestEffort(
    system: FileSystem,
    chapterDir: Path,
    chapterUrl: String,
    pages: List<DownloadPage>,
    manifestWritten: AtomicBoolean,
) {
    val manifest = ChapterResumeManifest(chapterUrl = chapterUrl, pageUrls = pages.map { it.url })
    val text = resumeManifestJson.encodeToString(ChapterResumeManifest.serializer(), manifest)
    val temporary = chapterDir / ".manifest-resume-${Random.nextLong().toULong().toString(TEMP_RADIX)}.tmp"
    val target = chapterDir / RESUME_MANIFEST_FILE_NAME
    var created = false
    runCatching {
        system.createDirectories(chapterDir)
        val sink = system.sink(temporary, mustCreate = true)
        created = true
        sink.buffer().use { it.writeUtf8(text) }
        system.atomicMove(temporary, target)
        created = false
    }.onFailure { failure ->
        if (created) runCatching { system.delete(temporary, mustExist = false) }
        manifestWritten.set(false)
        if (failure is CancellationException) throw failure
    }
}

private fun findReusablePage(
    system: FileSystem,
    directory: Path,
    pageIndex: Int,
    policy: PageBytePolicy,
    inspector: PageMediaInspector,
): String? {
    val single =
        if (!system.exists(directory)) {
            null
        } else {
            runCatching {
                system.list(directory).filter { PageFileNames.pageIndexFromName(it.name) == pageIndex }
            }.getOrNull()?.singleOrNull()
        }
    val metadata = single?.let { system.metadataOrNull(it) }
    val valid =
        single != null &&
            metadata?.isRegularFile == true &&
            runCatching { policy.checkFileSize(metadata.size) }.isSuccess &&
            inspector.inspect(single) is PageInspection.Valid
    return if (valid) single.toString() else null
}

private const val DOWNLOAD_PARALLELISM = 6
private const val DEFAULT_PAGE_CONCURRENCY = 4
private const val DEFAULT_MAX_PAGE_ATTEMPTS = 3
private const val RETRY_BASE_DELAY_MS = 200L
private const val TEMP_RADIX = 16
private const val RESUME_MANIFEST_FILE_NAME = ".resume-manifest.json"
private val resumeManifestJson = Json { ignoreUnknownKeys = true }

/* ----------------------------------------------------------------------------
 * Audit-trail postscript (Phase 9.x.cluster258.staleKdocSweep.cascade,
 * Task #715, 2026-05-29)
 * ----------------------------------------------------------------------------
 * Cluster258 SOLO-LEAF SCOUT — :shared/androidMain/presentation/features/
 * download/domain/ChapterDownloadService.kt. THIRD androidMain solo-leaf
 * after cluster255 (DownloadRepositoryImpl) and cluster257 (CbzManager +
 * OptimizedCbzManager doublet). Cumulative §253-postscript count = 157
 * leaves with this commit.
 *
 * File-shape note: 389-line file — `ChapterDownloadService` class (NOT
 * actual — concrete class with no expect-decl) with 9 ctor-args (context +
 * libraryRepository + httpClient + fileService + notificationDao +
 * cbzManager + chapterDownloadDao + optimizedCbzManager + dataStoreHelper)
 * + 1 @Suppress("unused") DOWNLOAD_DISPATCHER field (Dispatchers.IO.
 * limitedParallelism(6)) + 8 method members: 4 public (downloadChapterC
 * Flow + downloadImage suspend + deleteChapterFiles + deleteMangaFiles
 * suspend) + 4 private helpers (handleImageSource + copyLocalImage +
 * downloadChapterStreaming Flow + downloadChapterBatch Flow +
 * detectImageExtension) + 11-line class-level KDoc prose citing the
 * Phase 8.14 port + OkHttp→Ktor migration + Hilt→Koin annotation strip
 * ([Singleton] [Inject] [ApplicationContext] [MainOkHttpClient]
 * annotations stripped).
 *
 * Body-level deltas (cluster57+ taxonomy):
 *
 *   • ANDROIDMAIN-SOLO-LEAF — :shared/androidMain platform-actual with no
 *     commonMain expect-decl and no iOS/Desktop sibling-actual. Android-
 *     only because (1) `android.content.Context` ctor-injected for
 *     filesDir + chapter-dir layout, (2) `android.util.Log` direct calls
 *     throughout, (3) DOWNSTREAM consumer of the cluster257 CbzManager +
 *     OptimizedCbzManager doublet (which are Android-only via Bitmap +
 *     libavif JNI + java.util.zip), (4) UPSTREAM provider for DownloadV2
 *     -WorkerV2 + clean/DownloadRepositoryImpl (both Android-only via
 *     androidx.work + WorkManager scheduling). iOS+Desktop bind
 *     `CoroutineDownloadRepositoryImpl` (cluster255 sibling-leaf) via
 *     nonAndroidMain instead — that path uses pure-Kotlin coroutines +
 *     `core/cbz` okio-zip primitives without needing a service-tier
 *     intermediate.
 *
 *   • HILT-TO-KOIN-ANNOTATION-STRIP-LIVE — class-level KDoc lines 47-49
 *     document the Phase 8.14 port stripping of Hilt's @Inject +
 *     @Singleton + @ApplicationContext + @MainOkHttpClient annotations,
 *     replaced by Koin's `single { ChapterDownloadService(...) }`
 *     factory in `PlatformModule.android.kt:161` with explicit ctor-arg
 *     wiring (`androidContext()` + `get()` × 8). LIVE — load-bearing
 *     port-lineage marker for Phase 8.14 audit-trail.
 *
 *   • KTOR3-MIGRATION-OKHTTP-REPLACEMENT-LIVE — class-level KDoc lines
 *     43-46 document the Phase 8 networking-layer replacement of
 *     upstream's OkHttp client with the shared Ktor HttpClient (bound as
 *     singleton in `SharedModule.kt`). The `downloadImage` method (lines
 *     242-290) uses `httpClient.get(imageUrl) { headers { ... } }` with
 *     repo-specific header logic. Lines 279-283 contain an explicit
 *     comment documenting the Ktor 3 channel-API churn rationale —
 *     `response.body<ByteArray>()` materialises the full payload
 *     because Ktor 3's `readRemaining` / `Source` / `Buffer` API is
 *     still in flux as of 3.4.x; the comment notes a revisit path via
 *     `bodyAsChannel().copyAndClose(...)` against a file-backed write
 *     channel if page sizes ever exceed the ~1MB-per-page assumption.
 *     LIVE — load-bearing networking-layer port marker AND active
 *     technical-debt note for any future Ktor 3.x API stabilization.
 *
 *   • KOIN-BINDING-LIVE — `PlatformModule.android.kt:161` registers
 *     `ChapterDownloadService` as a `single { ... }` factory with 8
 *     explicit ctor-arg `get()` lookups (context = androidContext() +
 *     libraryRepository + httpClient + fileService + notificationDao +
 *     cbzManager + chapterDownloadDao + optimizedCbzManager +
 *     dataStoreHelper). LIVE — load-bearing for the Android-only
 *     download SPI; without this binding both DownloadRepositoryImpl
 *     AND DownloadWorkerV2 fail at startup with `NoBeanDefFoundException`.
 *
 *   • DUAL-CONSUMER-LIVE — TWO LIVE consumers inject this service:
 *     (1) `DownloadRepositoryImpl.kt:55` (clean-architecture path — ctor
 *     field `chapterDownloadService: ChapterDownloadService`, calls
 *     `.deleteChapterFiles()` at line 94 inside `onCancel`); (2)
 *     `DownloadWorkerV2.kt:87` (WorkManager-backed path — lazy field
 *     `chapterDownloadService: ChapterDownloadService by lazy {
 *     koin.get() }`, calls `.deleteChapterFiles()` at lines 154+295
 *     AND `.downloadChapterC()` at line 209 inside the WorkManager
 *     worker's `doWork()`-equivalent flow). This service is the LIVE
 *     load-bearing intermediate between the cluster257 CbzManager
 *     doublet (downstream dep) and the cluster255 DownloadRepository
 *     2-actual fan (upstream consumer). The cluster257 PIVOT
 *     PREDICTION naming "the LIVE consumer of this doublet AND of the
 *     Android-only WorkManager scheduling tier, closes a 3-tier
 *     Android download chain" is now FULFILLED by this postscript.
 *
 *   • STREAMING-VS-BATCH-AXIS-LIVE — `downloadChapterC` (lines 67-79)
 *     branches on `MangaSource.PROCHAN.API` to dispatch between two
 *     distinct flow paths: (1) `downloadChapterStreaming` (lines 138-
 *     240) for ProChan-API mangas — sequential per-image download
 *     with intermediate `DownloadState.InProgress` emissions on each
 *     image; (2) `downloadChapterBatch` (lines 292-361) for all
 *     other sources — same sequential download but with a single
 *     `DownloadState.InProgress` emit per image. Both paths funnel
 *     into the same CBZ-compression-or-loose-paths terminal stage
 *     gated on `dataStoreHelper.useCbzFormatFlow.first()`. LIVE —
 *     load-bearing parametric-branch on source-API for download
 *     semantics; ProChan-specific streaming behavior would need to
 *     be preserved by any future refactor.
 *
 *   • MANGAMELLOPLUS-HEADER-SPECIAL-CASE-LIVE — `downloadImage` lines
 *     252-263 contain a repo-specific header-application special case:
 *     when `repo is MangamelloPlusRepository`, headers are only
 *     applied if the URL contains "mangamello" / "mello" /
 *     "cdn.mangamello.com" substrings (case-insensitive); otherwise
 *     `repo.defaultHeaders` is applied unconditionally. This branch is
 *     preserved verbatim from upstream's Phase 8.14 port baseline and
 *     reflects a real CDN-routing constraint at the MangamelloPlus
 *     source. LIVE — load-bearing for download success against that
 *     specific source's CDN; PRESERVE during any future header-
 *     handling refactor.
 *
 *   • CBZ-DOUBLET-CONSUMER-PARTIAL — the ctor injects BOTH
 *     `cbzManager: CbzManager` AND `optimizedCbzManager: OptimizedCbzManager`,
 *     but ONLY `optimizedCbzManager.createCbzParallel(...)` is called in
 *     the body (twice: line 186 in streaming path, line 318 in batch
 *     path). The `cbzManager` ctor parameter has NO body call site —
 *     it is INJECT-ONLY-DEAD. This is a candidate for ctor-prune in a
 *     future depprune cluster (analogous to Phase 9.x.homevm.depprune
 *     Task #432 which dropped HomeViewModel.settingsRepo ctor-dep).
 *     OBSERVATION — NOT acted on in this §253-postscript sweep (scope
 *     is documentation only), but FLAGGED for future cluster as a
 *     low-risk ctor-arg-prune target. PlatformModule.android.kt:161's
 *     binding would also drop the corresponding `get()` lookup.
 *
 *   • CANCELLATION-FILESYSTEM-CLEANUP-LIVE — both download paths
 *     (streaming lines 202-206+228-233, batch lines 329-332+351-355)
 *     handle `CancellationException` by deleting all partially-
 *     downloaded image paths via `paths.forEach { File(it).delete() }`
 *     AND updating the `chapterDownloadDao` to FAILED state AND
 *     re-throwing. The outer `.catch { e -> ... }` block (lines 234-
 *     240+356-361) catches non-cancellation exceptions and emits
 *     `DownloadState.Error`. LIVE — load-bearing for download-cancel
 *     idempotency contract (no orphan files in chapter dir after
 *     cancellation). PRESERVE — invariant of the WorkManager-backed
 *     cancel surface.
 *
 *   • HISTORICAL OOM-FALLBACK — removed by bounded-page remediation. A native
 *     fault or message containing "memory" cannot authorize Complete. Inputs and
 *     any previous archive remain for recovery; explicit typed budget preservation
 *     belongs before codec work, never in this generic exception handler.
 *
 *   • DOWNLOAD-DISPATCHER-RESERVED-NONLIVE — field at line 65
 *     `DOWNLOAD_DISPATCHER = Dispatchers.IO.limitedParallelism(6)`
 *     carries `@Suppress("unused")` AND is wired into `.flowOn(
 *     DOWNLOAD_DISPATCHER)` at line 79 in `downloadChapterC`. The
 *     @Suppress is mechanically incorrect — the dispatcher IS used —
 *     but is preserved as upstream-import-trail noise. OBSERVATION —
 *     candidate for `@Suppress("unused")` removal in a future polish
 *     pass; the build is correct as-is.
 *
 *   • LOCAL-VS-URL-DISPATCH-LIVE — `handleImageSource` lines 81-107
 *     branches between `copyLocalImage` (when the image path is local
 *     filesystem — starts with `/data/`, `file://`, or `local.exists()`)
 *     and `downloadImage` (everything else, treated as URL). LIVE —
 *     load-bearing for the local-image-already-downloaded path
 *     optimization (e.g. re-downloads or interrupted-then-resumed
 *     workflows reusing already-downloaded image bytes).
 *
 *   • CLUSTER258 SOLO-LEAF REGISTER — 1-leaf androidMain SOLO-LEAF
 *     closing the Android-only download chain. Combined-3-tier
 *     coverage: cluster255 (DownloadRepositoryImpl Android-side of 2-
 *     actual fan) + cluster257 (CbzManager + OptimizedCbzManager
 *     doublet) + cluster258 (this file) = COMPLETE-ANDROID-DOWNLOAD-
 *     TIER sweep. The Android-only download SPI is now fully §253-
 *     postscripted. Remaining un-swept :shared/androidMain candidates
 *     per glob enumeration: DownloadWorkerV2.kt (the LIVE upstream
 *     consumer of THIS file via WorkManager wiring) + per-feature
 *     androidMain helpers (notification-tier + WebView-tier).
 *
 *   • CLUSTER259 PIVOT PREDICTION — strongest remaining un-swept
 *     :shared/androidMain candidate is `DownloadWorkerV2.kt` (the
 *     androidx.work CoroutineWorker subclass that injects THIS file
 *     via Koin lazy + drives the actual download flow on the
 *     WorkManager scheduler tier). File-shape symmetric with this
 *     one (androidMain solo-leaf, no expect-decl, Koin-bound).
 *     Cluster259 would close the 4-tier Android download chain
 *     fully: cluster255 (DownloadRepositoryImpl) + cluster257
 *     (CbzManager doublet) + cluster258 (this file) + cluster259
 *     (DownloadWorkerV2) = COMPLETE-ANDROID-DOWNLOAD-SUBSYSTEM sweep.
 *     After cluster259, the §253 wave reaches FULL SATURATION for
 *     the :shared/androidMain download subtree; subsequent clusters
 *     would have to pivot to a new sub-domain (likely
 *     :shared/androidMain notification-tier or :shared platform-
 *     stub object-tier — both narrower than the download chain).
 *
 *   • SATURATION-WATCH — §253 wave has now swept 157 leaves across
 *     258 clusters; clusters 255-258 inclusive have closed the
 *     Android-only download chain at 3 of 4 tiers. Cluster259 will
 *     complete that chain; subsequent campaigns will need a fresh
 *     tier-enumeration scout for non-download-tier androidMain
 *     orphans, or pivot to the much smaller iOS+Desktop platform-
 *     stub register.
 */
