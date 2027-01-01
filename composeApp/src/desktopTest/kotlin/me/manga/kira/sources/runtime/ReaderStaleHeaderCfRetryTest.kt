package me.manga.kira.sources.runtime

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.intercept.Interceptor
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.size.Size
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.filters.FilterSelections
import me.manga.kira.domain.model.home.FeaturedManga
import me.manga.kira.domain.model.home.HomeFeedItem
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.presentation.features.webview.ui.viewmodel.WebViewViewModel
import me.manga.kira.sources.contracts.MangaSourceClient
import me.manga.kira.sources.contracts.SourceRegistry
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import me.manga.kira.sources.contracts.model.SourceCatalogSnapshot
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.toRuntimeDescriptor
import me.manga.kira.ui.reader.sourceImageApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderStaleHeaderCfRetryTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun retryingFailedReaderPageSendsFreshCapturedCookiesInsteadOfStalePageHeaders() =
        runTest(dispatcher) {
            val capturedStore =
                mutableMapOf<String, Map<String, String>>(
                    "Lekmanga" to mapOf("Cookie" to "cf_clearance=stale", "User-Agent" to "OldUA/1.0"),
                )
            val descriptors =
                mapOf(
                    "Lekmanga" to
                        descriptor(
                            api = "Lekmanga",
                            usesCapturedHeaders = true,
                            staticHeaders = mapOf("Referer" to "https://mangaleknet.com/"),
                        ),
                )
            val observed = mutableListOf<Map<String, String>>()
            val loader = createReaderImageLoader(descriptors, capturedStore, observed)
            try {
                val stalePageRequest =
                    ImageRequest
                        .Builder(PlatformContext.INSTANCE)
                        .data("https://mangaleknet.com/p/1.webp")
                        .sourceImageApi("Lekmanga")
                        .httpHeaders(
                            NetworkHeaders
                                .Builder()
                                .add("Cookie", "cf_clearance=stale")
                                .add("User-Agent", "OldUA/1.0")
                                .add("Referer", "https://mangaleknet.com/")
                                .build(),
                        ).size(Size.ORIGINAL)
                        .build()

                loader.execute(stalePageRequest)
                assertEquals("cf_clearance=stale", observed.last()["cookie"])

                // Simulate solving Cloudflare in WebView and persisting fresh headers to DataStore.
                capturedStore["Lekmanga"] =
                    mapOf("Cookie" to "cf_clearance=fresh_after_cf", "User-Agent" to "FreshUA/2.0")

                // Retry executes with the original Page's stale ImageRequest headers; the interceptor
                // must merge fresh store headers over stale page.headers for the trusted source API.
                loader.execute(stalePageRequest)
                assertEquals(
                    mapOf(
                        "referer" to "https://mangaleknet.com/",
                        "cookie" to "cf_clearance=fresh_after_cf",
                        "user-agent" to "FreshUA/2.0",
                    ),
                    observed.last(),
                )
            } finally {
                loader.shutdown()
            }
        }

    @Test
    fun captureFreeSourceNeverLeaksOrBorrowsSharedHostCookies() =
        runTest(dispatcher) {
            val capturedStore =
                mutableMapOf<String, Map<String, String>>(
                    "CookieSource" to mapOf("Cookie" to "cf_clearance=secret_other_source"),
                )
            val descriptors =
                mapOf(
                    "NoCaptureSource" to descriptor(api = "NoCaptureSource", usesCapturedHeaders = false),
                    "CookieSource" to descriptor(api = "CookieSource", usesCapturedHeaders = true),
                )
            val observed = mutableListOf<Map<String, String>>()
            val loader =
                createReaderImageLoader(
                    descriptors = descriptors,
                    capturedStore = capturedStore,
                    observed = observed,
                    sharedHost = "shared.cdn.test",
                    defaultHostApi = "CookieSource",
                )
            try {
                // Case 1: empty prepopulated headers (resolvedSourceHeaders(emptyMap())) tagged with capture-free API.
                val resolvedEmpty =
                    ImageRequest
                        .Builder(PlatformContext.INSTANCE)
                        .data("https://shared.cdn.test/page/1.jpg")
                        .sourceImageApi("NoCaptureSource")
                        .resolvedSourceHeaders(emptyMap())
                        .size(Size.ORIGINAL)
                        .build()
                loader.execute(resolvedEmpty)
                assertEquals(emptyMap(), observed.last())

                // Case 2: plain request tagged with capture-free API on a host shared with CookieSource.
                val inferredEmpty =
                    ImageRequest
                        .Builder(PlatformContext.INSTANCE)
                        .data("https://shared.cdn.test/page/2.jpg")
                        .sourceImageApi("NoCaptureSource")
                        .size(Size.ORIGINAL)
                        .build()
                loader.execute(inferredEmpty)
                assertEquals(emptyMap(), observed.last())
            } finally {
                loader.shutdown()
            }
        }

    @Test
    fun webViewViewModelPersistHeadersAwaitsInFlightSaveBeforeReturning() =
        runTest(dispatcher) {
            val persisted = mutableMapOf<String, Map<String, String>>()
            val gate = CompletableDeferred<Unit>()
            val writeStarted = CompletableDeferred<Unit>()
            val persistence =
                SourceHeaderPersistence(
                    readHeaders = { api -> persisted[api] },
                    writeHeaders = { api, headers ->
                        writeStarted.complete(Unit)
                        gate.await()
                        persisted[api] = headers
                        true
                    },
                    ioDispatcher = dispatcher,
                )
            val vm =
                WebViewViewModel(
                    headerPersistence = persistence,
                    sourceRegistry = StubSourceRegistry("Lekmanga"),
                    hostTrust = SourceHostTrust { api, host -> api == "Lekmanga" && host == "mangaleknet.com" },
                )

            vm.saveHeaders(
                headers = mapOf("Cookie" to "cf_clearance=fresh"),
                api = "Lekmanga",
                sourceUrl = "https://mangaleknet.com/manga/x/",
            )
            dispatcher.scheduler.runCurrent()
            writeStarted.await()
            gate.complete(Unit)

            // Dismissal with empty headers must wait until the in-flight save finishes committing.
            val ok = vm.persistHeaders(headers = null, api = "Lekmanga", sourceUrl = "https://mangaleknet.com/manga/x/")
            assertTrue(ok)
            assertEquals(mapOf("Cookie" to "cf_clearance=fresh"), persisted["Lekmanga"])
        }

    private fun createReaderImageLoader(
        descriptors: Map<String, RuntimeSourceDescriptor>,
        capturedStore: Map<String, Map<String, String>>,
        observed: MutableList<Map<String, String>>,
        sharedHost: String = "mangaleknet.com",
        defaultHostApi: String = "Lekmanga",
    ): ImageLoader {
        val ownsHost: (String, String) -> Boolean = { api, host ->
            api in descriptors && host == sharedHost
        }
        val headersForApi: suspend (String) -> Map<String, String> = { api ->
            sourceImageHeaders(descriptors[api]) { capturedStore[api].orEmpty() }
        }
        return ImageLoader
            .Builder(PlatformContext.INSTANCE)
            .diskCache(null)
            .components {
                add(
                    CoilSourceHeaderInterceptor(
                        ownsHost = ownsHost,
                        apiForHost = { host -> if (host == sharedHost) defaultHostApi else null },
                        headersForApi = headersForApi,
                        headersForHost = { host ->
                            if (host == sharedHost) headersForApi(defaultHostApi) else emptyMap()
                        },
                    ),
                )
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

    private fun descriptor(
        api: String,
        usesCapturedHeaders: Boolean,
        staticHeaders: Map<String, String> = emptyMap(),
    ): RuntimeSourceDescriptor =
        SourceConfig(
            api = api,
            language = "(AR)",
            displayName = api,
            baseUrl = "https://mangaleknet.com",
            imageBase = "https://mangaleknet.com",
            engine = "generic",
            headers = staticHeaders,
            usesCapturedHeaders = usesCapturedHeaders,
        ).toRuntimeDescriptor()

    private class StubSourceRegistry(
        private val activeApi: String,
    ) : SourceRegistry {
        override val catalog: Flow<SourceCatalogSnapshot> = emptyFlow()

        override fun get(api: String): MangaSourceClient? = if (api == activeApi) StubClient(api) else null

        override fun isConfigBacked(api: String): Boolean = api == activeApi

        override fun descriptor(api: String): RuntimeSourceDescriptor? = null

        override fun genericDescriptors(): List<RuntimeSourceDescriptor> = emptyList()
    }

    private class StubClient(
        override val api: String,
    ) : MangaSourceClient {
        override suspend fun home(page: Int): AppResult<List<HomeFeedItem>> = error("unused")

        override suspend fun featured(page: Int): AppResult<List<FeaturedManga>> = error("unused")

        override suspend fun search(
            query: String,
            page: Int,
            filters: FilterSelections,
        ): AppResult<List<HomeFeedItem>> = error("unused")

        override suspend fun details(manga: Manga): AppResult<MangaDetails> = error("unused")

        override fun pages(
            manga: Manga,
            chapter: Chapter,
        ): Flow<AppResult<List<Page>>> = error("unused")
    }
}
