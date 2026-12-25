package me.manga.kira.presentation.features.webview.ui.viewmodel

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.error.AppError
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.filters.FilterSelections
import me.manga.kira.domain.model.home.FeaturedManga
import me.manga.kira.domain.model.home.HomeFeedItem
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.sources.contracts.MangaSourceClient
import me.manga.kira.sources.contracts.SourceRegistry
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import me.manga.kira.sources.contracts.model.SourceCatalogSnapshot
import me.manga.kira.sources.runtime.SourceHeaderPersistence
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WebViewViewModelTest {
    @Test
    fun refusesSavingSourceBHostCookiesUnderSourceA() =
        runTest {
            val stored = mutableMapOf<String, Map<String, String>>()
            val vm = createViewModel(StandardTestDispatcher(testScheduler), stored)

            assertFalse(
                vm.persistHeaders(
                    headers = mapOf("Cookie" to "cf_clearance=from-b", "User-Agent" to "UA-1"),
                    api = "source-a",
                    sourceUrl = "https://source-b.example/challenge",
                ),
            )
            assertNull(stored["source-a"])
            assertFalse(
                vm.persistHeaders(
                    headers = mapOf("Cookie" to "cf=x"),
                    api = "",
                    sourceUrl = "https://source-a.example/challenge",
                ),
            )
            assertFalse(
                vm.persistHeaders(
                    headers = mapOf("Cookie" to "cf=x"),
                    api = "unknown-source",
                    sourceUrl = "https://source-a.example/challenge",
                ),
            )
        }

    @Test
    fun persistsHeadersWhenSourceIsRegisteredAndOwnsHost() =
        runTest {
            val stored = mutableMapOf<String, Map<String, String>>()
            val vm = createViewModel(StandardTestDispatcher(testScheduler), stored)

            assertTrue(
                vm.persistHeaders(
                    headers = mapOf("Cookie" to "cf_clearance=from-a", "User-Agent" to "UA-1"),
                    api = "source-a",
                    sourceUrl = "https://cdn.source-a.example/challenge",
                ),
            )
            assertEquals(
                mapOf("Cookie" to "cf_clearance=from-a", "User-Agent" to "UA-1"),
                stored["source-a"],
            )
        }

    private fun createViewModel(
        dispatcher: CoroutineDispatcher,
        stored: MutableMap<String, Map<String, String>>,
    ): WebViewViewModel {
        val persistence =
            SourceHeaderPersistence(
                readHeaders = { stored[it] },
                writeHeaders = { api, headers ->
                    stored[api] = headers
                    true
                },
                ioDispatcher = dispatcher,
            )
        val trust =
            SourceHostTrust { api, host ->
                when (api) {
                    "source-a" -> host == "source-a.example" || host.endsWith(".source-a.example")
                    "source-b" -> host == "source-b.example" || host.endsWith(".source-b.example")
                    else -> false
                }
            }
        return WebViewViewModel(persistence, FakeRegistry(setOf("source-a", "source-b")), trust)
    }

    private class FakeRegistry(
        private val registeredApis: Set<String>,
    ) : SourceRegistry {
        override val catalog: Flow<SourceCatalogSnapshot> = emptyFlow()

        override fun get(api: String): MangaSourceClient? =
            if (api in registeredApis) StubClient(api) else null

        override fun isConfigBacked(api: String): Boolean = api in registeredApis

        override fun descriptor(api: String): RuntimeSourceDescriptor? = null

        override fun genericDescriptors(): List<RuntimeSourceDescriptor> = emptyList()
    }

    private class StubClient(
        override val api: String,
    ) : MangaSourceClient {
        override suspend fun home(page: Int): AppResult<List<HomeFeedItem>> = AppResult.Success(emptyList())

        override suspend fun featured(page: Int): AppResult<List<FeaturedManga>> = AppResult.Success(emptyList())

        override suspend fun search(
            query: String,
            page: Int,
            filters: FilterSelections,
        ): AppResult<List<HomeFeedItem>> = AppResult.Success(emptyList())

        override suspend fun details(manga: Manga): AppResult<MangaDetails> =
            AppResult.Failure(AppError.Network.Http(0))

        override fun pages(
            manga: Manga,
            chapter: Chapter,
        ): Flow<AppResult<List<Page>>> = emptyFlow()
    }
}
