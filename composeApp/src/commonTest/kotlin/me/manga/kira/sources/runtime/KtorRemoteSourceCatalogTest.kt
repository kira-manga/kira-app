package me.manga.kira.sources.runtime

import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import me.manga.kira.sources.contracts.SourceCatalogManifestResult
import me.manga.kira.sources.runtime.CatalogTransportTestFixtures.MANIFEST
import me.manga.kira.sources.runtime.CatalogTransportTestFixtures.SOURCE
import me.manga.kira.sources.runtime.CatalogTransportTestFixtures.catalog
import me.manga.kira.sources.runtime.CatalogTransportTestFixtures.configuration
import me.manga.kira.sources.runtime.CatalogTransportTestFixtures.entry
import me.manga.kira.sources.runtime.CatalogTransportTestFixtures.manifestHeaders
import me.manga.kira.sources.runtime.CatalogTransportTestFixtures.sourceHeaders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KtorRemoteSourceCatalogTest {
    @Test
    fun conditional_manifest_request_honors_not_modified_without_payload() =
        runTest {
            val checksum = "a".repeat(64)
            withCatalogClient({ request ->
                assertEquals("/api/v3/source-config/manifest", request.url.encodedPath)
                assertEquals("2", request.url.parameters["engineVersion"])
                assertNull(request.headers[HttpHeaders.CacheControl])
                assertEquals("\"$checksum\"", request.headers[HttpHeaders.IfNoneMatch])
                respondError(HttpStatusCode.NotModified)
            }) { client ->
                assertIs<SourceCatalogManifestResult.NotModified>(catalog(client).fetchManifest(checksum))
            }
            withCatalogClient({ request ->
                assertEquals("no-cache", request.headers[HttpHeaders.CacheControl])
                assertEquals("\"$checksum\"", request.headers[HttpHeaders.IfNoneMatch])
                respondError(HttpStatusCode.NotModified)
            }) { client ->
                assertIs<SourceCatalogManifestResult.NotModified>(
                    catalog(client).fetchManifest(checksum, force = true),
                )
            }
        }

    @Test
    fun manifest_maps_exact_bytes_and_signed_chain_metadata() =
        runTest {
            withCatalogClient({ respond(MANIFEST, HttpStatusCode.OK, manifestHeaders()) }) { client ->
                val result = assertIs<SourceCatalogManifestResult.Modified>(catalog(client).fetchManifest(null))
                assertEquals(MANIFEST, result.manifest.payload)
                assertEquals(11, result.manifest.metadata.revision)
                assertEquals(10, result.manifest.metadata.previousRevision)
                assertEquals("b".repeat(64), result.manifest.metadata.previousChecksum)
            }
        }

    @Test
    fun immutable_source_request_uses_exact_identity_and_rejects_mismatched_metadata() =
        runTest {
            val entry = entry()
            withCatalogClient({ request ->
                assertEquals("/api/v3/source-config/sources/Team%20X/revisions/7", request.url.encodedPath)
                respond(SOURCE, HttpStatusCode.OK, sourceHeaders(entry))
            }) { client ->
                val artifact = catalog(client).fetchSource(entry)
                assertEquals("Team X", artifact.api)
                assertEquals(7, artifact.sourceRevision)
                assertEquals(SOURCE, artifact.payload)
            }
            val badHeaders =
                Headers.build {
                    sourceHeaders(entry).forEach { name, values -> appendAll(name, values) }
                    set("X-Source-Revision", "8")
                }
            withCatalogClient({ respond(SOURCE, HttpStatusCode.OK, badHeaders) }) { client ->
                assertFailsWith<IllegalArgumentException> { catalog(client).fetchSource(entry) }
            }
        }

    @Test
    fun insecure_catalog_origin_is_rejected() =
        runTest {
            withCatalogClient({ error("constructor must not issue a request") }) { client ->
                assertFailsWith<IllegalArgumentException> {
                    KtorRemoteSourceCatalog(client, configuration("http://api.example.test"))
                }
            }
        }

    @Test
    fun cached_client_is_rejected_without_closing_the_borrowed_client() =
        runTest {
            withCatalogClient({ error("cached client must not be used") }, cacheResponses = true) { client ->
                val failure = assertFailsWith<IllegalArgumentException> { catalog(client) }
                assertEquals("source catalog requires an uncached HTTP client", failure.message)
                assertTrue(client.coroutineContext.job.isActive)
            }
        }

    @Test
    fun disabled_remote_remains_unavailable_without_a_request() =
        runTest {
            withCatalogClient({ error("disabled remote must not issue a request") }) { client ->
                val remote = KtorRemoteSourceCatalog(client, configuration(""))
                assertIs<SourceCatalogManifestResult.Unavailable>(remote.fetchManifest(null))
                assertFailsWith<IllegalArgumentException> { remote.fetchSource(entry()) }
            }
        }

    @Test
    fun rate_limited_and_unavailable_responses_parse_bounded_retry_after() =
        runTest {
            withCatalogClient({
                respond(
                    "",
                    HttpStatusCode.TooManyRequests,
                    Headers.build { set(HttpHeaders.RetryAfter, RETRY_AFTER_SECONDS.toString()) },
                )
            }) { client ->
                val error = assertFailsWith<SourceCatalogRateLimitedException> { catalog(client).fetchManifest(null) }
                assertEquals(HttpStatusCode.TooManyRequests.value, error.statusCode)
                assertEquals(RETRY_AFTER_SECONDS, error.retryAfterSeconds)
            }
            withCatalogClient({
                respond(
                    "",
                    HttpStatusCode.ServiceUnavailable,
                    Headers.build { set(HttpHeaders.RetryAfter, "999999") },
                )
            }) { client ->
                val error = assertFailsWith<SourceCatalogRateLimitedException> { catalog(client).fetchSource(entry()) }
                assertEquals(HttpStatusCode.ServiceUnavailable.value, error.statusCode)
                assertEquals(null, error.retryAfterSeconds)
            }
        }

    @Test
    fun v3_not_found_falls_back_cleanly_to_v2_manifest_and_source_endpoints() =
        runTest {
            val seenManifestPaths = mutableListOf<String>()
            withCatalogClient({ request ->
                seenManifestPaths += "${request.url.encodedPath}?${request.url.encodedQuery}"
                if (request.url.encodedPath.startsWith("/api/v3/")) {
                    respondError(HttpStatusCode.NotFound)
                } else {
                    assertEquals("/api/v2/source-config/manifest", request.url.encodedPath)
                    assertEquals("1.2.3", request.url.parameters["appVersion"])
                    respond(MANIFEST, HttpStatusCode.OK, manifestHeaders())
                }
            }) { client ->
                val result = assertIs<SourceCatalogManifestResult.Modified>(catalog(client).fetchManifest(null))
                assertEquals(MANIFEST, result.manifest.payload)
                assertEquals(
                    listOf(
                        "/api/v3/source-config/manifest?engineVersion=2",
                        "/api/v2/source-config/manifest?appVersion=1.2.3",
                    ),
                    seenManifestPaths,
                )
            }

            val entry = entry()
            val seenSourcePaths = mutableListOf<String>()
            withCatalogClient({ request ->
                seenSourcePaths += request.url.encodedPath
                if (request.url.encodedPath.startsWith("/api/v3/")) {
                    respondError(HttpStatusCode.NotFound)
                } else {
                    assertEquals("/api/v2/source-config/sources/Team%20X/revisions/7", request.url.encodedPath)
                    respond(SOURCE, HttpStatusCode.OK, sourceHeaders(entry))
                }
            }) { client ->
                val artifact = catalog(client).fetchSource(entry)
                assertEquals(SOURCE, artifact.payload)
                assertEquals(
                    listOf(
                        "/api/v3/source-config/sources/Team%20X/revisions/7",
                        "/api/v2/source-config/sources/Team%20X/revisions/7",
                    ),
                    seenSourcePaths,
                )
            }
        }

    @Test
    fun v3_unauthorized_from_pre_v3_security_filter_falls_back_cleanly_to_v2() =
        runTest {
            val seenPaths = mutableListOf<String>()
            withCatalogClient({ request ->
                seenPaths += request.url.encodedPath
                if (request.url.encodedPath.startsWith("/api/v3/")) {
                    respondError(HttpStatusCode.Unauthorized)
                } else {
                    respond(MANIFEST, HttpStatusCode.OK, manifestHeaders())
                }
            }) { client ->
                val result = assertIs<SourceCatalogManifestResult.Modified>(catalog(client).fetchManifest(null))
                assertEquals(MANIFEST, result.manifest.payload)
                assertEquals(
                    listOf("/api/v3/source-config/manifest", "/api/v2/source-config/manifest"),
                    seenPaths,
                )
            }

            val entry = entry()
            val seenSourcePaths = mutableListOf<String>()
            withCatalogClient({ request ->
                seenSourcePaths += request.url.encodedPath
                if (request.url.encodedPath.startsWith("/api/v3/")) {
                    respondError(HttpStatusCode.Unauthorized)
                } else {
                    respond(SOURCE, HttpStatusCode.OK, sourceHeaders(entry))
                }
            }) { client ->
                val artifact = catalog(client).fetchSource(entry)
                assertEquals(SOURCE, artifact.payload)
                assertEquals(
                    listOf(
                        "/api/v3/source-config/sources/Team%20X/revisions/7",
                        "/api/v2/source-config/sources/Team%20X/revisions/7",
                    ),
                    seenSourcePaths,
                )
            }
        }

    private companion object {
        const val RETRY_AFTER_SECONDS = 120L
    }
}
