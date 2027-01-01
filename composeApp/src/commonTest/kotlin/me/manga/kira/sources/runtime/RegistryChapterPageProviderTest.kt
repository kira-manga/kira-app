package me.manga.kira.sources.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.downloads.DownloadedChapter
import me.manga.kira.domain.model.filters.FilterSelections
import me.manga.kira.domain.model.home.FeaturedManga
import me.manga.kira.domain.model.home.HomeFeedItem
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.presentation.features.download.domain.clean.DownloadHeaderPolicy
import me.manga.kira.presentation.features.download.domain.clean.HeaderRefreshRules
import me.manga.kira.sources.contracts.MangaSourceClient
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.UpdateState
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * Proves the download routing seam ([RegistryChapterPageProvider]): config-backed sources route
 * exclusively through [SourceRegistry], headers are preserved, and absent/failing sources fail closed.
 */
class RegistryChapterPageProviderTest {
    private val genericPages =
        listOf(
            Page(
                url = "https://gcdn.test/p1.webp",
                headers = mapOf("X-Generic" to "1", "Referer" to "https://azora.test"),
            ),
            Page(
                url = "https://gcdn.test/p2.webp",
                headers = mapOf("X-Generic" to "1", "Referer" to "https://azora.test"),
            ),
        )

    private class FakeUpdateManager(
        document: SourceConfigDocument,
    ) : SourceUpdateManager {
        private val _state =
            MutableStateFlow<UpdateState>(UpdateState.Active(document.revision, UpdateState.Origin.BUNDLED))
        override val state: StateFlow<UpdateState> = _state.asStateFlow()
        override val acceptedDocument = MutableStateFlow(document)

        override fun activeDocument(): SourceConfigDocument = acceptedDocument.value

        override suspend fun refresh(): AppResult<SourceConfigDocument> = AppResult.Success(activeDocument())
    }

    private class StubGenericPagesClient(
        override val api: String,
        private val pages: List<Page>,
        private val failure: AppError? = null,
        private val cancellation: CancellationException? = null,
    ) : MangaSourceClient {
        private fun <T> result(value: T): AppResult<T> =
            failure
                ?.let { AppResult.Failure(it) }
                ?: AppResult.Success(value)

        override suspend fun home(page: Int): AppResult<List<HomeFeedItem>> = result(emptyList())

        override suspend fun featured(page: Int): AppResult<List<FeaturedManga>> = result(emptyList())

        override suspend fun search(
            query: String,
            page: Int,
            filters: FilterSelections,
        ): AppResult<List<HomeFeedItem>> = result(emptyList())

        override suspend fun details(manga: Manga): AppResult<MangaDetails> = AppResult.Failure(AppError.Network.Http(0))

        override fun pages(
            manga: Manga,
            chapter: Chapter,
        ): Flow<AppResult<List<Page>>> =
            flow {
                cancellation?.let { throw it }
                emit(result(pages))
            }
    }

    private fun genericDoc(api: String) =
        SourceConfigDocument(
            schemaVersion = 1,
            sources =
                listOf(
                    SourceConfig(api = api, language = "ar", baseUrl = "https://azora.test", engine = "generic"),
                ),
        )

    private fun registry(
        document: SourceConfigDocument = genericDoc("Azora"),
        genericFailing: Boolean = false,
    ) = DefaultSourceRegistry(
        updateManager = FakeUpdateManager(document),
        genericClientFactory = { config ->
            StubGenericPagesClient(
                api = config.api,
                pages = genericPages,
                failure = if (genericFailing) AppError.Network.Http(HTTP_FORBIDDEN) else null,
            )
        },
    )

    @Test
    fun downloadHeaderPolicyTracksCurrentCatalogAndDoesNotFallBackToAnotherSource() {
        val document = genericDoc("Azora")
        val original = document.sources.single().copy(headers = mapOf("Referer" to "https://azora.test"))
        val updates = FakeUpdateManager(document.copy(sources = listOf(original)))
        val provider =
            RegistryChapterPageProvider(DefaultSourceRegistry(updates) { StubGenericPagesClient(it.api, genericPages) })
        assertEquals(DownloadHeaderPolicy(true, original.headers), provider.headerPolicy("Azora"))
        updates.acceptedDocument.value = document.copy(sources = listOf(original.copy(usesCapturedHeaders = false)))
        assertEquals(DownloadHeaderPolicy(false, original.headers), provider.headerPolicy("Azora"))
        assertEquals(DownloadHeaderPolicy(), provider.headerPolicy("absent"))
        updates.acceptedDocument.value = document.copy(sources = listOf(original.copy(siteState = "UNDER_MAINTENANCE")))
        assertEquals(DownloadHeaderPolicy(), provider.headerPolicy("Azora"))
        updates.acceptedDocument.value = document.copy(sources = listOf(original.copy(lifecycle = "retired")))
        assertEquals(DownloadHeaderPolicy(), provider.headerPolicy("Azora"))
    }

