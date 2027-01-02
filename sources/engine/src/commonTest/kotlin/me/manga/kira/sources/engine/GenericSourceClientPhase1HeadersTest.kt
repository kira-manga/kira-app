package me.manga.kira.sources.engine

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.sources.contracts.HttpExecutor
import me.manga.kira.sources.contracts.SourceRequest
import me.manga.kira.sources.contracts.SourceResponse
import me.manga.kira.sources.contracts.model.EndpointSpec
import me.manga.kira.sources.contracts.model.FieldSpec
import me.manga.kira.sources.contracts.model.PaginationSpec
import me.manga.kira.sources.contracts.model.SourceConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GenericSourceClientPhase1HeadersTest {
    private class RecordingHttpExecutor(
        private val responses: Map<String, String>,
    ) : HttpExecutor {
        val requests = mutableListOf<SourceRequest>()

        override suspend fun execute(request: SourceRequest): SourceResponse {
            requests += request
            val body = responses[request.url] ?: return SourceResponse(status = 404, body = "")
            return SourceResponse(status = 200, body = body)
        }
    }

    private fun testConfig(
        defaultHeadersPolicy: String = "browser",
        sourceHeaders: Map<String, String> = mapOf("Accept" to "text/html"),
        homeHeaders: Map<String, String> = mapOf("Accept" to "application/json", "X-Endpoint" to "home-{baseUrl}"),
        pagesHeaders: Map<String, String> = mapOf("X-Endpoint" to "pages"),
    ): SourceConfig =
        SourceConfig(
            api = "phase1-test",
            language = "(EN)",
            displayName = "Phase 1 Test",
            baseUrl = "https://site.example.org",
            imageBase = "https://cdn.example.org",
            engine = "generic",
            headers = sourceHeaders,
            defaultHeadersPolicy = defaultHeadersPolicy,
            pagination = PaginationSpec(type = "page-number", param = "page", start = 1),
            endpoints =
                mapOf(
                    "home" to
                        EndpointSpec(
                            url = "{baseUrl}/home?page={page}",
                            format = "json",
                            root = "items",
                            headers = homeHeaders,
                        ),
                    "search" to
                        EndpointSpec(
                            url = "{baseUrl}/search?q={queryEncoded}",
                            format = "json",
                            root = "items",
                        ),
                    "details" to EndpointSpec(url = "{itemUrl}", format = "json"),
                    "pages" to
                        EndpointSpec(
                            url = "{chapterUrl}",
                            format = "json",
                            root = "pages",
                            headers = pagesHeaders,
                        ),
                ),
            fields =
                mapOf(
                    "item.title" to FieldSpec(path = "title"),
                    "item.url" to FieldSpec(path = "url"),
                    "item.cover" to FieldSpec(path = "cover"),
                    "detail.title" to FieldSpec(path = "title"),
                    "detail.chapters" to FieldSpec(listPath = "chapters"),
                    "chapter.number" to FieldSpec(path = "n"),
                    "chapter.name" to FieldSpec(path = "n"),
                    "chapter.url" to FieldSpec(path = "u"),
                    "page.image" to FieldSpec(path = "url"),
                ),
        )

    @Test
    fun injectsBrowserUserAgentAndMergesEndpointSpecificHeaders() =
        runTest {
            val http =
                RecordingHttpExecutor(
                    mapOf(
                        "https://site.example.org/home?page=1" to
                            """{"items":[{"title":"A","url":"https://site.example.org/m/1",""" +
                            """"cover":"https://cdn.example.org/c.jpg"}]}""",
                        "https://site.example.org/ch/1" to
                            """{"pages":[{"url":"https://cdn.example.org/p1.jpg"}]}""",
                    ),
                )
            val client = GenericSourceClient(testConfig(), http, FakeHeaderStore())

            assertIs<AppResult.Success<*>>(client.home(1))
            val homeReq = http.requests.first()
            assertEquals("application/json", homeReq.headers["Accept"])
            assertEquals("home-https://site.example.org", homeReq.headers["X-Endpoint"])
            assertEquals(GenericSourceClient.DEFAULT_BROWSER_USER_AGENT, homeReq.headers["User-Agent"])

            val manga = Manga("phase1-test", "(EN)", "A", "https://site.example.org/m/1", "", null, emptyList())
            val chapter = Chapter("1", "Ch 1", "https://site.example.org/ch/1", null, false, false)
            assertIs<AppResult.Success<*>>(client.pages(manga, chapter).first())
            val pagesReq = http.requests.last()
            assertEquals("pages", pagesReq.headers["X-Endpoint"])
            assertTrue(pagesReq.headers.containsKey("User-Agent"))
        }

    @Test
    fun browserPolicyPreservesExplicitOrCapturedUserAgent() =
        runTest {
            val http =
                RecordingHttpExecutor(
                    mapOf(
                        "https://site.example.org/home?page=1" to """{"items":[]}""",
                    ),
                )
            val client =
                GenericSourceClient(
                    config = testConfig(),
                    http = http,
                    headerStore = FakeHeaderStore(mapOf("User-Agent" to "CapturedUA/9.9")),
                )

            assertIs<AppResult.Success<*>>(client.home(1))
            assertEquals("CapturedUA/9.9", http.requests.single().headers["User-Agent"])
        }
}
