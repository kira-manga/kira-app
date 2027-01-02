package me.manga.kira.sources.engine

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.filters.FilterSelections
import me.manga.kira.domain.model.home.FeaturedManga
import me.manga.kira.domain.model.home.HomeChapterRef
import me.manga.kira.domain.model.home.HomeFeedItem
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.source.contracts.SourceEngineError
import me.manga.kira.source.contracts.SourceEngineResult
import me.manga.kira.source.contracts.SourceMangaRef
import me.manga.kira.source.engine.GenericSourceEngine
import me.manga.kira.sources.contracts.CloudflareChallengeSignal
import me.manga.kira.sources.contracts.HeaderStore
import me.manga.kira.sources.contracts.HttpExecutor
import me.manga.kira.sources.contracts.MangaSourceClient
import me.manga.kira.sources.contracts.SensitiveHttpExecutor
import me.manga.kira.sources.contracts.SourceBaseUrlProvider
import me.manga.kira.sources.contracts.SourceHttpMethod
import me.manga.kira.sources.contracts.SourceP256Session
import me.manga.kira.sources.contracts.SourceRequest
import me.manga.kira.sources.contracts.SourceSessionCryptography
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import me.manga.kira.source.contracts.SourceChapter as SharedChapter
import me.manga.kira.source.contracts.SourceFilterSelections as SharedFilterSelections
import me.manga.kira.source.contracts.SourceHttpMethod as SharedHttpMethod
import me.manga.kira.source.contracts.SourceP256Session as SharedP256Session
import me.manga.kira.source.contracts.SourceRequest as SharedRequest
import me.manga.kira.source.contracts.SourceResponse as SharedResponse
import me.manga.kira.source.contracts.SourceSensitiveTransport as SharedSensitiveTransport
import me.manga.kira.source.contracts.SourceSessionCryptography as SharedSessionCryptography
import me.manga.kira.source.contracts.model.SourceConfig as SharedSourceConfig
import me.manga.kira.source.contracts.model.SourceConfigDocument as SharedSourceConfigDocument

/**
 * App-domain adapter for the shared config-driven engine.
 *
 * Source execution, extraction, filtering, pagination, and request composition live in the pinned
 * `me.manga.kira.source:source-engine` package used by both the app and backend previews. This
 * adapter owns only app-specific ports, result/error translation, and domain-model mapping.
 *
 * A configuration failure or runtime failure is returned to the caller. No legacy source adapter
 * is inferred, and an absent catalog source cannot become executable through this class.
 */
