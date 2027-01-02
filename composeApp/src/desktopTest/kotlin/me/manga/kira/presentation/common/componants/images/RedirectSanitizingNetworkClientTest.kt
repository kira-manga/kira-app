package me.manga.kira.presentation.common.componants.images

import coil3.Extras
import coil3.PlatformContext
import coil3.network.NetworkClient
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.request.ImageRequest
import kotlinx.coroutines.test.runTest
import me.manga.kira.ui.reader.sourceImageApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RedirectSanitizingNetworkClientTest {
    @Test
    fun crossOriginRedirectsStripCookieAndAuthorizationAcrossAllRedirectStatuses() =
        runTest {
            for (status in REDIRECT_STATUSES) {
                val recorded = mutableListOf<NetworkRequest>()
                val client =
                    RedirectSanitizingNetworkClient(
                        delegate =
                            ScriptedNetworkClient(recorded) { request ->
                                if (request.url == INITIAL_TRUSTED_URL) {
                                    redirectResponse(status, "https://evil.test/steal.png")
                                } else {
                                    okResponse()
                                }
                            },
                        isTrustedHost = ::trustedSourceA,
                    )

                val code =
                    client.executeRequest(trustedRequest(sourceApi = "source-a")) { response ->
                        response.code
                    }

                assertEquals(HTTP_OK, code)
                assertEquals(2, recorded.size)
                assertEquals(INITIAL_TRUSTED_URL, recorded[0].url)
                assertEquals("https://evil.test/steal.png", recorded[1].url)
                assertEquals(
                    mapOf(
                        "user-agent" to listOf("KiraTest/1.0"),
                    ),
                    recorded[1].headers.asMap(),
                    "HTTP $status cross-origin redirect must strip Cookie, Authorization, " +
                        "Proxy-Authorization, and Referer",
                )
            }
        }

    @Test
    fun portChangeRedirectStripsSensitiveHeadersEvenOnSameTrustedHost() =
        runTest {
            val recorded = mutableListOf<NetworkRequest>()
            val client =
                RedirectSanitizingNetworkClient(
                    delegate =
                        ScriptedNetworkClient(recorded) { request ->
                            if (request.url == INITIAL_TRUSTED_URL) {
                                redirectResponse(HTTP_FOUND, "https://cdn.source-a.test:8443/page.png")
                            } else {
                                okResponse()
                            }
                        },
                    isTrustedHost = ::trustedSourceA,
                )

            val code =
                client.executeRequest(trustedRequest(sourceApi = "source-a")) { response ->
                    response.code
                }

            assertEquals(HTTP_OK, code)
            assertEquals(2, recorded.size)
            assertEquals("https://cdn.source-a.test:8443/page.png", recorded[1].url)
            assertNull(recorded[1].headers["cookie"])
            assertNull(recorded[1].headers["authorization"])
            assertNull(recorded[1].headers["proxy-authorization"])
        }

    @Test
    fun trustedHostRedirectPreservesCookieAndAuthorization() =
        runTest {
            val recorded = mutableListOf<NetworkRequest>()
            val client =
                RedirectSanitizingNetworkClient(
                    delegate =
                        ScriptedNetworkClient(recorded) { request ->
                            if (request.url == INITIAL_TRUSTED_URL) {
                                redirectResponse(HTTP_FOUND, "https://cdn.source-a.test/page.png")
                            } else {
                                okResponse()
                            }
                        },
                    isTrustedHost = ::trustedSourceA,
                )

            val code =
                client.executeRequest(trustedRequest(sourceApi = "source-a")) { response ->
                    response.code
                }

            assertEquals(HTTP_OK, code)
            assertEquals(2, recorded.size)
            assertEquals("https://cdn.source-a.test/page.png", recorded[1].url)
            assertEquals("cf_clearance=secret", recorded[1].headers["cookie"])
            assertEquals("Bearer token", recorded[1].headers["authorization"])
            assertEquals("Basic proxy", recorded[1].headers["proxy-authorization"])
            assertEquals("https://source-a.test/", recorded[1].headers["referer"])
        }

    @Test
    fun inferredApiTrustedHostRedirectPreservesHeadersAndUntrustedStripsThem() =
        runTest {
            val trustedRecorded = mutableListOf<NetworkRequest>()
            val trustedClient =
                RedirectSanitizingNetworkClient(
                    delegate =
                        ScriptedNetworkClient(trustedRecorded) { request ->
                            if (request.url == INITIAL_TRUSTED_URL) {
                                redirectResponse(HTTP_FOUND, "https://cdn.source-a.test/page.png")
                            } else {
                                okResponse()
                            }
                        },
                    isTrustedHost = ::trustedSourceA,
                    apiForHost = { host -> if (host == "source-a.test") "source-a" else null },
                )

            trustedClient.executeRequest(trustedRequest(sourceApi = null)) { it.code }
            assertEquals("cf_clearance=secret", trustedRecorded[1].headers["cookie"])
            assertEquals("Bearer token", trustedRecorded[1].headers["authorization"])

            val untrustedRecorded = mutableListOf<NetworkRequest>()
            val untrustedClient =
                RedirectSanitizingNetworkClient(
                    delegate =
                        ScriptedNetworkClient(untrustedRecorded) { request ->
                            if (request.url == INITIAL_TRUSTED_URL) {
                                redirectResponse(HTTP_FOUND, "https://foreign.test/page.png")
                            } else {
                                okResponse()
                            }
                        },
                    isTrustedHost = ::trustedSourceA,
                    apiForHost = { host -> if (host == "source-a.test") "source-a" else null },
                )

            untrustedClient.executeRequest(trustedRequest(sourceApi = null)) { it.code }
            assertNull(untrustedRecorded[1].headers["cookie"])
            assertNull(untrustedRecorded[1].headers["authorization"])
            assertNull(untrustedRecorded[1].headers["referer"])
            assertEquals("KiraTest/1.0", untrustedRecorded[1].headers["user-agent"])
        }

    @Test
    fun sameOriginRelativeRedirectWithoutSourceApiPreservesHeaders() =
        runTest {
            val recorded = mutableListOf<NetworkRequest>()
            val client =
                RedirectSanitizingNetworkClient(
                    delegate =
                        ScriptedNetworkClient(recorded) { request ->
                            if (request.url == INITIAL_TRUSTED_URL) {
                                redirectResponse(HTTP_FOUND, "/v2/page.png")
                            } else {
                                okResponse()
                            }
                        },
                )

            val code = client.executeRequest(trustedRequest(sourceApi = null)) { it.code }

            assertEquals(HTTP_OK, code)
            assertEquals(2, recorded.size)
            assertEquals("https://source-a.test/v2/page.png", recorded[1].url)
            assertEquals("cf_clearance=secret", recorded[1].headers["cookie"])
            assertEquals("Bearer token", recorded[1].headers["authorization"])
        }

    @Test
    fun httpsToHttpDowngradeStripsSensitiveHeadersEvenOnTrustedHost() =
        runTest {
            val recorded = mutableListOf<NetworkRequest>()
            val client =
                RedirectSanitizingNetworkClient(
                    delegate =
                        ScriptedNetworkClient(recorded) { request ->
                            if (request.url == INITIAL_TRUSTED_URL) {
                                redirectResponse(HTTP_FOUND, "http://source-a.test/page.png")
                            } else {
                                okResponse()
                            }
                        },
                    isTrustedHost = ::trustedSourceA,
                )

            client.executeRequest(trustedRequest(sourceApi = "source-a")) { it.code }

            assertEquals(2, recorded.size)
            assertNull(recorded[1].headers["cookie"])
            assertNull(recorded[1].headers["authorization"])
            assertNull(recorded[1].headers["referer"])
            assertEquals("KiraTest/1.0", recorded[1].headers["user-agent"])
        }

    @Test
    fun bounceBackFromUntrustedHostDoesNotResurrectStrippedHeaders() =
        runTest {
            val recorded = mutableListOf<NetworkRequest>()
            val client =
                RedirectSanitizingNetworkClient(
                    delegate =
                        ScriptedNetworkClient(recorded) { request ->
                            when (request.url) {
                                INITIAL_TRUSTED_URL -> redirectResponse(HTTP_FOUND, "https://evil.test/bounce")
                                "https://evil.test/bounce" ->
                                    redirectResponse(HTTP_FOUND, "https://cdn.source-a.test/final.png")
                                else -> okResponse()
                            }
                        },
                    isTrustedHost = ::trustedSourceA,
                )

            client.executeRequest(trustedRequest(sourceApi = "source-a")) { it.code }

            assertEquals(3, recorded.size)
            assertNull(recorded[1].headers["cookie"])
            assertNull(recorded[2].headers["cookie"])
            assertNull(recorded[2].headers["authorization"])
        }

    @Test
    fun stopsAfterMaxRedirectHopsAndIgnoresNonHttpSchemes() =
        runTest {
            val loopRecorded = mutableListOf<NetworkRequest>()
            val loopClient =
                RedirectSanitizingNetworkClient(
                    delegate =
                        ScriptedNetworkClient(loopRecorded) { request ->
                            redirectResponse(HTTP_FOUND, "${request.url}?next=1")
                        },
                    isTrustedHost = ::trustedSourceA,
                )

            val loopCode = loopClient.executeRequest(trustedRequest(sourceApi = "source-a")) { it.code }
            assertEquals(HTTP_FOUND, loopCode)
            assertEquals(MAX_HOPS_PLUS_INITIAL, loopRecorded.size)

            val fileRecorded = mutableListOf<NetworkRequest>()
            val fileClient =
                RedirectSanitizingNetworkClient(
                    delegate =
                        ScriptedNetworkClient(fileRecorded) {
                            redirectResponse(HTTP_FOUND, "file:///etc/passwd")
                        },
                    isTrustedHost = ::trustedSourceA,
                )
            val fileCode = fileClient.executeRequest(trustedRequest(sourceApi = "source-a")) { it.code }
            assertEquals(HTTP_FOUND, fileCode)
            assertEquals(1, fileRecorded.size)
        }

    private fun trustedSourceA(
        api: String,
        host: String,
    ): Boolean = api == "source-a" && (host == "source-a.test" || host.endsWith(".source-a.test"))

    private fun trustedRequest(sourceApi: String?): NetworkRequest {
        val extras =
            if (sourceApi != null) {
                ImageRequest
                    .Builder(PlatformContext.INSTANCE)
                    .data(INITIAL_TRUSTED_URL)
                    .sourceImageApi(sourceApi)
                    .build()
                    .extras
            } else {
                Extras.EMPTY
            }
        return NetworkRequest(
            url = INITIAL_TRUSTED_URL,
            headers =
                NetworkHeaders
                    .Builder()
                    .add("Cookie", "cf_clearance=secret")
                    .add("Authorization", "Bearer token")
                    .add("Proxy-Authorization", "Basic proxy")
                    .add("Referer", "https://source-a.test/")
                    .add("User-Agent", "KiraTest/1.0")
                    .build(),
            extras = extras,
        )
    }

    private fun redirectResponse(
        status: Int,
        location: String,
    ): NetworkResponse =
        NetworkResponse(
            code = status,
            requestMillis = 1L,
            responseMillis = 2L,
            headers = NetworkHeaders.Builder().set("Location", location).build(),
            body = null,
            delegate = null,
        )

    private fun okResponse(): NetworkResponse =
        NetworkResponse(
            code = HTTP_OK,
            requestMillis = 1L,
            responseMillis = 2L,
            headers = NetworkHeaders.EMPTY,
            body = null,
            delegate = null,
        )

    private class ScriptedNetworkClient(
        private val recorded: MutableList<NetworkRequest>,
        private val respond: (NetworkRequest) -> NetworkResponse,
    ) : NetworkClient {
        override suspend fun <T> executeRequest(
            request: NetworkRequest,
            block: suspend (NetworkResponse) -> T,
        ): T {
            recorded += request
            return block(respond(request))
        }
    }

    private companion object {
        const val INITIAL_TRUSTED_URL = "https://source-a.test/page.png"
        const val HTTP_OK = 200
        const val HTTP_MOVED_PERMANENTLY = 301
        const val HTTP_FOUND = 302
        const val HTTP_SEE_OTHER = 303
        const val HTTP_TEMPORARY_REDIRECT = 307
        const val HTTP_PERMANENT_REDIRECT = 308
        const val MAX_HOPS_PLUS_INITIAL = 6
        val REDIRECT_STATUSES =
            listOf(
                HTTP_MOVED_PERMANENTLY,
                HTTP_FOUND,
                HTTP_SEE_OTHER,
                HTTP_TEMPORARY_REDIRECT,
                HTTP_PERMANENT_REDIRECT,
            )
    }
}
