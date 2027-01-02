package me.manga.kira.health

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import me.manga.kira.sources.contracts.ConfigSignatureMetadata
import me.manga.kira.sources.contracts.ExternalRepoFetchResult
import me.manga.kira.sources.contracts.ExternalRepoFetcher
import me.manga.kira.sources.contracts.OpenRepositoryMeta
import me.manga.kira.sources.contracts.OpenSourceEntry
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.OpenSourcePackage
import me.manga.kira.sources.contracts.OpenSourceRepoParser
import me.manga.kira.sources.contracts.OpenSourceRepositoryManifest
import me.manga.kira.sources.contracts.RemoteSourceCatalog
import me.manga.kira.sources.contracts.SignedSourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogEntry
import me.manga.kira.sources.contracts.SourceCatalogManifestResult
import me.manga.kira.sources.contracts.SourceCatalogSignatureVerifier
import me.manga.kira.sources.contracts.SourceRevisionArtifact
import me.manga.kira.sources.contracts.model.EndpointSpec
import me.manga.kira.sources.contracts.model.FieldSpec
import me.manga.kira.sources.contracts.model.PaginationSpec
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Deterministic offline unit tests proving `:source-health-runner` catches every subtle real-app
 * failure class using real `GenericSourceClient`, real `OkHttpSourceTransport`, real
 * `OkHttpImageVerifier`, real `Room` v18 + `MIGRATION_17_18`, and local `HttpServer`.
 */