@Suppress("LongParameterList")
class GenericSourceClient(
    private val config: SourceConfig,
    http: HttpExecutor,
    headerStore: HeaderStore,
    cloudflare: CloudflareChallengeSignal? = null,
    private val baseUrlProvider: SourceBaseUrlProvider? = null,
    sensitiveHttp: SensitiveHttpExecutor? = null,
    sessionCryptography: SourceSessionCryptography? = null,
) : MangaSourceClient {
    private val engine =
        GenericSourceEngine(
            config = config.toSharedConfig(),
            http = { request ->
                val verb = resolveActiveVerb()
                val enriched = enrichRequestHeaders(request.toAppRequest(), verb, headerStore)
                http.execute(enriched).toSharedResponse()
            },
            headerStore = { api -> headerStore.headersFor(api) },
            cloudflare = cloudflare?.let { signal -> { api, url -> signal.onChallenge(api, url) } },
            baseUrlProvider = baseUrlProvider?.let { provider -> { api -> provider.baseUrlFor(api) } },
            sensitiveHttp =
                sensitiveHttp?.let { transport ->
                    SharedSensitiveTransport { request, maxResponseBytes ->
                        transport.execute(request.toAppRequest(), maxResponseBytes).toSharedResponse()
                    }
                },
            sessionCryptography = sessionCryptography?.toSharedCryptography(),
        )

    override val api: String = engine.api

    override suspend fun home(page: Int): AppResult<List<HomeFeedItem>> =
        withContext(ActiveVerbContext("home")) {
            engine.home(page).toAppResult { items ->
                items.map { item ->
                    HomeFeedItem(
                        api = item.api,
                        language = item.language,
                        title = item.title,
                        url = item.url,
                        coverUrl = item.coverUrl,
                        rating = item.rating,
                        genres = item.genres,
                        recentChapters =
                            item.recentChapters.map { chapter ->
                                HomeChapterRef(
                                    number = chapter.number,
                                    url = chapter.url,
                                    isDownloaded = false,
                                )
                            },
                    )
                }
            }
        }

    override suspend fun featured(page: Int): AppResult<List<FeaturedManga>> =
        withContext(ActiveVerbContext("featured")) {
            engine.featured(page).toAppResult { items ->
                items.map { item ->
                    FeaturedManga(
                        api = item.api,
                        language = item.language,
                        title = item.title,
                        url = item.url,
                        coverUrl = item.coverUrl,
                    )
                }
            }
        }

    override suspend fun search(
        query: String,
        page: Int,
        filters: FilterSelections,
    ): AppResult<List<HomeFeedItem>> =
        withContext(ActiveVerbContext("search")) {
            engine
                .search(
                    query = query,
                    page = page,
                    filters = SharedFilterSelections(filters.byId),
                ).toAppResult { items ->
                    items.map { item ->
                        HomeFeedItem(
                            api = item.api,
                            language = item.language,
                            title = item.title,
                            url = item.url,
                            coverUrl = item.coverUrl,
                            rating = item.rating,
                            genres = item.genres,
                            recentChapters =
                                item.recentChapters.map { chapter ->
                                    HomeChapterRef(
                                        number = chapter.number,
                                        url = chapter.url,
                                        isDownloaded = false,
                                    )
                                },
                        )
                    }
                }
        }

    override suspend fun details(manga: Manga): AppResult<MangaDetails> =
        withContext(DetailsVerbContext(hasChaptersEndpoint = "chapters" in config.endpoints)) {
            engine.details(manga.toSharedRef()).toAppResult { details ->
                MangaDetails(
                    api = details.api,
                    language = details.language,
                    title = details.title,
                    url = details.url,
                    coverUrl = details.coverUrl,
                    description = details.description,
                    author = details.author,
                    rating = details.rating,
                    status = details.status,
                    genres = details.genres,
                    chapters =
                        details.chapters.map { chapter ->
                            Chapter(
                                number = chapter.number,
                                name = chapter.name,
                                url = chapter.url,
                                date = chapter.date,
                                isDownloaded = false,
                                isBookmarked = false,
                            )
                        },
                )
            }
        }

    override fun pages(
        manga: Manga,
        chapter: Chapter,
    ): Flow<AppResult<List<Page>>> =
        flow {
            val result =
                withContext(ActiveVerbContext("pages")) {
                    engine
                        .pages(
                            manga = manga.toSharedRef(),
                            chapter =
                                SharedChapter(
                                    number = chapter.number,
                                    name = chapter.name,
                                    url = chapter.url,
                                    date = chapter.date,
                                ),
                        ).toAppResult { pages ->
                            pages.map { page -> Page(url = page.url, headers = page.headers) }
                        }
                }
            emit(result)
        }

    private suspend fun resolveActiveVerb(): String? {
        val ctx = currentCoroutineContext()
        ctx[DetailsVerbContext]?.let { return it.nextVerb() }
        return ctx[ActiveVerbContext]?.verb
    }

    private suspend fun enrichRequestHeaders(
        request: SourceRequest,
        verb: String?,
        headerStore: HeaderStore,
    ): SourceRequest {
        val endpointHeaders = verb?.let { config.endpoints[it]?.headers }.orEmpty()
        val needsBrowserPolicy = config.defaultHeadersPolicy.equals(BROWSER_HEADERS_POLICY, ignoreCase = true)
        if (endpointHeaders.isEmpty() && !needsBrowserPolicy) return request

        val effectiveBase = baseUrlProvider?.baseUrlFor(config.api)?.takeIf { it.isNotBlank() } ?: config.baseUrl
        val merged = LinkedHashMap<String, String>(request.headers)
        if (endpointHeaders.isNotEmpty()) {
            val capturedKeys =
                if (config.usesCapturedHeaders) {
                    headerStore.headersFor(config.api).keys.mapTo(hashSetOf()) { it.trim().lowercase() }
                } else {
                    emptySet()
                }
            for ((rawName, rawValue) in endpointHeaders) {
                val lowerName = rawName.trim().lowercase()
                if (lowerName in capturedKeys) continue
                val expanded =
                    rawValue
                        .replace("{baseUrl}", effectiveBase.trimEnd('/'))
                        .replace("{imageBase}", config.imageBase.trimEnd('/'))
                merged.keys.removeAll { it.trim().lowercase() == lowerName }
                merged[rawName] = expanded
            }
        }
        if (needsBrowserPolicy && merged.keys.none { it.trim().equals("user-agent", ignoreCase = true) }) {
            merged["User-Agent"] = DEFAULT_BROWSER_USER_AGENT
        }
        return request.copy(headers = merged)
    }

    private class ActiveVerbContext(
        val verb: String,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ActiveVerbContext>
    }

    private class DetailsVerbContext(
        private val hasChaptersEndpoint: Boolean,
    ) : AbstractCoroutineContextElement(Key) {
        private var calls = 0

        fun nextVerb(): String {
            val index = calls++
            return if (index == 0 || !hasChaptersEndpoint) "details" else "chapters"
        }

        companion object Key : CoroutineContext.Key<DetailsVerbContext>
    }

    companion object {
        const val BROWSER_HEADERS_POLICY = "browser"
        const val DEFAULT_BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    }
}

