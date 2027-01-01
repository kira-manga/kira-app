package me.manga.kira.sources.runtime

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.sources.contracts.HeaderStore
import me.manga.kira.sources.contracts.HttpExecutor
import me.manga.kira.sources.contracts.SourceBaseUrlProvider
import me.manga.kira.sources.contracts.SourceConfigParser
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.engine.DefaultSourceConfigValidator
import me.manga.kira.sources.engine.DefaultStrategyRegistry
import me.manga.kira.sources.engine.GenericSourceClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Verifies the bundled Azora generic stanza across home, featured, search, details, pages,
 * header-free capture opt-out, locked-chapter filtering, and strategy validation.
 */
class AzoraPilotParityTest {
    private val api = "Azora"
    private val lang = "(AR)"

    private fun azoraConfig(): SourceConfig {
        val doc = (SourceConfigParser.parse(CONFIG_BACKED_SOURCES_JSON) as AppResult.Success).value
        return doc.sources.first { it.api == "Azora" }
    }

    private val base = azoraConfig().baseUrl

    private fun client(
        http: HttpExecutor = MapFakeHttp(azoraResponses(base)),
        headers: HeaderStore = NoopHeaderStore(),
    ) = GenericSourceClient(azoraConfig(), http, headers)

    private fun <T> AppResult<T>.valueOrFail(): T =
        when (this) {
            is AppResult.Success -> value
            is AppResult.Failure -> fail("expected success, got $error")
        }

    @Test
    fun headerFreeSourceNeverReadsTheHeaderStore() =
        runTest {
            var reads = 0
            val recording =
                object : HeaderStore {
                    override suspend fun headersFor(api: String): Map<String, String> {
                        reads++
                        return emptyMap()
                    }

                    override suspend fun save(
                        api: String,
                        headers: Map<String, String>,
                    ) = Unit
                }
            val client = GenericSourceClient(azoraConfig(), MapFakeHttp(azoraResponses(base)), recording)
            client.home(1).valueOrFail()
            client.featured(1).valueOrFail()
            client.search("one piece", 1).valueOrFail()
            assertEquals(0, reads)
        }

    @Test
    fun invalidPersistedBaseUrlFallsBackToSignedDescriptor() =
        runTest {
            val invalidRoomOverride =
                object : SourceBaseUrlProvider {
                    override suspend fun baseUrlFor(api: String): String = "about:about"
                }
            val client =
                GenericSourceClient(
                    config = azoraConfig(),
                    http = MapFakeHttp(azoraResponses(base)),
                    headerStore = NoopHeaderStore(),
                    baseUrlProvider = invalidRoomOverride,
                )

            val home = client.home(1).valueOrFail()

            assertTrue(home.isNotEmpty())
            assertTrue(home.all { it.url.startsWith(base) })
        }

    @Test
    fun lockedChaptersAreHiddenFromDetailsAndHome() =
        runTest {
            val http =
                MapFakeHttp(
                    mapOf(
                        "$base/api/query?page=1&perPage=24&orderBy=lastChapterAddedAt&orderDirection=desc" to
                            LOCKED_QUERY_JSON,
                        "$base/api/post/?postId=lock&includeChapters=true" to DETAIL_LOCKED_JSON,
                    ),
                )
            val client = client(http = http)

            val home = client.home(1).valueOrFail()
            assertEquals(listOf("Chapter 1"), home[0].recentChapters.map { it.number })

            val manga = Manga(api, lang, "t", "$base/api/post/?postId=lock", "", null, emptyList())
            val details = client.details(manga).valueOrFail()
            assertEquals(listOf("Chapter 1", "Chapter 3"), details.chapters.map { it.number })
        }

    @Test
    fun homeMapsItemsRatingsAndRecentChapters() =
        runTest {
            val generic = client().home(1).valueOrFail()
            assertEquals(2, generic.size)
            assertEquals("$base/api/post/?postId=92", generic[0].url)
            assertEquals(EXPECTED_RATING_ONE_PIECE, generic[0].rating)
            assertEquals(0, generic[1].rating)
            assertEquals(listOf("Chapter 1"), generic[0].recentChapters.map { it.number })
            assertEquals("$base/api/chapter?chapterId=85027", generic[0].recentChapters[0].url)
        }

    @Test
    fun searchMapsQueryItems() =
        runTest {
            val generic = client().search("one piece", 1).valueOrFail()
            assertEquals(2, generic.size)
            assertEquals("$base/api/post/?postId=92", generic[0].url)
        }

    @Test
    fun featuredMapsPopularItems() =
        runTest {
            val generic = client().featured(1).valueOrFail()
            assertEquals(2, generic.size)
            assertEquals("$base/api/post/?postId=92", generic[0].url)
        }

