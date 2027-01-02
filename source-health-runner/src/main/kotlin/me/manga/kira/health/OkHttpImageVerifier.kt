package me.manga.kira.health

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.manga.kira.core.identity.CanonicalUrlNormalizer
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.network.SourceRequestHeaderSanitizer
import me.manga.kira.sources.contracts.model.SourceConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class ImageVerificationResult(
    val url: String,
    val ok: Boolean,
    val status: Int,
    val byteSize: Int,
    val sha256Hex: String?,
    val finding: HealthFinding?,
    val traces: List<ProbeTrace>,
)

data class ImageVerifyRequest(
    val stage: String,
    val url: String,
    val effectiveHeaders: Map<String, String>,
    val config: SourceConfig,
    val isCover: Boolean,
    val hostTrust: SourceHostTrust? = null,
)

/**
 * Verifies cover and chapter-page images using real OkHttp with zero synthetic browser UA injection.
 *
 * On HTTP 401/403, executes a diagnostic-only comparison retry (never used to pass the stage) to
 * distinguish `MISSING_TRUSTED_HOST`, `OKHTTP_UA_BLOCKED_403`, `CF_CHALLENGE`, and `AUTH_WALL_401`.
 */
class OkHttpImageVerifier(
    private val uaProfile: UaProfile = UaProfile.OKHTTP_5_3_2,
    private val client: OkHttpClient = OkHttpSourceTransport.buildProductionOkHttpClient(),
) {
    fun filterCoverHeaders(
        config: SourceConfig,
        coverUrl: String,
        hostTrust: SourceHostTrust,
    ): Map<String, String> {
        val staticHeaders = expandImageHeaders(config, config.headers + config.imageHeaders)
        if (staticHeaders.isEmpty()) return emptyMap()
        val allowed =
            hostTrust.allowsSensitiveHeaders(config.api, coverUrl) ||
                hostTrust.allowsPublicTransportHeaders(config.api, coverUrl)
        return if (!allowed) {
            emptyMap()
        } else {
            SourceRequestHeaderSanitizer.sanitizeForApi(
                api = config.api,
                url = coverUrl,
                headers = staticHeaders,
                hostTrust = hostTrust,
            )
        }
    }

    /** Applies `hostTrust`-sanitized `config.imageHeaders` alongside `pageHeaders` for Stage 5 parity. */
    fun filterPageHeaders(
        config: SourceConfig,
        pageUrl: String,
        pageHeaders: Map<String, String>,
        hostTrust: SourceHostTrust,
    ): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        for ((name, value) in expandImageHeaders(config, config.imageHeaders)) {
            merged[name] = value
        }
        for ((name, value) in pageHeaders) {
            merged.keys.removeAll { it.equals(name, ignoreCase = true) }
            merged[name] = value
        }
        if (merged.isEmpty()) return emptyMap()
        return SourceRequestHeaderSanitizer.sanitizeForApi(
            api = config.api,
            url = pageUrl,
            headers = merged,
            hostTrust = hostTrust,
        )
    }

    private fun expandImageHeaders(
        config: SourceConfig,
        headers: Map<String, String>,
    ): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val base = config.baseUrl.trimEnd('/')
        val imgBase = config.imageBase.trimEnd('/')
        return headers.mapValues { (_, value) ->
            value
                .replace("{baseUrl}", base)
                .replace("{imageBase}", imgBase)
        }
    }

    suspend fun verifyImage(request: ImageVerifyRequest): ImageVerificationResult =
        withContext(Dispatchers.IO) {
            val placeholderCode =
                if (request.isCover) DiagnosticCode.PLACEHOLDER_COVER else DiagnosticCode.PLACEHOLDER_PAGE
            if (FailureClassifier.isPlaceholderUrl(request.url)) {
                return@withContext ImageVerificationResult(
                    url = request.url,
                    ok = false,
                    status = 0,
                    byteSize = 0,
                    sha256Hex = null,
                    finding =
                        HealthFinding(
                            stage = request.stage,
                            code = placeholderCode,
                            message = "Placeholder image URL pattern matched: ${request.url}",
                            url = request.url,
                        ),
                    traces = emptyList(),
                )
            }
            val primary =
                fetchImageBytes(
                    url = request.url,
                    headers = request.effectiveHeaders,
                    overrideUa = null,
                    api = request.config.api,
                    hostTrust = request.hostTrust,
                )
            if (primary.networkError != null) {
                return@withContext ImageVerificationResult(
                    url = request.url,
                    ok = false,
                    status = 0,
                    byteSize = 0,
                    sha256Hex = null,
                    finding =
                        HealthFinding(
                            stage = request.stage,
                            code = DiagnosticCode.NETWORK_TIMEOUT_OR_DNS,
                            message = "Image network error: ${primary.networkError}",
                            url = request.url,
                        ),
                    traces = primary.traces,
                )
            }
            evaluatePrimaryOutcome(request, primary, placeholderCode)
        }

    @Suppress("LongMethod")
    private fun evaluatePrimaryOutcome(
        request: ImageVerifyRequest,
        primary: ImageFetchAttempt,
        placeholderCode: DiagnosticCode,
    ): ImageVerificationResult {
        val lastTrace = primary.traces.lastOrNull()
        val cfDetected = primary.traces.any { FailureClassifier.isCloudflareChallenge(it) }
        return when {
            cfDetected ->
                failedResult(
                    request.url,
                    primary,
                    HealthFinding(
                        stage = request.stage,
                        code = DiagnosticCode.CF_CHALLENGE,
                        message = "Cloudflare challenge on image host (HTTP ${primary.status})",
                        url = request.url,
                        status = primary.status,
                    ),
                )
            primary.status == HTTP_UPGRADE_REQUIRED ->
                failedResult(
                    request.url,
                    primary,
                    HealthFinding(
                        stage = request.stage,
                        code = DiagnosticCode.CRYPTO_UPGRADE_426,
                        message = "Image host returned HTTP 426 Upgrade Required",
                        url = request.url,
                        status = primary.status,
                    ),
                )
            primary.status == HTTP_UNAUTHORIZED || primary.status == HTTP_FORBIDDEN ->
                classifyAuthOrForbidden(request, primary)
            primary.status !in HTTP_OK_START..HTTP_OK_END ->
                failedResult(
                    request.url,
                    primary,
                    HealthFinding(
                        stage = request.stage,
                        code = DiagnosticCode.IMAGE_MAGIC_BYTES_INVALID,
                        message = "Unexpected HTTP ${primary.status} fetching image (ct=${lastTrace?.contentType})",
                        url = request.url,
                        status = primary.status,
                    ),
                )
            !FailureClassifier.isValidImageBytes(primary.bytes) ->
                failedResult(
                    request.url,
                    primary,
                    HealthFinding(
                        stage = request.stage,
                        code = DiagnosticCode.IMAGE_MAGIC_BYTES_INVALID,
                        message = "Response bytes failed image magic-byte validation (len=${primary.bytes.size})",
                        url = request.url,
                        status = primary.status,
                    ),
                )
            FailureClassifier.isBelowMinImageSize(primary.bytes) ->
                failedResult(
                    request.url,
                    primary,
                    HealthFinding(
                        stage = request.stage,
                        code = placeholderCode,
                        message = "Image size ${primary.bytes.size} bytes is below 2048-byte floor",
                        url = request.url,
                        status = primary.status,
                    ),
                )
            else ->
                ImageVerificationResult(
                    url = request.url,
                    ok = true,
                    status = primary.status,
                    byteSize = primary.bytes.size,
                    sha256Hex = sha256Hex(primary.bytes),
                    finding = null,
                    traces = primary.traces,
                )
        }
    }

    @Suppress("LongMethod", "ReturnCount", "CyclomaticComplexMethod")
    private fun classifyAuthOrForbidden(
        request: ImageVerifyRequest,
        primary: ImageFetchAttempt,
    ): ImageVerificationResult {
        val fullConfigHeaders = request.config.headers + request.config.imageHeaders
        val targetHost = CanonicalUrlNormalizer.extractOrigin(request.url)?.host
        val headersWereStripped =
            fullConfigHeaders.keys.any { configKey ->
                request.effectiveHeaders.keys.none { it.equals(configKey, ignoreCase = true) }
            }
        val configHasUserAgent = fullConfigHeaders.keys.any { it.equals("User-Agent", ignoreCase = true) }

        if (headersWereStripped) {
            val withFullHeaders = fetchImageBytes(request.url, fullConfigHeaders, overrideUa = null)
            if (isValidImageSuccess(withFullHeaders)) {
                return failedResult(
                    request.url,
                    primary,
                    HealthFinding(
                        stage = request.stage,
                        code = DiagnosticCode.MISSING_TRUSTED_HOST,
                        message =
                            "Host '$targetHost' returned HTTP ${primary.status} after SourceHeaderPolicy " +
                                "stripped config headers, but succeeded with full config headers",
                        url = request.url,
                        status = primary.status,
                        missingHost = targetHost,
                    ),
                )
            }
        }

        if (!configHasUserAgent) {
            val withBrowserUa = fetchImageBytes(request.url, request.effectiveHeaders, overrideUa = MOBILE_BROWSER_UA)
            if (isValidImageSuccess(withBrowserUa)) {
                return failedResult(
                    request.url,
                    primary,
                    HealthFinding(
                        stage = request.stage,
                        code = DiagnosticCode.OKHTTP_UA_BLOCKED_403,
                        message =
                            "Host '$targetHost' blocked OkHttp default UA (${uaProfile.userAgent}) with " +
                                "HTTP ${primary.status}, but returned valid image with mobile browser UA",
                        url = request.url,
                        status = primary.status,
                    ),
                )
            }
            if (headersWereStripped) {
                val withBoth = fetchImageBytes(request.url, fullConfigHeaders, overrideUa = MOBILE_BROWSER_UA)
                if (isValidImageSuccess(withBoth)) {
                    return failedResult(
                        request.url,
                        primary,
                        HealthFinding(
                            stage = request.stage,
                            code = DiagnosticCode.MISSING_TRUSTED_HOST,
                            message =
                                "Host '$targetHost' returned HTTP ${primary.status} with stripped headers; " +
                                    "succeeded with full config headers + browser UA",
                            url = request.url,
                            status = primary.status,
                            missingHost = targetHost,
                        ),
                    )
                }
            }
        }

        val fallbackCode =
            if (primary.status == HTTP_UNAUTHORIZED) {
                DiagnosticCode.AUTH_WALL_401
            } else {
                DiagnosticCode.OKHTTP_UA_BLOCKED_403
            }
        return failedResult(
            request.url,
            primary,
            HealthFinding(
                stage = request.stage,
                code = fallbackCode,
                message = "Image host '$targetHost' denied request with HTTP ${primary.status}",
                url = request.url,
                status = primary.status,
            ),
        )
    }

    private fun isValidImageSuccess(attempt: ImageFetchAttempt): Boolean =
        attempt.networkError == null &&
            attempt.status in HTTP_OK_START..HTTP_OK_END &&
            FailureClassifier.isValidImageBytes(attempt.bytes) &&
            !FailureClassifier.isBelowMinImageSize(attempt.bytes)

    @Suppress("LongMethod", "ReturnCount", "NestedBlockDepth", "CyclomaticComplexMethod")
    private fun fetchImageBytes(
        url: String,
        headers: Map<String, String>,
        overrideUa: String?,
        api: String? = null,
        hostTrust: SourceHostTrust? = null,
    ): ImageFetchAttempt {
        val traces = mutableListOf<ProbeTrace>()
        var currentUrl = url
        var currentHeaders = headers
        var hops = 0
        while (true) {
            val startedNs = System.nanoTime()
            val okRequest = buildImageRequest(currentUrl, currentHeaders, overrideUa)
            val headerNames = okRequest.headers.names().sorted()
            try {
                client.newCall(okRequest).execute().use { response ->
                    val bytes = OkHttpSourceTransport.readBoundedBytes(response.body?.byteStream(), MAX_IMAGE_BYTES)
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
                    val location = response.header("Location")
                    val resolvedLocation =
                        location?.let { OkHttpSourceTransport.resolveRedirectUrl(currentUrl, it) ?: it }
                    val preview =
                        if (response.code in HTTP_OK_START..HTTP_OK_END && FailureClassifier.isValidImageBytes(bytes)) {
                            ""
                        } else {
                            bytes.decodeToString().take(PREVIEW_LIMIT)
                        }
                    traces +=
                        ProbeTrace(
                            url = currentUrl,
                            method = "GET",
                            status = response.code,
                            location = resolvedLocation,
                            requestHeaderNames = headerNames,
                            contentType = response.header("Content-Type"),
                            contentLength = response.body?.contentLength() ?: bytes.size.toLong(),
                            bodyPreview = preview,
                            elapsedMs = elapsedMs,
                            cfMitigatedHeader = response.header("cf-mitigated"),
                        )
                    val isRedirect =
                        response.code in HTTP_REDIRECT_START..HTTP_REDIRECT_END && !location.isNullOrBlank()
                    if (!isRedirect || hops >= MAX_REDIRECTS) {
                        return ImageFetchAttempt(
                            status = response.code,
                            bytes = bytes,
                            traces = traces,
                            networkError = null,
                        )
                    }
                    val nextUrl =
                        OkHttpSourceTransport.resolveRedirectUrl(currentUrl, location)
                            ?: return ImageFetchAttempt(response.code, bytes, traces, null)
                    val prevOrigin = CanonicalUrlNormalizer.extractOrigin(currentUrl)
                    val nextOrigin = CanonicalUrlNormalizer.extractOrigin(nextUrl)
                    if (prevOrigin != nextOrigin) {
                        currentHeaders =
                            SourceRequestHeaderSanitizer.sanitizeForApi(
                                api = if (hostTrust != null) api else null,
                                url = nextUrl,
                                headers = currentHeaders,
                                hostTrust = hostTrust ?: SourceHostTrust { _, _ -> false },
                            )
                    }
                    currentUrl = nextUrl
                    hops++
                }
            } catch (ioe: IOException) {
                return ImageFetchAttempt(
                    status = 0,
                    bytes = ByteArray(0),
                    traces = traces,
                    networkError = ioe.message ?: ioe::class.simpleName,
                )
            }
        }
    }

    private fun buildImageRequest(
        url: String,
        headers: Map<String, String>,
        overrideUa: String?,
    ): Request {
        val builder = Request.Builder().url(url).get()
        var hasUa = false
        for ((name, value) in headers) {
            if (name.equals("User-Agent", ignoreCase = true)) {
                hasUa = true
                if (overrideUa == null) {
                    builder.header(name, value)
                }
            } else {
                builder.header(name, value)
            }
        }
        when {
            overrideUa != null -> builder.header("User-Agent", overrideUa)
            !hasUa -> builder.header("User-Agent", uaProfile.userAgent)
        }
        return builder.build()
    }

    private fun failedResult(
        url: String,
        attempt: ImageFetchAttempt,
        finding: HealthFinding,
    ): ImageVerificationResult =
        ImageVerificationResult(
            url = url,
            ok = false,
            status = attempt.status,
            byteSize = attempt.bytes.size,
            sha256Hex = null,
            finding = finding,
            traces = attempt.traces,
        )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte) }

    private data class ImageFetchAttempt(
        val status: Int,
        val bytes: ByteArray,
        val traces: List<ProbeTrace>,
        val networkError: String?,
    )

    companion object {
        private const val HTTP_OK_START = 200
        private const val HTTP_OK_END = 299
        private const val HTTP_REDIRECT_START = 300
        private const val HTTP_REDIRECT_END = 399
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_UPGRADE_REQUIRED = 426
        private const val MAX_REDIRECTS = 5
        private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
        private const val PREVIEW_LIMIT = 512
        const val MOBILE_BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    }
}
