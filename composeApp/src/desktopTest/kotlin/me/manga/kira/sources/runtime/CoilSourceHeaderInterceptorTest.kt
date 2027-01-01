package me.manga.kira.sources.runtime

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.intercept.Interceptor
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.size.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.presentation.common.componants.images.buildSourceImageRequest
import me.manga.kira.ui.reader.sourceImageApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class CoilSourceHeaderInterceptorTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun authoritative_empty_headers_cannot_inherit_another_sources_shared_host_credentials() = runTest(dispatcher) {
        var hostReads = 0
        val observed = mutableListOf<Map<String, String>>()
        val loader = ImageLoader.Builder(PlatformContext.INSTANCE).diskCache(null).components {
            add(CoilSourceHeaderInterceptor { host ->
                assertEquals("shared.test", host)
                hostReads++
                // Simulates the older source owning the same host as a capture-free source.
                mapOf("Cookie" to "other-source-fixture")
            })
            add(Interceptor { chain ->
                observed += chain.request.httpHeaders.asMap().mapValues { it.value.joinToString(", ") }
                // Terminate at the real interceptor boundary: no HTTP, image decode or UI automation.
                ErrorResult(null, chain.request, IllegalStateException("fixture end"))
            })
        }.build()
        try {
            val request = ImageRequest.Builder(PlatformContext.INSTANCE).data("https://shared.test/page.webp")
                .size(Size.ORIGINAL).build()
            loader.execute(request.newBuilder().resolvedSourceHeaders(emptyMap()).build())
            assertEquals(0, hostReads)
            assertEquals(emptyMap(), observed.last())
            loader.execute(request.newBuilder().resolvedSourceHeaders(mapOf("Referer" to "https://a.test/")).build())
            assertEquals(0, hostReads)
            assertEquals(mapOf("referer" to "https://a.test/"), observed.last())
            loader.execute(request)
            assertEquals(1, hostReads)
            assertEquals(mapOf("cookie" to "other-source-fixture"), observed.last())
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun prepopulatedSensitiveHeadersAreStrippedOnForeignHostAndMissingApi() =
        runTest(dispatcher) {
            val observed = mutableListOf<Map<String, String>>()
            val loader = createTrustAwareLoader(observed)
            try {
                val headers = sensitiveHeadersFixture()
                val foreign =
                    ImageRequest
                        .Builder(PlatformContext.INSTANCE)
                        .data("https://evil.test/page.jpg")
                        .sourceImageApi("source-a")
                        .httpHeaders(headers)
                        .size(Size.ORIGINAL)
                        .build()
                loader.execute(foreign)
                assertEquals(SAFE_HEADERS_EXPECTED, observed.last())

                val unknownApi =
                    ImageRequest
                        .Builder(PlatformContext.INSTANCE)
                        .data("https://trusted.test/page.jpg")
                        .httpHeaders(headers)
                        .size(Size.ORIGINAL)
                        .build()
                loader.execute(unknownApi)
                assertEquals(SAFE_HEADERS_EXPECTED, observed.last())
            } finally {
                loader.shutdown()
            }
        }

    @Test
    fun prepopulatedSensitiveHeadersArePreservedOnTrustedSubdomain() =
        runTest(dispatcher) {
            val observed = mutableListOf<Map<String, String>>()
            val loader = createTrustAwareLoader(observed)
            try {
                val trusted =
                    ImageRequest
                        .Builder(PlatformContext.INSTANCE)
                        .data("https://cdn.trusted.test/page.jpg")
                        .sourceImageApi("source-a")
                        .httpHeaders(sensitiveHeadersFixture())
                        .size(Size.ORIGINAL)
                        .build()
                loader.execute(trusted)
                assertEquals(
                    mapOf(
                        "cookie" to "cf_clearance=secret",
                        "authorization" to "Bearer tok",
                        "proxy-authorization" to "Basic p",
                        "referer" to "https://trusted.test/",
                        "user-agent" to "KiraTest/1.0",
                    ),
                    observed.last(),
                )
            } finally {
                loader.shutdown()
            }
        }

    private fun createTrustAwareLoader(observed: MutableList<Map<String, String>>): ImageLoader {
        val ownsHost: (String, String) -> Boolean = { api, host ->
            api == "source-a" && (host == "trusted.test" || host.endsWith(".trusted.test"))
        }
        return ImageLoader
            .Builder(PlatformContext.INSTANCE)
            .diskCache(null)
            .components {
                add(CoilSourceHeaderInterceptor(ownsHost = ownsHost) { emptyMap() })
                add(
                    Interceptor { chain ->
                        observed +=
                            chain.request.httpHeaders
                                .asMap()
                                .mapValues { it.value.joinToString(", ") }
                        ErrorResult(null, chain.request, IllegalStateException("fixture end"))
                    },
                )
            }.build()
    }

    private fun sensitiveHeadersFixture(): NetworkHeaders =
        NetworkHeaders
            .Builder()
            .add("Cookie", "cf_clearance=secret")
            .add("Authorization", "Bearer tok")
            .add("Proxy-Authorization", "Basic p")
            .add("Referer", "https://trusted.test/")
            .add("User-Agent", "KiraTest/1.0")
            .build()

    @Test
    fun buildSourceImageRequestAttachesSourceApiAndSanitizesUntrustedHosts() {
        val trust = SourceHostTrust { api, host -> api == "source-a" && host == "trusted.test" }
        val headers =
            mapOf(
                "Cookie" to "cf_clearance=secret",
                "Referer" to "https://trusted.test/",
            )

        val foreign =
            buildSourceImageRequest(
                context = PlatformContext.INSTANCE,
                url = "https://foreign.test/cover.jpg",
                headers = headers,
                api = "source-a",
                hostTrust = trust,
            )
        assertEquals("source-a", foreign.sourceImageApi)
        assertEquals(mapOf("referer" to listOf("https://trusted.test/")), foreign.httpHeaders.asMap())

        val trusted =
            buildSourceImageRequest(
                context = PlatformContext.INSTANCE,
                url = "https://trusted.test/cover.jpg",
                headers = headers,
                api = "source-a",
                hostTrust = trust,
            )
        assertEquals("source-a", trusted.sourceImageApi)
        assertEquals(
            mapOf(
                "cookie" to listOf("cf_clearance=secret"),
                "referer" to listOf("https://trusted.test/"),
            ),
            trusted.httpHeaders.asMap(),
        )
    }

    private companion object {
        val SAFE_HEADERS_EXPECTED =
            mapOf("referer" to "https://trusted.test/", "user-agent" to "KiraTest/1.0")
    }
}
