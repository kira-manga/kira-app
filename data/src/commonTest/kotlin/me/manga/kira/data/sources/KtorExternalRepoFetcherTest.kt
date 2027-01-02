package me.manga.kira.data.sources

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.error.AppError
import me.manga.kira.sources.contracts.ExternalRepoFetchResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class KtorExternalRepoFetcherTest {
    @Test
    fun fetch200OkReturnsModifiedWithEtagAndFinalUrl() =
        runTest {
            val capturedHeaders = mutableListOf<String?>()
            val client =
                HttpClient(
                    MockEngine { request ->
                        capturedHeaders += request.headers[HttpHeaders.IfNoneMatch]
                        respond(
                            content = """{"kind":"kira-source-repo"}""",
                            status = HttpStatusCode.OK,
                            headers =
                                headersOf(
                                    HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                                    HttpHeaders.ETag to listOf("\"v1\""),
                                ),
                        )
                    },
                ) {
                    followRedirects = false
                }

            val fetcher = KtorExternalRepoFetcher(client)
            val result = fetcher.fetch("https://repos.example.org/index.json")

            val modified = assertIs<ExternalRepoFetchResult.Modified>(result)
            assertEquals("""{"kind":"kira-source-repo"}""", modified.payload)
            assertEquals("\"v1\"", modified.etag)
            assertEquals("https://repos.example.org/index.json", modified.finalUrl)
            assertEquals(listOf<String?>(null), capturedHeaders)
        }

    @Test
    fun fetchWithEtagSendsIfNoneMatchAndHandles304() =
        runTest {
            var seenIfNoneMatch: String? = null
            val client =
                HttpClient(
                    MockEngine { request ->
                        seenIfNoneMatch = request.headers[HttpHeaders.IfNoneMatch]
                        respond(content = "", status = HttpStatusCode.NotModified)
                    },
                ) {
                    followRedirects = false
                }

            val fetcher = KtorExternalRepoFetcher(client)
            val result = fetcher.fetch("https://repos.example.org/index.json", etag = "\"v1\"")

            assertIs<ExternalRepoFetchResult.NotModified>(result)
            assertEquals("\"v1\"", seenIfNoneMatch)
        }

    @Test
    fun fetchRejectsNonHttpsAndLocalUrlsBeforeNetwork() =
        runTest {
            var networkCalls = 0
            val client =
                HttpClient(
                    MockEngine {
                        networkCalls++
                        respond(content = "{}", status = HttpStatusCode.OK)
                    },
                ) {
                    followRedirects = false
                }

            val fetcher = KtorExternalRepoFetcher(client)
            val invalidUrls =
                listOf(
                    "http://repos.example.org/index.json",
                    "https://127.0.0.1/index.json",
                    "https://localhost/index.json",
                    "https://internal.local/index.json",
                )
            invalidUrls.forEach { badUrl ->
                val failed = assertIs<ExternalRepoFetchResult.Failed>(fetcher.fetch(badUrl))
                assertIs<AppError.SourcePolicy.InvalidRepoUrl>(failed.error)
            }
            assertEquals(0, networkCalls)
        }

    @Test
    fun fetchFollowsUpToThreeHttpsRedirectsAndRejectsFourth() =
        runTest {
            val threeHopClient =
                HttpClient(
                    MockEngine { request ->
                        when (request.url.toString()) {
                            "https://repos.example.org/hop0" ->
                                respond(
                                    content = "",
                                    status = HttpStatusCode.Found,
                                    headers = headersOf(HttpHeaders.Location, "https://repos.example.org/hop1"),
                                )
                            "https://repos.example.org/hop1" ->
                                respond(
                                    content = "",
                                    status = HttpStatusCode.TemporaryRedirect,
                                    headers = headersOf(HttpHeaders.Location, "/hop2"),
                                )
                            "https://repos.example.org/hop2" ->
                                respond(
                                    content = "",
                                    status = HttpStatusCode.MovedPermanently,
                                    headers = headersOf(HttpHeaders.Location, "hop3"),
                                )
                            else -> respond(content = """{"ok":true}""", status = HttpStatusCode.OK)
                        }
                    },
                ) {
                    followRedirects = false
                }

            val ok =
                assertIs<ExternalRepoFetchResult.Modified>(
                    KtorExternalRepoFetcher(threeHopClient).fetch("https://repos.example.org/hop0"),
                )
            assertEquals("https://repos.example.org/hop3", ok.finalUrl)

            val fourHopClient =
                HttpClient(
                    MockEngine { request ->
                        val next =
                            when (request.url.encodedPath) {
                                "/h0" -> "/h1"
                                "/h1" -> "/h2"
                                "/h2" -> "/h3"
                                else -> "/h4"
                            }
                        respond(
                            content = "",
                            status = HttpStatusCode.Found,
                            headers = headersOf(HttpHeaders.Location, next),
                        )
                    },
                ) {
                    followRedirects = false
                }

            val failed =
                assertIs<ExternalRepoFetchResult.Failed>(
                    KtorExternalRepoFetcher(fourHopClient).fetch("https://repos.example.org/h0"),
                )
            assertIs<AppError.SourcePolicy.InvalidRepoUrl>(failed.error)
        }

    @Test
    fun fetchRejectsRedirectToHttpOrPrivateHost() =
        runTest {
            val targets = listOf("http://repos.example.org/downgrade.json", "https://127.0.0.1/ssrf.json")
            targets.forEach { target ->
                var requests = 0
                val client =
                    HttpClient(
                        MockEngine {
                            requests++
                            respond(
                                content = "",
                                status = HttpStatusCode.Found,
                                headers = headersOf(HttpHeaders.Location, target),
                            )
                        },
                    ) {
                        followRedirects = false
                    }

                val failed =
                    assertIs<ExternalRepoFetchResult.Failed>(
                        KtorExternalRepoFetcher(client).fetch("https://repos.example.org/start.json"),
                    )
                assertIs<AppError.SourcePolicy.InvalidRepoUrl>(failed.error)
                assertEquals(1, requests, "must not follow rejected redirect $target")
            }
        }

    @Test
    fun fetchRejectsOversizedPayloadAndMapsHttpErrors() =
        runTest {
            val oversizedClient =
                HttpClient(
                    MockEngine {
                        respond(content = "x".repeat(64), status = HttpStatusCode.OK)
                    },
                ) {
                    followRedirects = false
                }
            val tooLarge =
                assertIs<ExternalRepoFetchResult.Failed>(
                    KtorExternalRepoFetcher(oversizedClient).fetch(
                        url = "https://repos.example.org/big.json",
                        maxBytes = 32,
                    ),
                )
            val payloadError = assertIs<AppError.SourcePolicy.PayloadTooLarge>(tooLarge.error)
            assertEquals(32L, payloadError.maxBytes)

            val notFoundClient =
                HttpClient(
                    MockEngine {
                        respond(content = "missing", status = HttpStatusCode.NotFound)
                    },
                ) {
                    followRedirects = false
                }
            val httpFailure =
                assertIs<ExternalRepoFetchResult.Failed>(
                    KtorExternalRepoFetcher(notFoundClient).fetch("https://repos.example.org/404.json"),
                )
            val httpError = assertIs<AppError.Network.Http>(httpFailure.error)
            assertEquals(404, httpError.statusCode)
            assertTrue(httpError.cause == null)
        }
}