private val configBridgeEncodeJson =
    Json {
        encodeDefaults = true
        explicitNulls = false
    }

/**
 * Pinned `me.manga.kira.source:source-engine:0.2.7` does not yet declare the Phase 1 additive
 * app-contract fields (`trustedDomainSuffixes`, `imageHeaders`, `defaultHeadersPolicy`,
 * `identityHosts`, `EndpointSpec.headers`/`challengeMarkers`/`pageStart`). Ignore unknown keys
 * on decode into the pinned shared contract while keeping strict encoding on the app side.
 */
private val configBridgeDecodeJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

internal fun SourceConfig.toSharedConfig(): SharedSourceConfig {
    val raw = configBridgeEncodeJson.encodeToString(SourceConfig.serializer(), this)
    return configBridgeDecodeJson.decodeFromString(SharedSourceConfig.serializer(), raw)
}

internal fun SourceConfigDocument.toSharedDocument(): SharedSourceConfigDocument {
    val raw = configBridgeEncodeJson.encodeToString(SourceConfigDocument.serializer(), this)
    return configBridgeDecodeJson.decodeFromString(SharedSourceConfigDocument.serializer(), raw)
}

private fun SourceSessionCryptography.toSharedCryptography(): SharedSessionCryptography {
    val delegate = this
    return object : SharedSessionCryptography {
        override suspend fun createP256Session(): SharedP256Session = delegate.createP256Session().toSharedSession()

        override suspend fun sha256(input: ByteArray): ByteArray = delegate.sha256(input)

        override suspend fun sha384(input: ByteArray): ByteArray = delegate.sha384(input)

        override suspend fun hmacSha384(
            key: ByteArray,
            input: ByteArray,
        ): ByteArray = delegate.hmacSha384(key, input)

        override suspend fun decryptChaCha20Poly1305(
            key: ByteArray,
            nonce: ByteArray,
            ciphertextAndTag: ByteArray,
            associatedData: ByteArray,
        ): ByteArray = delegate.decryptChaCha20Poly1305(key, nonce, ciphertextAndTag, associatedData)
    }
}

private fun SourceP256Session.toSharedSession(): SharedP256Session {
    val delegate = this
    return object : SharedP256Session {
        override val publicKey: ByteArray
            get() = delegate.publicKey

        override suspend fun sharedSecret(peerPublicKey: ByteArray): ByteArray = delegate.sharedSecret(peerPublicKey)

        override fun close() = delegate.close()
    }
}

private fun SharedRequest.toAppRequest(): SourceRequest =
    SourceRequest(
        url = url,
        method =
            when (method) {
                SharedHttpMethod.GET -> SourceHttpMethod.GET
                SharedHttpMethod.POST_FORM -> SourceHttpMethod.POST_FORM
                SharedHttpMethod.POST_JSON -> SourceHttpMethod.POST_JSON
            },
        headers = headers,
        formBody = formBody,
        jsonBody = jsonBody,
    )

private fun me.manga.kira.sources.contracts.SourceResponse.toSharedResponse(): SharedResponse =
    SharedResponse(
        status = status,
        body = body,
        headers = headers,
        finalUrl = finalUrl,
    )

private fun Manga.toSharedRef(): SourceMangaRef =
    SourceMangaRef(
        api = api,
        language = language,
        title = title,
        url = url,
        coverUrl = coverUrl,
    )

private inline fun <T, R> SourceEngineResult<T>.toAppResult(transform: (T) -> R): AppResult<R> =
    when (this) {
        is SourceEngineResult.Success -> AppResult.Success(transform(value))
        is SourceEngineResult.Failure -> AppResult.Failure(error.toAppError())
    }

private fun SourceEngineError.toAppError(): AppError =
    when (this) {
        is SourceEngineError.Required -> AppError.Validation.Required(field)
        is SourceEngineError.Http -> AppError.Network.Http(status)
        SourceEngineError.NoConnectivity -> AppError.Network.NoConnectivity()
        SourceEngineError.Timeout -> AppError.Network.Timeout()
        SourceEngineError.InvalidResponse -> AppError.Network.Serialization()
        is SourceEngineError.Unexpected -> AppError.Unexpected("generic source error ($category)")
    }