    @Test
    fun pilotedDownloadUsesGenericClientAndPreservesPerPageHeaders() =
        runTest {
            val provider = RegistryChapterPageProvider(registry())

            val pages =
                provider.pagesOrNull(
                    api = "Azora",
                    mangaUrl = "https://azora.test/m/1",
                    mangaLanguage = "ar",
                    chapterUrl = "https://azora.test/m/1/c/1",
                )

            assertEquals(listOf("https://gcdn.test/p1.webp", "https://gcdn.test/p2.webp"), pages?.map { it.url })
            assertEquals(mapOf("X-Generic" to "1", "Referer" to "https://azora.test"), pages?.first()?.headers)
        }

    @Test
    fun nonConfigSourceFailsClosedWithoutFallback() =
        runTest {
            val provider = RegistryChapterPageProvider(registry())

            assertFailsWith<GenericPagesFailedException> {
                provider.pagesOrNull("Other", "https://other.test/m/1", "ar", "https://other.test/m/1/c/1")
            }
        }

    @Test
    fun configBackedGenericFailureThrowsWithHttpStatus() =
        runTest {
            val provider = RegistryChapterPageProvider(registry(genericFailing = true))

            val failure =
                assertFailsWith<GenericPagesFailedException> {
                    provider.pagesOrNull("Azora", "https://azora.test/m/1", "ar", "https://azora.test/m/1/c/1")
                }
            assertEquals(HTTP_FORBIDDEN, failure.httpStatusCode)
            assertEquals(
                DownloadedChapter.CLOUDFLARE_CHALLENGE_SENTINEL,
                HeaderRefreshRules.persistedFailureMessage(failure),
            )
        }

    @Test
    fun configBackedEmptyGenericPagesThrows() =
        runTest {
            val emptyRegistry =
                DefaultSourceRegistry(
                    updateManager = FakeUpdateManager(genericDoc("Azora")),
                    genericClientFactory = { StubGenericPagesClient(it.api, pages = emptyList()) },
                )
            val provider = RegistryChapterPageProvider(emptyRegistry)

            assertFailsWith<GenericPagesFailedException> {
                provider.pagesOrNull("Azora", "https://azora.test/m/1", "ar", "https://azora.test/m/1/c/1")
            }
        }

    @Test
    fun retainedHttpStatusOverridesChallengeTextInTheChapterUrl() =
        runTest {
            for (status in TEST_HTTP_STATUSES) {
                val error = AppError.Network.Http(status)
                val provider = providerWithFailure(error)
                val chapter = "https://azora.test/cloudflare/statusCode=403/c/1"
                val failure =
                    assertFailsWith<GenericPagesFailedException> {
                        provider.pagesOrNull("Azora", "https://azora.test/m/1", "ar", chapter)
                    }
                val message = "generic pages() failed for api=Azora chapter=$chapter: $error"
                assertEquals(status, failure.httpStatusCode)
                assertEquals(message, failure.message)
                val expected =
                    if (status == HTTP_NOT_FOUND || status == HTTP_INTERNAL_ERROR) {
                        message
                    } else {
                        DownloadedChapter.CLOUDFLARE_CHALLENGE_SENTINEL
                    }
                assertEquals(expected, HeaderRefreshRules.persistedFailureMessage(failure))
            }
            assertNull(GenericPagesFailedException("existing message-only caller").httpStatusCode)
        }

    @Test
    fun typedAndThrownCancellationCannotBecomeGenericDownloadFailure() =
        runTest {
            val cancelled = CancellationException("HTTP 403 Cloudflare")
            val providers =
                listOf(
                    providerWithFailure(AppError.Cancelled(cancelled)),
                    providerWithFailure(cancellation = cancelled),
                )
            for (provider in providers) {
                assertSame(
                    cancelled,
                    assertFailsWith<CancellationException> {
                        provider.pagesOrNull("Azora", "https://azora.test/m/1", "ar", "https://azora.test/m/1/c/1")
                    },
                )
            }
            assertFailsWith<CancellationException> {
                providerWithFailure(AppError.Cancelled()).pagesOrNull(
                    "Azora",
                    "https://azora.test/m/1",
                    "ar",
                    "https://azora.test/m/1/c/1",
                )
            }
        }

    private fun providerWithFailure(
        failure: AppError? = null,
        cancellation: CancellationException? = null,
    ) = RegistryChapterPageProvider(
        DefaultSourceRegistry(
            updateManager = FakeUpdateManager(genericDoc("Azora")),
            genericClientFactory = { StubGenericPagesClient(it.api, genericPages, failure, cancellation) },
        ),
    )

    private companion object {
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
        const val HTTP_INTERNAL_ERROR = 500
        val TEST_HTTP_STATUSES = listOf(403, 429, 503, 520, 521, 522, 523, 524, 404, 500)
    }
}
