package me.manga.kira.presentation.features.download.ui.test2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.manga.kira.core.cbz.OptimizedCbzManager
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.util.heap.DeviceTier
import me.manga.kira.domain.service.FileService
import me.manga.kira.platform.device.DeviceTierProbe
import me.manga.kira.platform.media.AndroidPageMediaInspector
import me.manga.kira.presentation.features.download.data.DownloadState
import me.manga.kira.presentation.features.download.data.DownloadingState
import me.manga.kira.presentation.features.download.domain.ChapterDownloadArchive
import me.manga.kira.presentation.features.download.domain.ChapterDownloadPersistence
import me.manga.kira.presentation.features.download.domain.ChapterDownloadService
import me.manga.kira.presentation.features.download.domain.clean.DownloadHttpStatusFailure
import me.manga.kira.presentation.features.download.domain.clean.DownloadPage
import me.manga.kira.presentation.features.download.domain.clean.PageDownloadTransfer
import me.manga.kira.presentation.features.library.domain.LibraryRepository
import okio.IOException
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [TEST_SDK], application = DownloadLocaleTestApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChapterDownloadServiceConcurrencyAndResumeTest {
    @Test
    fun boundedFourWayParallelismPreservesOrderAndMonotonicProgress() =
        serviceCase { storage, rows ->
            val inFlight = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val fourInFlight = CompletableDeferred<Unit>()
            val pages = List(PARALLEL_PAGE_COUNT) { DownloadPage("https://images.example/p/$it.png", emptyMap()) }
            val client =
                HttpClient(
                    MockEngine { request ->
                        val active = inFlight.incrementAndGet()
                        maxConcurrent.accumulateAndGet(active, ::maxOf)
                        if (active >= EXPECTED_CONCURRENCY) fourInFlight.complete(Unit)
                        try {
                            val index = pageIndexFromPath(request.url.encodedPath)
                            if (index < EXPECTED_CONCURRENCY) {
                                withTimeout(BARRIER_TIMEOUT_MS) { fourInFlight.await() }
                            }
                            // Reverse delay so higher-index pages finish earlier than lower-index pages.
                            delay((PARALLEL_PAGE_COUNT - index) * STAGGER_DELAY_MS)
                            respond(PAGE_PNG, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    },
                )
            try {
                val service = createService(storage, rows, client)
                val claim = assertNotNull(rows.artifacts.claim(rows.download()))
                val states = service.downloadChapterC(rows.original.saved, pages, claim).toList()
                assertTrue(rows.artifacts.settle(claim, retainFailedPages = true))

                assertEquals(EXPECTED_CONCURRENCY, maxConcurrent.get())
                val progressCounts = states.filterIsInstance<DownloadState.InProgress>().map { it.downloadedImages }
                assertEquals((1..PARALLEL_PAGE_COUNT).toList(), progressCounts)
                val complete = assertIs<DownloadState.Complete>(states.last())
                val expectedPaths = storage.imagePaths(rows.original.saved.id, PARALLEL_PAGE_COUNT)
                assertEquals(expectedPaths, complete.localPaths)
                storage.assertImages(expectedPaths)
                val chapterDir = File(storage.mangaDirectory, "chapter_${rows.original.saved.id}")
                assertFalse(File(chapterDir, RESUME_MANIFEST_NAME).exists())
            } finally {
                client.close()
            }
        }

    @Test
    fun midChapterCancellationPropagatesWithoutTerminalState() =
        serviceCase { storage, rows ->
            val started = AtomicInteger(0)
            val gateReached = CompletableDeferred<Unit>()
            val releaseGate = CompletableDeferred<Unit>()
            val pages = List(PARALLEL_PAGE_COUNT) { DownloadPage("https://images.example/c/$it.png", emptyMap()) }
            val client =
                HttpClient(
                    MockEngine {
                        if (started.incrementAndGet() >= EXPECTED_CONCURRENCY) {
                            gateReached.complete(Unit)
                            releaseGate.await()
                        }
                        respond(PAGE_PNG, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                    },
                )
            try {
                val service = createService(storage, rows, client)
                val claim = assertNotNull(rows.artifacts.claim(rows.download()))
                val states = CopyOnWriteArrayList<DownloadState>()
                coroutineScope {
                    val job =
                        async {
                            service.downloadChapterC(rows.original.saved, pages, claim).collect { states += it }
                        }
                    withTimeout(BARRIER_TIMEOUT_MS) { gateReached.await() }
                    job.cancel()
                    assertFailsWith<CancellationException> { job.await() }
                }
                releaseGate.complete(Unit)
                assertTrue(rows.artifacts.settle(claim, requeue = true, retainFailedPages = false))
                assertTrue(states.none { it is DownloadState.Complete || it is DownloadState.Error })
            } finally {
                releaseGate.complete(Unit)
                client.close()
            }
        }

    @Test
    fun retriesTransientIoAndTimeoutWithoutRetryingHttpStatusFailures() =
        serviceCase { storage, rows ->
            val ioAttempts = AtomicInteger(0)
            val ioStates =
                runSinglePageDownload(storage, rows, "https://images.example/io/0.png") {
                    val attempt = ioAttempts.incrementAndGet()
                    if (attempt < RETRY_MAX_ATTEMPTS) throw IOException("transient reset #$attempt")
                    respond(PAGE_PNG, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                }
            assertIs<DownloadState.Complete>(ioStates.last())
            assertEquals(RETRY_MAX_ATTEMPTS, ioAttempts.get())

            val timeoutAttempts = AtomicInteger(0)
            val timeoutStates =
                runSinglePageDownload(storage, rows, "https://images.example/timeout/0.png") { request ->
                    val attempt = timeoutAttempts.incrementAndGet()
                    if (attempt < RETRY_MAX_ATTEMPTS) {
                        throw HttpRequestTimeoutException(request.url.toString(), TIMEOUT_MILLIS)
                    }
                    respond(PAGE_PNG, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                }
            assertIs<DownloadState.Complete>(timeoutStates.last())
            assertEquals(RETRY_MAX_ATTEMPTS, timeoutAttempts.get())

            val httpAttempts = AtomicInteger(0)
            val httpStates =
                runSinglePageDownload(storage, rows, "https://images.example/http/0.png") {
                    httpAttempts.incrementAndGet()
                    respond("not found", HttpStatusCode.NotFound)
                }
            val error = assertIs<DownloadState.Error>(httpStates.last())
            assertEquals(
                HttpStatusCode.NotFound.value,
                assertIs<DownloadHttpStatusFailure>(error.exception).httpStatusCode,
            )
            assertEquals(1, httpAttempts.get())
        }

    @Test
    fun resumesVerifiedPartialPagesAndRejectsCorruptOrDuplicateCandidates() =
        serviceCase { storage, rows ->
            val pages = List(RESUME_PAGE_COUNT) { DownloadPage("https://images.example/r/$it.png", emptyMap()) }
            val chapterDir = File(storage.mangaDirectory, "chapter_${rows.original.saved.id}")

            val firstClient =
                HttpClient(
                    MockEngine { request ->
                        val index = pageIndexFromPath(request.url.encodedPath)
                        if (index < RESUMED_VALID_COUNT) {
                            respond(PAGE_PNG, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                        } else {
                            respond("server error", HttpStatusCode.InternalServerError)
                        }
                    },
                )
            try {
                val service = createService(storage, rows, firstClient, pageConcurrency = 1)
                val firstClaim = assertNotNull(rows.artifacts.claim(rows.download()))
                val firstStates = service.downloadChapterC(rows.original.saved, pages, firstClaim).toList()
                assertIs<DownloadState.Error>(firstStates.last())
                assertTrue(rows.artifacts.settle(firstClaim, retainFailedPages = true))
                assertTrue(File(chapterDir, RESUME_MANIFEST_NAME).isFile)
                assertTrue(File(chapterDir, "image_0.png").isFile)
                assertTrue(File(chapterDir, "image_1.png").isFile)
            } finally {
                firstClient.close()
            }

            // Plant a corrupt page at index 2 and ambiguous duplicate extensions at index 3.
            File(chapterDir, "image_2.png").writeBytes("corrupt-not-png".encodeToByteArray())
            File(chapterDir, "image_3.png").writeBytes(PAGE_PNG)
            File(chapterDir, "image_3.jpg").writeBytes(PAGE_PNG)

            val retriedIndices = CopyOnWriteArrayList<Int>()
            val retryClient =
                HttpClient(
                    MockEngine { request ->
                        val index = pageIndexFromPath(request.url.encodedPath)
                        retriedIndices += index
                        respond(PAGE_PNG, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                    },
                )
            try {
                val retryClaim = assertNotNull(rows.artifacts.retry(rows.download()))
                val service = createService(storage, rows, retryClient)
                val retryStates = service.downloadChapterC(rows.original.saved, pages, retryClaim).toList()
                assertTrue(rows.artifacts.settle(retryClaim, retainFailedPages = true))

                val complete = assertIs<DownloadState.Complete>(retryStates.last())
                val expectedPaths = storage.imagePaths(rows.original.saved.id, RESUME_PAGE_COUNT)
                assertEquals(expectedPaths, complete.localPaths)
                assertEquals(listOf(CORRUPT_PAGE_INDEX, DUPLICATE_PAGE_INDEX), retriedIndices.sorted())
                storage.assertImages(expectedPaths)
                assertFalse(File(chapterDir, RESUME_MANIFEST_NAME).exists())
            } finally {
                retryClient.close()
            }
        }

    private suspend fun runSinglePageDownload(
        storage: CancellationFixtureStorage,
        rows: DownloadWorkerCancellationRows,
        pageUrl: String,
        handler: io.ktor.client.engine.mock.MockRequestHandler,
    ): List<DownloadState> {
        rows.realDao.updateStateAndProgress(rows.original.saved.id, DownloadingState.QUEUED, 0, null)
        val client = HttpClient(MockEngine(handler))
        return try {
            val pages = listOf(DownloadPage(pageUrl, emptyMap()))
            val service = createService(storage, rows, client)
            val claim = assertNotNull(rows.artifacts.claim(rows.download()))
            val states = service.downloadChapterC(rows.original.saved, pages, claim).toList()
            assertTrue(rows.artifacts.settle(claim, retainFailedPages = true))
            states
        } finally {
            client.close()
        }
    }

    private fun pageIndexFromPath(encodedPath: String): Int {
        val fileName = encodedPath.substringAfterLast('/')
        return fileName.substringBefore('.').toInt()
    }

    private fun createService(
        storage: CancellationFixtureStorage,
        rows: DownloadWorkerCancellationRows,
        client: HttpClient,
        pageConcurrency: Int = EXPECTED_CONCURRENCY,
    ): ChapterDownloadService {
        val files = FileService(storage.fileSystem)
        val library =
            LibraryRepository(
                mangaDao = rows.db.mangaDao(),
                chapterDao = rows.db.chapterDao(),
                libraryDeo = rows.db.libraryDeo(),
                metadata = DownloadFixtureUnusedCoverMetadata,
                fileService = files,
            )
        val deviceTier =
            object : DeviceTierProbe {
                override fun detect(): DeviceTier = DeviceTier.LOW
            }
        return ChapterDownloadService(
            context = storage.context,
            persistence = ChapterDownloadPersistence(library, rows.db.notificationDao(), rows.realDao, files),
            pageTransfer =
                PageDownloadTransfer(
                    httpClient = client,
                    mediaInspector = AndroidPageMediaInspector(),
                    hostTrust = SourceHostTrust { _, host -> host == "images.example" },
                ),
            archive = ChapterDownloadArchive(OptimizedCbzManager(storage.context, deviceTier), storage.settings),
            artifacts = rows.artifacts,
            pageConcurrency = pageConcurrency,
        )
    }

    private fun serviceCase(block: suspend (CancellationFixtureStorage, DownloadWorkerCancellationRows) -> Unit) =
        runBlocking {
            check(GlobalContext.getOrNull() == null) { "Refusing to replace another test's global Koin" }
            CancellationFixtureStorage(RuntimeEnvironment.getApplication()).use { storage ->
                DownloadWorkerCancellationRows(storage, NativeCommitGate()).use { rows ->
                    withTimeout(CASE_TIMEOUT_MS) {
                        rows.seed()
                        storage.settings.setUseCbzFormat(false)
                        block(storage, rows)
                    }
                }
            }
        }
}

private const val TEST_SDK = 35
private const val CASE_TIMEOUT_MS = 60_000L
private const val BARRIER_TIMEOUT_MS = 10_000L
private const val EXPECTED_CONCURRENCY = 4
private const val PARALLEL_PAGE_COUNT = 8
private const val STAGGER_DELAY_MS = 15L
private const val RETRY_MAX_ATTEMPTS = 3
private const val TIMEOUT_MILLIS = 5_000L
private const val RESUME_PAGE_COUNT = 4
private const val RESUMED_VALID_COUNT = 2
private const val CORRUPT_PAGE_INDEX = 2
private const val DUPLICATE_PAGE_INDEX = 3
private const val RESUME_MANIFEST_NAME = ".resume-manifest.json"