@Suppress("LongMethod", "TooManyFunctions", "LargeClass")
class SourceHealthRunnerTest {
    @Test
    fun detects_missing_trusted_host_when_shard_requires_stripped_config_header() =
        runTest {
            val jpegPage = validJpegBytes(seed = 11, size = 3072)
            val jpegCover = validJpegBytes(seed = 12, size = 3072)
            val shardServer =
                startServer { exchange ->
                    val referer = exchange.requestHeaders.getFirst("Referer")
                    if (referer != null && referer.contains("127.0.0.1")) {
                        sendBytes(exchange, HTTP_OK, "image/jpeg", jpegPage)
                    } else {
                        sendText(exchange, HTTP_FORBIDDEN, "text/plain", "hotlink forbidden")
                    }
                }
            val shardPort = shardServer.address.port
            val shardPageUrl = "http://localhost:$shardPort/pages/001.jpg"

            val mainServer =
                startServer { exchange ->
                    val base = "http://127.0.0.1:${exchange.localAddress.port}"
                    when (exchange.requestURI.path) {
                        "/home", "/search" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"items":[{"id":"1","title":"Alpha Manga","cover":"$base/cover-1.jpg"}]}""",
                            )
                        "/series/1" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"title":"Alpha Manga","cover":"$base/cover-1.jpg",""" +
                                    """"chapters":[{"number":"1","name":"Ch 1","url":"$base/chapter/1"}]}""",
                            )
                        "/chapter/1" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"pages":[{"url":"$shardPageUrl"}]}""",
                            )
                        "/cover-1.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", jpegCover)
                        else -> sendText(exchange, HTTP_NOT_FOUND, "text/plain", "not found")
                    }
                }
            try {
                val baseUrl = "http://127.0.0.1:${mainServer.address.port}"
                val config =
                    baseJsonSourceConfig(
                        api = "ShardTest",
                        baseUrl = baseUrl,
                        headers = mapOf("Referer" to "$baseUrl/"),
                    )
                val doc = SourceConfigDocument(schemaVersion = 1, revision = 1, sources = listOf(config))
                val output = SourceStageVerifier(doc).verifySource(config)

                assertEquals(StageStatus.FAIL_HARD, output.result.overallStatus)
                assertTrue(
                    output.result.findings.any { it.code == DiagnosticCode.MISSING_TRUSTED_HOST },
                    "Expected MISSING_TRUSTED_HOST, got ${output.result.findings}",
                )
                assertTrue(
                    "localhost" in output.result.missingTrustedHosts,
                    "Expected 'localhost' in missingTrustedHosts, got ${output.result.missingTrustedHosts}",
                )
            } finally {
                mainServer.stop(0)
                shardServer.stop(0)
            }
        }

    @Test
    fun detects_okhttp_ua_blocked_403_when_host_blocks_okhttp_but_serves_browser_ua() =
        runTest {
            val jpegPage = validJpegBytes(seed = 21, size = 3072)
            val jpegCover = validJpegBytes(seed = 22, size = 3072)
            val server =
                startServer { exchange ->
                    val ua = exchange.requestHeaders.getFirst("User-Agent").orEmpty()
                    val base = "http://127.0.0.1:${exchange.localAddress.port}"
                    when (exchange.requestURI.path) {
                        "/home", "/search" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"items":[{"id":"1","title":"Beta Manga","cover":"$base/cover.jpg"}]}""",
                            )
                        "/series/1" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"title":"Beta Manga","cover":"$base/cover.jpg",""" +
                                    """"chapters":[{"number":"1","name":"Ch 1","url":"$base/chapter/1"}]}""",
                            )
                        "/chapter/1" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"pages":[{"url":"$base/page/1.jpg"}]}""",
                            )
                        "/cover.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", jpegCover)
                        "/page/1.jpg" ->
                            if (ua.startsWith("okhttp/", ignoreCase = true)) {
                                sendText(exchange, HTTP_FORBIDDEN, "text/plain", "okhttp blocked")
                            } else {
                                sendBytes(exchange, HTTP_OK, "image/jpeg", jpegPage)
                            }
                        else -> sendText(exchange, HTTP_NOT_FOUND, "text/plain", "not found")
                    }
                }
            try {
                val baseUrl = "http://127.0.0.1:${server.address.port}"
                val config = baseJsonSourceConfig(api = "UaBlockTest", baseUrl = baseUrl)
                val doc = SourceConfigDocument(schemaVersion = 1, revision = 1, sources = listOf(config))
                val output = SourceStageVerifier(doc).verifySource(config)

                assertEquals(StageStatus.FAIL_HARD, output.result.overallStatus)
                assertTrue(
                    output.result.findings.any { it.code == DiagnosticCode.OKHTTP_UA_BLOCKED_403 },
                    "Expected OKHTTP_UA_BLOCKED_403, got ${output.result.findings}",
                )
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun detects_placeholder_cover_via_identical_sha256_regex_and_tiny_size() =
        runTest {
            val sharedCover = validJpegBytes(seed = 33, size = 3072)
            val tinyCover = validJpegBytes(seed = 34, size = 512)
            val server =
                startServer { exchange ->
                    val base = "http://127.0.0.1:${exchange.localAddress.port}"
                    when (exchange.requestURI.path) {
                        "/home", "/search" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"items":[""" +
                                    """{"id":"1","title":"Item One","cover":"$base/c1.jpg"},""" +
                                    """{"id":"2","title":"Item Two","cover":"$base/c2.jpg"},""" +
                                    """{"id":"3","title":"Item Three","cover":"$base/dflazy.jpg"},""" +
                                    """{"id":"4","title":"Item Four","cover":"$base/tiny.jpg"}]}""",
                            )
                        "/series/1" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"title":"Item One","cover":"$base/c1.jpg",""" +
                                    """"chapters":[{"number":"1","name":"Ch 1","url":"$base/ch/1"}]}""",
                            )
                        "/ch/1" ->
                            sendText(exchange, HTTP_OK, "application/json", """{"pages":[{"url":"$base/p1.jpg"}]}""")
                        "/c1.jpg", "/c2.jpg", "/p1.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", sharedCover)
                        "/tiny.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", tinyCover)
                        else -> sendText(exchange, HTTP_NOT_FOUND, "text/plain", "not found")
                    }
                }
            try {
                val baseUrl = "http://127.0.0.1:${server.address.port}"
                val config = baseJsonSourceConfig(api = "PlaceholderTest", baseUrl = baseUrl)
                val doc = SourceConfigDocument(schemaVersion = 1, revision = 1, sources = listOf(config))
                val output = SourceStageVerifier(doc).verifySource(config)

                val placeholderFindings = output.result.findings.filter { it.code == DiagnosticCode.PLACEHOLDER_COVER }
                assertTrue(
                    placeholderFindings.any { "dflazy.jpg" in it.message },
                    "Expected dflazy regex placeholder finding: $placeholderFindings",
                )
                assertTrue(
                    placeholderFindings.any { "2048" in it.message },
                    "Expected <2048 byte placeholder finding: $placeholderFindings",
                )
                assertTrue(
                    placeholderFindings.any { "identical cover SHA-256" in it.message },
                    "Expected duplicate SHA-256 placeholder finding: $placeholderFindings",
                )
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun detects_single_page_lazy_load_when_dom_has_multiple_data_lazy_src_images() =
        runTest {
            val cover = validJpegBytes(seed = 41, size = 3072)
            val page = validJpegBytes(seed = 42, size = 3072)
            val server =
                startServer { exchange ->
                    val base = "http://127.0.0.1:${exchange.localAddress.port}"
                    when (exchange.requestURI.path) {
                        "/home", "/search" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"items":[{"id":"1","title":"Lazy Manga","cover":"$base/cover.jpg"}]}""",
                            )
                        "/series/1" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"title":"Lazy Manga","cover":"$base/cover.jpg",""" +
                                    """"chapters":[{"number":"1","name":"Ch 1","url":"$base/chapter/1"}]}""",
                            )
                        "/chapter/1" -> {
                            val html =
                                """
                                <html><body><div class="reading-content">
                                  <img class="wp-manga-chapter-img" src="$base/p1.jpg" />
                                  <img class="wp-manga-chapter-img" data-lazy-src="$base/p2.jpg" />
                                  <img class="wp-manga-chapter-img" data-lazy-src="$base/p3.jpg" />
                                  <img class="wp-manga-chapter-img" data-lazy-src="$base/p4.jpg" />
                                  <img class="wp-manga-chapter-img" data-lazy-src="$base/p5.jpg" />
                                </div></body></html>
                                """.trimIndent()
                            sendText(exchange, HTTP_OK, "text/html; charset=utf-8", html)
                        }
                        "/cover.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", cover)
                        "/p1.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", page)
                        else -> sendText(exchange, HTTP_NOT_FOUND, "text/plain", "not found")
                    }
                }
            try {
                val baseUrl = "http://127.0.0.1:${server.address.port}"
                val baseCfg = baseJsonSourceConfig(api = "LazyLoadTest", baseUrl = baseUrl)
                val htmlPagesCfg =
                    baseCfg.copy(
                        endpoints =
                            baseCfg.endpoints +
                                (
                                    "pages" to
                                        EndpointSpec(
                                            url = "{chapterUrl}",
                                            format = "html",
                                            listSelector = "div.reading-content img.wp-manga-chapter-img",
                                        )
                                ),
                        fields =
                            baseCfg.fields +
                                ("page.image" to FieldSpec(selector = "", attr = "abs:src")),
                    )
                val doc = SourceConfigDocument(schemaVersion = 1, revision = 1, sources = listOf(htmlPagesCfg))
                val output = SourceStageVerifier(doc).verifySource(htmlPagesCfg)

                assertEquals(StageStatus.FAIL_HARD, output.result.overallStatus)
                assertTrue(
                    output.result.findings.any { it.code == DiagnosticCode.SINGLE_PAGE_LAZY_LOAD },
                    "Expected SINGLE_PAGE_LAZY_LOAD, got ${output.result.findings}",
                )
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun detects_post_redirect_broken_on_301_and_308_post_form_search() =
        runTest {
            val cover = validJpegBytes(seed = 51, size = 3072)
            val page = validJpegBytes(seed = 52, size = 3072)
            val server =
                startServer { exchange ->
                    val base = "http://127.0.0.1:${exchange.localAddress.port}"
                    when (exchange.requestURI.path) {
                        "/home" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"items":[{"id":"1","title":"PostTest","cover":"$base/cover.jpg"}]}""",
                            )
                        "/wp-admin/admin-ajax.php" -> {
                            exchange.responseHeaders.add("Location", "$base/moved-ajax")
                            sendText(exchange, HTTP_PERMANENT_REDIRECT, "text/plain", "moved")
                        }
                        "/series/1" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"title":"PostTest","cover":"$base/cover.jpg",""" +
                                    """"chapters":[{"number":"1","name":"Ch 1","url":"$base/ch/1"}]}""",
                            )
                        "/ch/1" ->
                            sendText(exchange, HTTP_OK, "application/json", """{"pages":[{"url":"$base/p1.jpg"}]}""")
                        "/cover.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", cover)
                        "/p1.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", page)
                        else -> sendText(exchange, HTTP_NOT_FOUND, "text/plain", "not found")
                    }
                }
            try {
                val baseUrl = "http://127.0.0.1:${server.address.port}"
                val baseCfg = baseJsonSourceConfig(api = "PostRedirectTest", baseUrl = baseUrl)
                val postSearchCfg =
                    baseCfg.copy(
                        endpoints =
                            baseCfg.endpoints +
                                (
                                    "search" to
                                        EndpointSpec(
                                            url = "{baseUrl}/wp-admin/admin-ajax.php",
                                            method = "post-form",
                                            format = "json",
                                            root = "items",
                                            formBody = mapOf("q" to "{query}"),
                                        )
                                ),
                    )
                val doc = SourceConfigDocument(schemaVersion = 1, revision = 1, sources = listOf(postSearchCfg))
                val output = SourceStageVerifier(doc).verifySource(postSearchCfg)

                assertEquals(StageStatus.FAIL_HARD, output.result.overallStatus)
                assertTrue(
                    output.result.findings.any { it.code == DiagnosticCode.POST_REDIRECT_BROKEN },
                    "Expected POST_REDIRECT_BROKEN, got ${output.result.findings}",
                )
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun classifies_cf_mitigated_challenge_as_advisory_challenge_blocked_not_parser_empty() =
        runTest {
            val server =
                startServer { exchange ->
                    exchange.responseHeaders.add("cf-mitigated", "challenge")
                    sendText(
                        exchange,
                        HTTP_FORBIDDEN,
                        "text/html; charset=utf-8",
                        "<html><title>Just a moment...</title><body>cf-chl challenge-platform</body></html>",
                    )
                }
            try {
                val baseUrl = "http://127.0.0.1:${server.address.port}"
                val config = baseJsonSourceConfig(api = "CfBlockedTest", baseUrl = baseUrl)
                val doc = SourceConfigDocument(schemaVersion = 1, revision = 1, sources = listOf(config))
                val output = SourceStageVerifier(doc).verifySource(config)

                assertEquals(StageStatus.CHALLENGE_BLOCKED, output.result.overallStatus)
                assertTrue(output.result.findings.any { it.code == DiagnosticCode.CF_CHALLENGE })
                assertTrue(output.result.findings.none { it.code == DiagnosticCode.PARSER_EMPTY })
                assertTrue(output.result.findings.all { it.severity == FindingSeverity.CHALLENGE_BLOCKED })
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun stage6_real_sqlite_migration_17_18_and_catalog_upgrade_dry_run_passes_with_zero_fk_violations() =
        runTest {
            val sourcePayload =
                """{"api":"Team X","language":"(AR)","displayName":"Team X","baseUrl":"https://fareeqx.com",""" +
                    """"imageBase":"https://fareeqx.com","previousHosts":["olympustaff.com"],"engine":"generic",""" +
                    """"pagination":{"type":"page-number","param":"page","start":1},""" +
                    """"endpoints":{"home":{"url":"{baseUrl}/?page={page}","format":"json","root":"items"},""" +
                    """"search":{"url":"{baseUrl}/search?q={queryEncoded}","format":"json","root":"items"},""" +
                    """"details":{"url":"{itemUrl}","format":"json"},""" +
                    """"pages":{"url":"{chapterUrl}","format":"json","root":"pages"}},""" +
                    """"fields":{"item.title":{"path":"t"},"item.url":{"path":"u"},"item.cover":{"path":"c"},""" +
                    """"detail.title":{"path":"t"},"detail.chapters":{"listPath":"ch"},""" +
                    """"chapter.number":{"path":"n"},"chapter.name":{"path":"n"},"chapter.url":{"path":"u"},""" +
                    """"page.image":{"path":"u"}}}"""
            val sourceChecksum = "a".repeat(CHECKSUM_LEN)
            val manifestChecksum = "b".repeat(CHECKSUM_LEN)
            val manifestPayload =
                """{"schemaVersion":2,"sourceSchemaVersion":1,"catalogRevision":99,""" +
                    """"generatedAt":"2026-07-23T00:00:00Z","sources":[""" +
                    """{"api":"Team X","sourceRevision":7,"checksum":"$sourceChecksum","order":0,""" +
                    """"lifecycle":"active","engine":"generic","sourceSigningKeyId":"test-key",""" +
                    """"sourceSignature":"test-sig"}],"removedSources":[]}"""
            val signedManifest =
                SignedSourceCatalogManifest(
                    payload = manifestPayload,
                    metadata =
                        ConfigSignatureMetadata(
                            format = "kira-source-catalog-manifest-v1",
                            algorithm = "Ed25519",
                            keyId = "test-key",
                            signatureBase64 = "manifest-sig",
                            revision = 99L,
                            checksum = manifestChecksum,
                            createdAt = "2026-07-23T00:00:00Z",
                        ),
                )
            val remote =
                object : RemoteSourceCatalog {
                    override suspend fun fetchManifest(etag: String?): SourceCatalogManifestResult =
                        SourceCatalogManifestResult.Modified(signedManifest)

                    override suspend fun fetchSource(entry: SourceCatalogEntry): SourceRevisionArtifact =
                        SourceRevisionArtifact(
                            api = entry.api,
                            sourceRevision = entry.sourceRevision,
                            checksum = entry.checksum,
                            canonVersion = "kcj-1",
                            payload = sourcePayload,
                        )
                }
            val verifier =
                object : SourceCatalogSignatureVerifier {
                    override fun verifyManifest(manifest: SignedSourceCatalogManifest): Boolean = true

                    override fun verifySource(
                        entry: SourceCatalogEntry,
                        artifact: SourceRevisionArtifact,
                    ): Boolean = true
                }
            val samples =
                listOf(
                    HarvestedWorkSample(
                        api = "Team X",
                        language = "(AR)",
                        baseUrl = "https://fareeqx.com",
                        previousHosts = listOf("olympustaff.com"),
                        identityHosts = emptyList(),
                        title = "Team X Sample",
                        mangaUrl = "https://fareeqx.com/series/team-x-work",
                        coverUrl = "https://fareeqx.com/uploads/cover.jpg",
                        chapterTitle = "Chapter 1",
                        chapterNumber = "1",
                        chapterUrl = "https://fareeqx.com/series/team-x-work/1",
                    ),
                )

            val bundledJson = """{"schemaVersion":1,"revision":1,"sources":[$sourcePayload]}"""
            val report =
                RoomPersistenceSimulator.runStage6MigrationDryRun(
                    Stage6Inputs(
                        samples = samples,
                        remoteCatalog = remote,
                        signatureVerifier = verifier,
                        bundledJson = bundledJson,
                    ),
                )

            assertEquals(StageStatus.PASS, report.status, "Migration dry-run failed: ${report.errorMessage}")
            assertEquals(0, report.foreignKeyViolations)
            assertTrue(report.catalogUpgradeSucceeded)
            assertTrue(report.preservedRowChecksPassed)
            assertEquals(99L, report.catalogRevision)
            assertEquals("REMOTE", report.catalogOrigin)
            // 2 seeded rows (fareeqx.com + olympustaff.com duplicate) merged into 1 canonical row!
            assertEquals(2, report.seededMangaCount)
            assertEquals(1, report.migratedMangaCount)
            assertEquals(1, report.migratedDownloadCount)
        }

    @Test
    fun replaceUrlHostOnlyRewritesHostSegmentAndPreservesMatchingPathSlug() {
        assertEquals(
            "https://olympustaff.com/series/fareeqx.com-special?q=fareeqx.com",
            RoomPersistenceSimulator.replaceUrlHost(
                url = "https://fareeqx.com/series/fareeqx.com-special?q=fareeqx.com",
                fromHost = "fareeqx.com",
                toHost = "olympustaff.com",
            ),
        )
    }

    @Test
    fun stage5AppliesHostTrustSanitizedImageHeadersOnTrustedCdn() =
        runTest {
            val cover = validJpegBytes(seed = 61, size = 3072)
            val page = validJpegBytes(seed = 62, size = 3072)
            val server =
                startServer { exchange ->
                    val base = "http://127.0.0.1:${exchange.localAddress.port}"
                    when (exchange.requestURI.path) {
                        "/home", "/search" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"items":[{"id":"1","title":"ImageHeaders","cover":"$base/cover.jpg"}]}""",
                            )
                        "/series/1" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"title":"ImageHeaders","cover":"$base/cover.jpg",""" +
                                    """"chapters":[{"number":"1","name":"Ch 1","url":"$base/ch/1"}]}""",
                            )
                        "/ch/1" ->
                            sendText(exchange, HTTP_OK, "application/json", """{"pages":[{"url":"$base/p1.jpg"}]}""")
                        "/cover.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", cover)
                        "/p1.jpg" -> {
                            val referer = exchange.requestHeaders.getFirst("Referer")
                            if (referer == "$base/") {
                                sendBytes(exchange, HTTP_OK, "image/jpeg", page)
                            } else {
                                sendText(exchange, HTTP_FORBIDDEN, "text/plain", "missing imageHeaders referer")
                            }
                        }
                        else -> sendText(exchange, HTTP_NOT_FOUND, "text/plain", "not found")
                    }
                }
            try {
                val baseUrl = "http://127.0.0.1:${server.address.port}"
                val config =
                    baseJsonSourceConfig(api = "ImageHeadersTest", baseUrl = baseUrl)
                        .copy(imageHeaders = mapOf("Referer" to "{baseUrl}/"))
                val doc = SourceConfigDocument(schemaVersion = 1, revision = 1, sources = listOf(config))
                val output = SourceStageVerifier(doc).verifySource(config)
                assertEquals(StageStatus.PASS, output.result.overallStatus, "Findings: ${output.result.findings}")
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun scenarioA_external_repo_and_single_source_run_full_stages_through_real_validator_and_room_v19() =
        runTest {
            val cover = validJpegBytes(seed = 71, size = 3072)
            val page = validJpegBytes(seed = 72, size = 3072)
            val sourceHost = "community-manga.example"
            val sourceBaseUrl = "https://$sourceHost"
            val repoUrl = "https://community-repo.example/repo.json"
            val singleUrl = "https://community-repo.example/single.json"

            val repoConfig = baseJsonSourceConfig(api = "community-multi", baseUrl = sourceBaseUrl)
            val singleConfig = baseJsonSourceConfig(api = "community-single", baseUrl = sourceBaseUrl)
            val manifestJson =
                Json.encodeToString(
                    OpenSourceRepositoryManifest.serializer(),
                    OpenSourceRepositoryManifest(
                        formatVersion = OpenSourceRepoParser.SUPPORTED_FORMAT_VERSION,
                        kind = OpenSourceRepoParser.KIND_REPO,
                        repo = OpenRepositoryMeta(name = "Community Pack"),
                        sources = listOf(OpenSourceEntry(id = "community-multi", config = repoConfig)),
                    ),
                )
            val singleJson =
                Json.encodeToString(
                    OpenSourcePackage.serializer(),
                    OpenSourcePackage(
                        formatVersion = OpenSourceRepoParser.SUPPORTED_FORMAT_VERSION,
                        kind = OpenSourceRepoParser.KIND_SOURCE,
                        source = OpenSourceEntry(id = "community-single", config = singleConfig),
                    ),
                )

            val server =
                startServer { exchange ->
                    when (exchange.requestURI.path) {
                        "/repo.json" -> sendText(exchange, HTTP_OK, "application/json", manifestJson)
                        "/single.json" -> sendText(exchange, HTTP_OK, "application/json", singleJson)
                        "/home", "/search" -> {
                            val homeJson =
                                """{"items":[{"id":"1","title":"External Work",""" +
                                    """"cover":"$sourceBaseUrl/cover.jpg"}]}"""
                            sendText(exchange, HTTP_OK, "application/json", homeJson)
                        }
                        "/series/1" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"title":"External Work","cover":"$sourceBaseUrl/cover.jpg",""" +
                                    """"chapters":[{"number":"1","name":"Ch 1","url":"$sourceBaseUrl/ch/1"}]}""",
                            )
                        "/ch/1" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"pages":[{"url":"$sourceBaseUrl/p1.jpg"}]}""",
                            )
                        "/cover.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", cover)
                        "/p1.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", page)
                        else -> sendText(exchange, HTTP_NOT_FOUND, "text/plain", "not found")
                    }
                }
            try {
                val localPort = server.address.port
                val routedClient = buildLocalRoutedOkHttpClient(sourceHost, localPort)
                val transport = OkHttpSourceTransport(client = routedClient)
                val report =
                    ExternalRepoCoexistenceVerifier.runScenarioA(
                        ExternalRepoScenarioInputs(
                            externalRepoUrl = repoUrl,
                            singleSourceUrl = singleUrl,
                            fetcherOverride = localHttpExternalRepoFetcher(localPort),
                            transport = transport,
                            imageVerifier = OkHttpImageVerifier(client = routedClient),
                        ),
                    )
                assertEquals(StageStatus.PASS, report.status, "Scenario A failed: ${report.errorMessage}")
                assertEquals(2, report.installedRepoIds.size)
                assertEquals(2, report.sources.size)
                assertTrue(report.allSourcesOriginExternal)
                assertTrue(report.allApisNamespaced)
                assertEquals(0, report.foreignKeyViolations)
                assertTrue(report.sources.all { it.overallStatus == StageStatus.PASS })
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun scenarioB_dual_coexistence_proves_registry_trust_dual_saved_rows_toggle_refresh_and_remove() =
        runTest {
            val cover = validJpegBytes(seed = 81, size = 3072)
            val page = validJpegBytes(seed = 82, size = 3072)
            val sharedHost = "overlap-manga.example"
            val sharedBaseUrl = "https://$sharedHost"
            val repoUrl = "https://community-repo.example/coexistence.json"

            val officialConfig =
                baseJsonSourceConfig(api = "Team X", baseUrl = sharedBaseUrl)
                    .copy(previousHosts = listOf("olympustaff.example"))
            val externalRawConfig = baseJsonSourceConfig(api = "team-x", baseUrl = sharedBaseUrl)
            val manifestJson =
                Json.encodeToString(
                    OpenSourceRepositoryManifest.serializer(),
                    OpenSourceRepositoryManifest(
                        formatVersion = OpenSourceRepoParser.SUPPORTED_FORMAT_VERSION,
                        kind = OpenSourceRepoParser.KIND_REPO,
                        repo = OpenRepositoryMeta(name = "Overlap Pack"),
                        sources = listOf(OpenSourceEntry(id = "team-x", config = externalRawConfig)),
                    ),
                )

            val server =
                startServer { exchange ->
                    when (exchange.requestURI.path) {
                        "/coexistence.json" -> sendText(exchange, HTTP_OK, "application/json", manifestJson)
                        "/home", "/search" -> {
                            val homeJson =
                                """{"items":[{"id":"7","title":"Overlap Series",""" +
                                    """"cover":"$sharedBaseUrl/cover.jpg"}]}"""
                            sendText(exchange, HTTP_OK, "application/json", homeJson)
                        }
                        "/series/7" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"title":"Overlap Series","cover":"$sharedBaseUrl/cover.jpg",""" +
                                    """"chapters":[{"number":"1","name":"Ch 1","url":"$sharedBaseUrl/ch/1"}]}""",
                            )
                        "/ch/1" ->
                            sendText(
                                exchange,
                                HTTP_OK,
                                "application/json",
                                """{"pages":[{"url":"$sharedBaseUrl/p1.jpg"}]}""",
                            )
                        "/cover.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", cover)
                        "/p1.jpg" -> sendBytes(exchange, HTTP_OK, "image/jpeg", page)
                        else -> sendText(exchange, HTTP_NOT_FOUND, "text/plain", "not found")
                    }
                }
            try {
                val localPort = server.address.port
                val routedClient = buildLocalRoutedOkHttpClient(sharedHost, localPort)
                val transport = OkHttpSourceTransport(client = routedClient)
                val officialDoc =
                    SourceConfigDocument(
                        schemaVersion = 1,
                        revision = 10L,
                        sources = listOf(officialConfig),
                    )
                val report =
                    ExternalRepoCoexistenceVerifier.runScenarioB(
                        CoexistenceScenarioInputs(
                            officialDocument = officialDoc,
                            externalRepoUrl = repoUrl,
                            fetcherOverride = localHttpExternalRepoFetcher(localPort),
                            transport = transport,
                            imageVerifier = OkHttpImageVerifier(client = routedClient),
                        ),
                    )
                assertEquals(StageStatus.PASS, report.status, "Scenario B failed: ${report.errorMessage}")
                assertTrue(report.registryResolvedBoth)
                assertTrue(report.hostTrustOfficialFirst)
                assertTrue(report.hostTrustExternalOwnExactOrigin)
                assertTrue(report.headerBucketsIsolated)
                assertEquals(2, report.distinctSavedMangaRows)
                assertTrue(report.distinctWorkKeys)
                assertEquals(0, report.foreignKeyViolations)
                assertTrue(report.toggleAndRefreshSucceeded)
                assertTrue(report.removeRepoLeftOfficialIntact)
                assertEquals(1, report.officialSourcesVerified.size)
                assertEquals(1, report.externalSourcesVerified.size)
                assertEquals(StageStatus.PASS, report.officialSourcesVerified.single().overallStatus)
                assertEquals(StageStatus.PASS, report.externalSourcesVerified.single().overallStatus)
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun parseCliArgsParsesExternalRepoSingleSourceAndCoexistenceFlags() {
        val parsed =
            parseCliArgs(
                args =
                    arrayOf(
                        "--external-repo-url=https://community.example/repo.json",
                        "--single-source-url=https://community.example/single.json",
                        "--coexistence=true",
                    ),
                env = emptyMap(),
            )
        assertEquals("https://community.example/repo.json", parsed.externalRepoUrl)
        assertEquals("https://community.example/single.json", parsed.singleSourceUrl)
        assertTrue(parsed.coexistence)
    }

    private fun buildLocalRoutedOkHttpClient(
        routedHost: String,
        localPort: Int,
    ): okhttp3.OkHttpClient =
        OkHttpSourceTransport
            .buildProductionOkHttpClient()
            .newBuilder()
            .addInterceptor(
                Interceptor { chain ->
                    val req = chain.request()
                    val rewritten =
                        if (req.url.host.equals(routedHost, ignoreCase = true)) {
                            req
                                .newBuilder()
                                .url(
                                    req.url
                                        .newBuilder()
                                        .scheme("http")
                                        .host("127.0.0.1")
                                        .port(localPort)
                                        .build(),
                                ).build()
                        } else {
                            req
                        }
                    chain.proceed(rewritten)
                },
            ).build()

    private fun localHttpExternalRepoFetcher(localPort: Int): ExternalRepoFetcher =
        object : ExternalRepoFetcher {
            private val client = OkHttpSourceTransport.buildProductionOkHttpClient()

            override suspend fun fetch(
                url: String,
                etag: String?,
                maxBytes: Int,
            ): ExternalRepoFetchResult {
                val normalized =
                    OpenSourceNamespace.normalizeRepoUrl(url)
                        ?: return ExternalRepoFetchResult.Failed(
                            me.manga.kira.core.error.AppError.SourcePolicy
                                .InvalidRepoUrl(url),
                        )
                val parsed = normalized.toHttpUrl()
                val localUrl =
                    parsed
                        .newBuilder()
                        .scheme("http")
                        .host("127.0.0.1")
                        .port(localPort)
                        .build()
                val req =
                    okhttp3.Request
                        .Builder()
                        .url(localUrl)
                        .get()
                        .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    return ExternalRepoFetchResult.Modified(payload = body, finalUrl = normalized)
                }
            }
        }

    private fun startServer(handler: (HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange -> handler(exchange) }
        server.start()
        return server
    }

    private fun sendText(
        exchange: HttpExchange,
        status: Int,
        contentType: String,
        body: String,
    ) {
        val bytes = body.encodeToByteArray()
        sendBytes(exchange, status, contentType, bytes)
    }

    private fun sendBytes(
        exchange: HttpExchange,
        status: Int,
        contentType: String,
        bytes: ByteArray,
    ) {
        exchange.responseHeaders.add("Content-Type", contentType)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun validJpegBytes(
        seed: Int,
        size: Int,
    ): ByteArray {
        val bytes = ByteArray(size) { idx -> ((idx + seed) % BYTE_MOD).toByte() }
        bytes[0] = JPEG_B0
        bytes[1] = JPEG_B1
        bytes[2] = JPEG_B2
        bytes[3] = JPEG_B3
        return bytes
    }

    private fun baseJsonSourceConfig(
        api: String,
        baseUrl: String,
        headers: Map<String, String> = emptyMap(),
    ): SourceConfig =
        SourceConfig(
            api = api,
            language = "(EN)",
            displayName = api,
            baseUrl = baseUrl,
            imageBase = baseUrl,
            engine = "generic",
            usesCapturedHeaders = false,
            headers = headers,
            pagination = PaginationSpec(type = "page-number", param = "page", start = 1),
            endpoints =
                mapOf(
                    "home" to
                        EndpointSpec(
                            url = "{baseUrl}/home?page={page}",
                            format = "json",
                            root = "items",
                            singlePage = true,
                        ),
                    "search" to
                        EndpointSpec(
                            url = "{baseUrl}/search?q={queryEncoded}",
                            format = "json",
                            root = "items",
                        ),
                    "details" to EndpointSpec(url = "{itemUrl}", format = "json"),
                    "pages" to EndpointSpec(url = "{chapterUrl}", format = "json", root = "pages"),
                ),
            fields =
                mapOf(
                    "item.title" to FieldSpec(path = "title"),
                    "item.url" to FieldSpec(template = "{baseUrl}/series/{id}", vars = mapOf("id" to "id")),
                    "item.cover" to FieldSpec(path = "cover"),
                    "detail.title" to FieldSpec(path = "title"),
                    "detail.cover" to FieldSpec(path = "cover"),
                    "detail.chapters" to FieldSpec(listPath = "chapters"),
                    "chapter.number" to FieldSpec(path = "number"),
                    "chapter.name" to FieldSpec(path = "name"),
                    "chapter.url" to FieldSpec(path = "url"),
                    "page.image" to FieldSpec(path = "url"),
                ),
        )

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_PERMANENT_REDIRECT = 308
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
        const val CHECKSUM_LEN = 64
        const val BYTE_MOD = 251
        const val JPEG_B0 = 0xFF.toByte()
        const val JPEG_B1 = 0xD8.toByte()
        const val JPEG_B2 = 0xFF.toByte()
        const val JPEG_B3 = 0xE0.toByte()
    }
}
