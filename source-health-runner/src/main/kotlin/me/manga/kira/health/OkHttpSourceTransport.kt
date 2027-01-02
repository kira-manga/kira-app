package me.manga.kira.health

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.manga.kira.core.identity.CanonicalUrlNormalizer
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.network.SourceRequestHeaderSanitizer
import me.manga.kira.sources.contracts.HttpExecutor
import me.manga.kira.sources.contracts.SensitiveHttpExecutor
import me.manga.kira.sources.contracts.SourceHttpMethod
import me.manga.kira.sources.contracts.SourceRequest
import me.manga.kira.sources.contracts.SourceResponse
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Production-faithful OkHttp transport used by `:source-health-runner`.
 *
 * - Disables automatic redirects (`followRedirects(false)`, `followSslRedirects(false)`),
 *   caching (`cache(null)`), and cookies (`CookieJar.NO_COOKIES`).
 * - NEVER injects a browser `User-Agent` unless supplied by `SourceConfig.headers`; otherwise
 *   sends the selected OkHttp profile UA (`okhttp/5.3.2` default or `okhttp/4.12.0`).
 * - Records every HTTP hop into [ProbeTrace] for redirect/domain-drift/CF/lazy-load analysis.
 */
class OkHttpSourceTransport(
    val uaProfile: UaProfile = UaProfile.OKHTTP_5_3_2,
    val client: OkHttpClient = buildProductionOkHttpClient(),
    private val hostTrust: SourceHostTrust = SourceHostTrust { _, _ -> false },
    private val sourceApiForRedirect: () -> String? = { null },
) : HttpExecutor,
    SensitiveHttpExecutor {
    private val traces = CopyOnWriteArrayList<ProbeTrace>()
    private val rawBodyByUrl = LinkedHashMap<String, String>()

    fun clearTraces() {
        traces.clear()
        synchronized(rawBodyByUrl) {
            rawBodyByUrl.clear()
        }
    }

    fun snapshotTraces(): List<ProbeTrace> = traces.toList()

    fun rawBodyFor(url: String): String? = synchronized(rawBodyByUrl) { rawBodyByUrl[url] }

    override suspend fun execute(request: SourceRequest): SourceResponse =
        withContext(Dispatchers.IO) {
            if (request.method != SourceHttpMethod.GET) {
                executeSingleHop(request, maxResponseBytes = MAX_TEXT_RESPONSE_BYTES, redactHeaders = false)
            } else {
                executeGetWithManualRedirects(request)
            }
        }

    override suspend fun execute(
        request: SourceRequest,
        maxResponseBytes: Int,
    ): SourceResponse =
        withContext(Dispatchers.IO) {
            require(maxResponseBytes > 0) { "maxResponseBytes must be positive" }
            executeSingleHop(request, maxResponseBytes = maxResponseBytes, redactHeaders = true)
        }

    private fun executeGetWithManualRedirects(initialRequest: SourceRequest): SourceResponse {
        var currentUrl = initialRequest.url
        var currentHeaders = initialRequest.headers
        var hops = 0
        while (true) {
            val stepRequest = initialRequest.copy(url = currentUrl, headers = currentHeaders)
            val response = executeSingleHop(stepRequest, MAX_TEXT_RESPONSE_BYTES, redactHeaders = false)
            val location =
                response.headers.entries
                    .firstOrNull { it.key.equals("Location", ignoreCase = true) }
                    ?.value
            val isRedirect = response.status in HTTP_REDIRECT_START..HTTP_REDIRECT_END && !location.isNullOrBlank()
            if (!isRedirect || hops >= MAX_REDIRECTS) {
                return response.copy(finalUrl = currentUrl)
            }
            val nextUrl = resolveRedirectUrl(currentUrl, location) ?: return response.copy(finalUrl = currentUrl)
            val prevOrigin = CanonicalUrlNormalizer.extractOrigin(currentUrl)
            val nextOrigin = CanonicalUrlNormalizer.extractOrigin(nextUrl)
            if (prevOrigin != nextOrigin) {
                currentHeaders =
                    SourceRequestHeaderSanitizer.sanitizeForApi(
                        api = sourceApiForRedirect(),
                        url = nextUrl,
                        headers = currentHeaders,
                        hostTrust = hostTrust,
                    )
            }
            currentUrl = nextUrl
            hops++
        }
    }

    private fun executeSingleHop(
        request: SourceRequest,
        maxResponseBytes: Int,
        redactHeaders: Boolean,
    ): SourceResponse {
        val startedNs = System.nanoTime()
        val okRequest = buildOkHttpRequest(request)
        val headerNames = okRequest.headers.names().sorted()
        return client.newCall(okRequest).execute().use { response ->
            val bodyBytes = readBoundedBytes(response.body?.byteStream(), maxResponseBytes)
            val bodyText = bodyBytes.decodeToString()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
            val locationHeader = response.header("Location")
            val resolvedLocation = locationHeader?.let { resolveRedirectUrl(request.url, it) ?: it }
            val responseHeaders =
                response.headers.names().associateWith { name ->
                    response.headers(name).joinToString(", ")
                }
            val trace =
                ProbeTrace(
                    url = request.url,
                    method = request.method.name,
                    status = response.code,
                    location = resolvedLocation,
                    requestHeaderNames = headerNames,
                    contentType = response.header("Content-Type"),
                    contentLength = response.body?.contentLength() ?: bodyBytes.size.toLong(),
                    bodyPreview = if (redactHeaders) "" else bodyText.take(BODY_PREVIEW_LIMIT),
                    elapsedMs = elapsedMs,
                    cfMitigatedHeader = response.header("cf-mitigated"),
                )
            traces += trace
            if (!redactHeaders && bodyText.isNotEmpty()) {
                synchronized(rawBodyByUrl) {
                    if (rawBodyByUrl.size >= MAX_STORED_BODIES) {
                        rawBodyByUrl.remove(rawBodyByUrl.keys.first())
                    }
                    rawBodyByUrl[request.url] = bodyText.take(MAX_STORED_BODY_CHARS)
                }
            }
            SourceResponse(
                status = response.code,
                body = bodyText,
                headers = responseHeaders,
                finalUrl = request.url,
            )
        }
    }

    private fun buildOkHttpRequest(request: SourceRequest): Request {
        val builder = Request.Builder().url(request.url)
        var hasUserAgent = false
        for ((name, value) in request.headers) {
            if (name.equals("User-Agent", ignoreCase = true)) {
                hasUserAgent = true
            }
            builder.header(name, value)
        }
        if (!hasUserAgent) {
            builder.header("User-Agent", uaProfile.userAgent)
        }
        when (request.method) {
            SourceHttpMethod.GET -> builder.get()
            SourceHttpMethod.POST_FORM -> {
                val formBuilder = FormBody.Builder()
                request.formBody.orEmpty().forEach { (k, v) -> formBuilder.add(k, v) }
                builder.post(formBuilder.build())
            }
            SourceHttpMethod.POST_JSON -> {
                val payload = (request.jsonBody ?: "{}").toRequestBody(JSON_MEDIA_TYPE)
                builder.post(payload)
            }
        }
        return builder.build()
    }

    companion object {
        private const val CONNECT_TIMEOUT_SEC = 30L
        private const val READ_TIMEOUT_SEC = 60L
        private const val WRITE_TIMEOUT_SEC = 30L
        private const val MAX_REDIRECTS = 5
        private const val HTTP_REDIRECT_START = 300
        private const val HTTP_REDIRECT_END = 399
        private const val BODY_PREVIEW_LIMIT = 512
        private const val MAX_TEXT_RESPONSE_BYTES = 4 * 1024 * 1024
        private const val MAX_STORED_BODIES = 16
        private const val MAX_STORED_BODY_CHARS = 256 * 1024
        private const val READ_BUFFER_SIZE = 8 * 1024
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun buildProductionOkHttpClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .cache(null)
                .cookieJar(CookieJar.NO_COOKIES)
                .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                .writeTimeout(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
                .build()

        internal fun resolveRedirectUrl(
            currentUrl: String,
            location: String,
        ): String? =
            runCatching {
                java.net
                    .URI(currentUrl)
                    .resolve(location.trim())
                    .toString()
            }.getOrNull()

        internal fun readBoundedBytes(
            stream: java.io.InputStream?,
            maxBytes: Int,
        ): ByteArray {
            if (stream == null) return ByteArray(0)
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(READ_BUFFER_SIZE)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read == -1) break
                total += read
                check(total <= maxBytes) { "Response body exceeds $maxBytes bytes" }
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }
}