    @Test
    fun detailsMapMetadataAndFormattedChapters() =
        runTest {
            val manga = Manga(api, lang, "One Piece", "$base/api/post/?postId=92", "", null, emptyList())
            val generic = client().details(manga).valueOrFail()

            assertEquals("One Piece", generic.title)
            assertEquals("Chapter 1", generic.chapters[0].number)
            assertEquals("Romance Dawn", generic.chapters[0].name)
            assertEquals("Chapter 2", generic.chapters[1].name)
            assertEquals("Chapter 3", generic.chapters[2].number)
            assertEquals("Chapter 3", generic.chapters[2].name)
            assertEquals("$base/api/chapter?chapterId=85027", generic.chapters[0].url)
            assertEquals("Pirates & adventure", generic.description)
            assertEquals("8.0", generic.rating)
            assertEquals(LocalDate(YEAR_2024, 1, DAY_15), generic.chapters[0].date)
            assertEquals(LocalDate(YEAR_2024, 1, DAY_22), generic.chapters[1].date)
        }

    @Test
    fun pagesSortByOrderAndCarryNoDownloadHeaders() =
        runTest {
            val manga = Manga(api, lang, "One Piece", "$base/api/post/?postId=92", "", null, emptyList())
            val chapter = Chapter("Chapter 1", "Romance Dawn", "$base/api/chapter?chapterId=85027", null, false, false)
            val pages = client().pages(manga, chapter).first().valueOrFail()

            assertEquals(
                listOf(
                    "https://storage.azoramoon.com/WP-manga/data/op/1.jpg",
                    "https://storage.azoramoon.com/WP-manga/data/op/2.jpg",
                    "https://storage.azoramoon.com/WP-manga/data/op/3.jpg",
                ),
                pages.map { it.url },
            )
            assertTrue(pages.all { it.headers.isEmpty() })
        }

    @Test
    fun configValidatesUnderTheRealStrategyRegistry() {
        val doc = (SourceConfigParser.parse(CONFIG_BACKED_SOURCES_JSON) as AppResult.Success).value
        val validation = DefaultSourceConfigValidator(DefaultStrategyRegistry()).validate(doc)
        assertTrue(validation.isValid, "pilot config must validate: ${validation.errors}")
    }

    private companion object {
        const val EXPECTED_RATING_ONE_PIECE = 8
        const val YEAR_2024 = 2024
        const val DAY_15 = 15
        const val DAY_22 = 22
    }
}

private const val LOCKED_QUERY_JSON = """
{ "posts": [ { "id": 7, "slug": "lock", "postTitle": "Lock Test",
  "featuredImage": "https://img.azoramoon.com/x.jpg",
  "chapters": [
    { "id": 1, "number": 1, "title": "", "slug": "c1", "createdAt": "2024-01-01T12:00:00Z", "isLocked": false },
    { "id": 2, "number": 2, "title": "", "slug": "c2", "createdAt": "2024-01-02T12:00:00Z", "isLocked": true }
  ] } ] }
"""

private const val DETAIL_LOCKED_JSON = """
{ "post": { "id": 7, "slug": "lock", "postTitle": "Lock Test",
  "featuredImage": "https://img.azoramoon.com/x.jpg",
  "chapters": [
    { "id": 1, "number": 1, "slug": "c1", "createdAt": "2024-01-01T12:00:00Z", "isLocked": false },
    { "id": 2, "number": 2, "slug": "c2", "createdAt": "2024-01-02T12:00:00Z", "isLocked": true },
    { "id": 3, "number": 3, "slug": "c3", "createdAt": "2024-01-03T12:00:00Z", "isLocked": false }
  ] } }
"""

private fun azoraResponses(base: String): Map<String, String> =
    mapOf(
        "$base/api/query?page=1&perPage=24&orderBy=lastChapterAddedAt&orderDirection=desc" to AZORA_QUERY_JSON,
        "$base/api/query?page=1&perPage=24&orderBy=totalViews&orderDirection=desc" to AZORA_QUERY_JSON,
        "$base/api/query?searchTerm=one%20piece&perPage=24" to AZORA_QUERY_JSON,
        "$base/api/post/?postId=92&includeChapters=true" to AZORA_DETAILS_JSON,
        "$base/api/chapter?chapterId=85027" to PAGES_JSON,
    )

private const val PAGES_JSON = """
{
  "chapter": {
    "id": 85027, "slug": "ch-1", "number": 1, "title": "Romance Dawn", "mangaPostId": 92,
    "chapterStatus": "PUBLIC", "price": 0, "isLockedByCoins": false, "isPermanentlyLocked": false,
    "images": [
      { "id": 2, "url": "https://storage.azoramoon.com/WP-manga/data/op/2.jpg", "order": 2 },
      { "id": 1, "url": "https://storage.azoramoon.com/WP-manga/data/op/1.jpg", "order": 1 },
      { "id": 3, "url": "https://storage.azoramoon.com/WP-manga/data/op/3.jpg", "order": 3 }
    ]
  },
  "nextChapter": null, "previousChapter": null
}
"""
