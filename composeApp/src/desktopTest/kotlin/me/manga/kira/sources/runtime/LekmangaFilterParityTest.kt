package me.manga.kira.sources.runtime

import kotlinx.coroutines.test.runTest
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.filters.FilterSelections
import me.manga.kira.sources.contracts.HeaderStore
import me.manga.kira.sources.contracts.HttpExecutor
import me.manga.kira.sources.contracts.SourceConfigParser
import me.manga.kira.sources.contracts.SourceRequest
import me.manga.kira.sources.contracts.SourceResponse
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.engine.GenericSourceClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Lekmanga filter request parity for the bundled generic stanza (`vars[wp-manga-genre]`,
 * `vars[meta_key]`, and plain madara search).
 */
class LekmangaFilterParityTest {
    private class RecordingHttp : HttpExecutor {
        val requests = mutableListOf<SourceRequest>()

        override suspend fun execute(request: SourceRequest): SourceResponse {
            requests += request
            return SourceResponse(status = HTTP_OK, body = "<html></html>")
        }
    }

    private object NoHeaders : HeaderStore {
        override suspend fun headersFor(api: String): Map<String, String> = emptyMap()

        override suspend fun save(
            api: String,
            headers: Map<String, String>,
        ) = Unit
    }

    private fun lekmangaConfig(): SourceConfig {
        val document =
            when (val parsed = SourceConfigParser.parse(CONFIG_BACKED_SOURCES_JSON)) {
                is AppResult.Success -> parsed.value
                is AppResult.Failure -> fail("bundled document must parse: ${parsed.error}")
            }
        return document.sources.firstOrNull { it.api == "Lekmanga" } ?: fail("Lekmanga stanza missing")
    }

    @Test
    fun stanzaDeclaresGenresAndSortFilterOptions() {
        val stanzaGenres =
            lekmangaConfig().filters.firstOrNull { it.id == "genres" }
                ?: fail("Lekmanga stanza must declare the genres filter")
        assertTrue(stanzaGenres.options.size > MIN_GENRE_COUNT)
        assertTrue(stanzaGenres.options.all { it.value.isNotBlank() })
        assertTrue(stanzaGenres.options.all { it.label.isEmpty() || it.label == it.value })

        val stanzaSort =
            lekmangaConfig().filters.firstOrNull { it.id == "sort" }
                ?: fail("Lekmanga stanza must declare the sort filter")
        assertEquals(setOf("_latest_update", "_wp_manga_views"), stanzaSort.options.map { it.value }.toSet())
    }

    @Test
    fun sortPlusGenreSelectionProducesExpectedFormBody() =
        runTest {
            val http = RecordingHttp()
            val client = GenericSourceClient(lekmangaConfig(), http, NoHeaders)

            val result =
                client.search(
                    query = "solo",
                    page = 1,
                    filters =
                        FilterSelections(
                            mapOf(
                                "sort" to listOf("_wp_manga_views"),
                                "genres" to listOf("fantasy", "إنتقام"),
                            ),
                        ),
                )
            assertTrue(result is AppResult.Success, "expected success, got $result")

            val request = http.requests.single()
            assertTrue(request.url.endsWith("/wp-admin/admin-ajax.php"), request.url)
            val form = request.formBody ?: fail("madara search must POST a form")
            val byKey = form.toMap()
            assertEquals("madara_load_more", byKey["action"])
            assertEquals("madara-core/content/content-archive", byKey["template"])
            assertEquals("0", byKey["page"])
            assertEquals("solo", byKey["vars[s]"])
            assertEquals("meta_value_num", byKey["vars[orderby]"])
            assertEquals("1", byKey["vars[paged]"])
            assertEquals("right", byKey["vars[sidebar]"])
            assertEquals("fantasy,إنتقام", byKey["vars[wp-manga-genre]"])
            assertEquals("_wp_manga_views", byKey["vars[meta_key]"])
        }

    @Test
    fun genreOnlySelectionOmitsMetaKey() =
        runTest {
            val http = RecordingHttp()
            val client = GenericSourceClient(lekmangaConfig(), http, NoHeaders)

            client.search(query = "", page = 1, filters = FilterSelections(mapOf("genres" to listOf("fantasy"))))

            val byKey =
                http.requests
                    .single()
                    .formBody
                    .orEmpty()
                    .toMap()
            assertEquals("fantasy", byKey["vars[wp-manga-genre]"])
            assertTrue("vars[meta_key]" !in byKey)
            assertEquals("", byKey["vars[s]"])
        }

    @Test
    fun plainSearchOmitsOptionalFilterKeys() =
        runTest {
            val http = RecordingHttp()
            val client = GenericSourceClient(lekmangaConfig(), http, NoHeaders)

            client.search(query = "one", page = 1)

            val byKey =
                http.requests
                    .single()
                    .formBody
                    .orEmpty()
                    .toMap()
            assertTrue("vars[wp-manga-genre]" !in byKey, byKey.toString())
            assertTrue("vars[meta_key]" !in byKey, byKey.toString())
            assertEquals("one", byKey["vars[s]"])
            assertEquals("25", byKey["vars[posts_per_page]"])
        }

    private companion object {
        const val HTTP_OK = 200
        const val MIN_GENRE_COUNT = 100
    }
}
