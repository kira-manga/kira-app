package me.manga.kira.data.repository

import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.dispatchers.DispatcherProvider
import me.manga.kira.core.result.AppResult
import me.manga.kira.core.storage.SharedPrefsHelper
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.filters.FilterControlType
import me.manga.kira.domain.model.filters.FilterOption
import me.manga.kira.domain.model.filters.FilterSelections
import me.manga.kira.domain.model.filters.SourceFilter
import me.manga.kira.domain.model.home.FeaturedManga
import me.manga.kira.domain.model.home.HomeFeedItem
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.sources.contracts.MangaSourceClient
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import me.manga.kira.presentation.features.repo_settings.domain.SourcesRepository as LegacySourcesRepository

/**
 * Config-driven filter routing tests: config-backed filtered search routes to the generic client,
 * sources absent from the active catalog fail closed, and filter descriptors come solely from the
 * active catalog stanza.
 */
class GenericFilterRoutingTest {
    private val api = "FilterRouted"

    private val testDispatchers =
        object : DispatcherProvider {
            override val main: CoroutineDispatcher get() = Dispatchers.Unconfined
            override val mainImmediate: CoroutineDispatcher get() = Dispatchers.Unconfined
            override val default: CoroutineDispatcher get() = Dispatchers.Unconfined
            override val io: CoroutineDispatcher get() = Dispatchers.Unconfined
            override val unconfined: CoroutineDispatcher get() = Dispatchers.Unconfined
        }

    private fun legacySources(dao: StatefulSourcesDao) =
        LegacySourcesRepository(
            sourcesDao = dao,
            prefs = SharedPrefsHelper(MapSettings()),
        )

    private fun enabledRow() = sourceRow(api, baseUrl = "https://filter.test", isEnabled = true)

    private fun selections(vararg pairs: Pair<String, List<String>>) = FilterSelections(mapOf(*pairs))

    @Test
    fun configBackedFilteredSearchRoutesToGenericClientWithSelections() =
        runTest {
            val client = RecordingGenericClient(api)
            val search =
                SearchRepositoryImpl(
                    sourcesRepository = legacySources(StatefulSourcesDao(listOf(enabledRow()))),
                    dispatchers = testDispatchers,
                    sourceRegistry = PilotRegistry(piloted = setOf(api), client = { client }),
                )

            val picked = selections("sort" to listOf("views"), "genres" to listOf("action", "drama"))
            val result = search.searchSource("query", picked)

            val items = (result as? AppResult.Success)?.value ?: fail("expected generic success, got $result")
            assertEquals(listOf("GENERIC"), items.map { it.title })
            assertEquals(picked, client.lastFilters)
            assertEquals("query", client.lastQuery)
        }

    @Test
    fun sourceAbsentFromCatalogRejectsSearch() =
        runTest {
            val dao = StatefulSourcesDao(listOf(enabledRow()))
            val legacy = legacySources(dao)
            legacy.updateActiveByApi(api)
            val search =
                SearchRepositoryImpl(
                    sourcesRepository = legacy,
                    dispatchers = testDispatchers,
                    sourceRegistry = PilotRegistry(piloted = emptySet()),
                )

            val result =
                search.searchSource(
                    "q",
                    selections("sort" to listOf("Latest"), "genres" to listOf("Action", "Drama")),
                )
            assertTrue(result is AppResult.Failure)
        }

    @Test
    fun sourceAbsentFromCatalogHasNoFilterSurface() =
        runTest {
            val dao = StatefulSourcesDao(listOf(enabledRow()))
            val legacy = legacySources(dao)
            legacy.updateActiveByApi(api)
            val home =
                HomeFeedRepositoryImpl(
                    sourcesRepository = legacy,
                    dispatchers = testDispatchers,
                    sourceRegistry = PilotRegistry(piloted = emptySet()),
                )

            val result = home.loadSourceFilters()

            assertTrue(result is AppResult.Failure)
        }

    @Test
    fun configBackedSourceFiltersComeFromDescriptorAndAbsenceMeansPlainSearchOnly() =
        runTest {
            val declared =
                listOf(
                    SourceFilter(
                        id = "genres",
                        label = "Genres",
                        type = FilterControlType.MULTISELECT,
                        options = listOf(FilterOption("action", "Action")),
                    ),
                )

            fun home(descriptors: Map<String, RuntimeSourceDescriptor>) =
                HomeFeedRepositoryImpl(
                    sourcesRepository = legacySources(StatefulSourcesDao(listOf(enabledRow()))),
                    dispatchers = testDispatchers,
                    sourceRegistry =
                        PilotRegistry(
                            piloted = setOf(api),
                            descriptors = descriptors,
                            client = { RecordingGenericClient(it) },
                        ),
                )

            val withFilters = home(mapOf(api to fakeDescriptor(api).copy(filters = declared)))
            assertEquals(declared, (withFilters.loadSourceFilters() as AppResult.Success).value)

            val withoutFilters = home(mapOf(api to fakeDescriptor(api)))
            assertEquals(emptyList(), (withoutFilters.loadSourceFilters() as AppResult.Success).value)
        }

    private class RecordingGenericClient(
        override val api: String,
    ) : MangaSourceClient {
        var lastQuery: String? = null
        var lastFilters: FilterSelections? = null

        private fun item() =
            HomeFeedItem(
                api = api,
                language = "(AR)",
                title = "GENERIC",
                url = "https://filter.test/m/1",
                coverUrl = "",
                rating = null,
                genres = emptyList(),
                recentChapters = emptyList(),
            )

        override suspend fun home(page: Int): AppResult<List<HomeFeedItem>> = AppResult.Success(listOf(item()))

        override suspend fun featured(page: Int): AppResult<List<FeaturedManga>> = AppResult.Success(emptyList())

        override suspend fun search(
            query: String,
            page: Int,
            filters: FilterSelections,
        ): AppResult<List<HomeFeedItem>> {
            lastQuery = query
            lastFilters = filters
            return AppResult.Success(listOf(item()))
        }

        override suspend fun details(manga: Manga): AppResult<MangaDetails> = error("not exercised")

        override fun pages(
            manga: Manga,
            chapter: Chapter,
        ): Flow<AppResult<List<Page>>> = flowOf(AppResult.Success(emptyList()))
    }
}
