package me.manga.kira.health

import com.fleeksoft.ksoup.Ksoup
import me.manga.kira.core.error.AppError
import me.manga.kira.core.identity.CanonicalUrlNormalizer

@Suppress("TooManyFunctions", "MagicNumber")
object FailureClassifier {
    private const val HTTP_REDIRECT_START = 300
    private const val HTTP_REDIRECT_END = 399
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_FORBIDDEN = 403
    private const val HTTP_UPGRADE_REQUIRED = 426
    private const val MIN_LAZY_IMAGE_COUNT = 2
    private const val MIN_VALID_IMAGE_BYTES = 2048
    private const val MAGIC_HEADER_LEN = 12
    private const val JPEG_B0 = 0xFF.toByte()
    private const val JPEG_B1 = 0xD8.toByte()
    private const val JPEG_B2 = 0xFF.toByte()
    private const val PNG_B0 = 0x89.toByte()
    private const val PNG_B1 = 0x50.toByte()
    private const val PNG_B2 = 0x4E.toByte()
    private const val PNG_B3 = 0x47.toByte()

    private val CF_BODY_MARKERS =
        listOf(
            "just a moment",
            "cf-chl",
            "challenge-platform",
            "_cf_chl_opt",
            "attention required! | cloudflare",
            "enable javascript and cookies to continue",
        )

    private val PLACEHOLDER_URL_REGEX =
        Regex(
            "(?i)(dflazy|lazy[-_]?load|placeholder|no[-_]?image|default[-_]?cover|blank\\.|1x1|loading\\.|spacer\\.)",
        )

    private val LAZY_IMAGE_ATTRS =
        listOf("data-src", "data-lazy-src", "data-srcset", "data-original", "data-cfsrc")

    fun isCloudflareChallenge(
        trace: ProbeTrace,
        extraMarkers: List<String> = emptyList(),
    ): Boolean {
        val cfHeader = trace.cfMitigatedHeader?.lowercase().orEmpty()
        if ("challenge" in cfHeader) return true
        val preview = trace.bodyPreview.lowercase()
        val allMarkers = CF_BODY_MARKERS + extraMarkers.map { it.lowercase() }
        return allMarkers.any { marker -> marker.isNotBlank() && marker in preview }
    }

    fun isPlaceholderUrl(url: String): Boolean = PLACEHOLDER_URL_REGEX.containsMatchIn(url)

    fun isValidImageBytes(bytes: ByteArray): Boolean {
        if (bytes.size < MAGIC_HEADER_LEN) return false
        return isJpeg(bytes) || isPng(bytes) || isWebp(bytes) || isGif(bytes) || isAvifOrHeif(bytes)
    }

    fun isBelowMinImageSize(bytes: ByteArray): Boolean = bytes.size < MIN_VALID_IMAGE_BYTES

    fun detectPostRedirectBroken(
        stage: String,
        traces: List<ProbeTrace>,
    ): List<HealthFinding> =
        traces
            .filter { trace ->
                (trace.method == "POST_FORM" || trace.method == "POST_JSON") &&
                    trace.status in HTTP_REDIRECT_START..HTTP_REDIRECT_END
            }.map { trace ->
                HealthFinding(
                    stage = stage,
                    code = DiagnosticCode.POST_REDIRECT_BROKEN,
                    message =
                        "POST ${trace.method} to ${trace.url} returned HTTP ${trace.status} " +
                            "Location=${trace.location.orEmpty()}",
                    url = trace.url,
                    status = trace.status,
                )
            }

    fun detectDomainDrift(
        stage: String,
        traces: List<ProbeTrace>,
    ): List<HealthFinding> =
        traces.mapNotNull { trace ->
            val location = trace.location
            val isGetRedirect =
                trace.method == "GET" &&
                    trace.status in HTTP_REDIRECT_START..HTTP_REDIRECT_END
            val fromHost =
                if (location != null && isGetRedirect) {
                    CanonicalUrlNormalizer.extractOrigin(trace.url)?.host?.removePrefix("www.")
                } else {
                    null
                }
            val toHost =
                if (location != null && isGetRedirect) {
                    CanonicalUrlNormalizer.extractOrigin(location)?.host?.removePrefix("www.")
                } else {
                    null
                }
            if (fromHost != null && toHost != null && fromHost != toHost) {
                HealthFinding(
                    stage = stage,
                    code = DiagnosticCode.DOMAIN_DRIFT,
                    message = "GET redirect drifted host $fromHost -> $toHost (HTTP ${trace.status})",
                    url = trace.url,
                    status = trace.status,
                )
            } else {
                null
            }
        }

    fun detectSinglePageLazyLoad(
        extractedPagesCount: Int,
        rawHtml: String?,
    ): Boolean {
        if (extractedPagesCount > 1 || rawHtml.isNullOrBlank()) return false
        val doc = Ksoup.parse(rawHtml)
        val allImages = doc.select("img")
        val lazyCount =
            allImages.count { img ->
                LAZY_IMAGE_ATTRS.any { attr -> img.attr(attr).isNotBlank() }
            }
        val readerImages =
            doc.select(
                ".reading-content img, .chapter-content img, #readerarea img, .image_list img, " +
                    "img.wp-manga-chapter-img, img.imgholder, img.content__img",
            )
        return lazyCount >= MIN_LAZY_IMAGE_COUNT || readerImages.size >= MIN_LAZY_IMAGE_COUNT
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    fun classifyEngineFailure(
        stage: String,
        error: AppError,
        traces: List<ProbeTrace>,
        isEncryptedEndpoint: Boolean = false,
        extraChallengeMarkers: List<String> = emptyList(),
    ): HealthFinding {
        val cfTrace = traces.lastOrNull { isCloudflareChallenge(it, extraChallengeMarkers) }
        if (cfTrace != null || error is AppError.Network.CloudflareChallenge) {
            val status = (error as? AppError.Network.CloudflareChallenge)?.statusCode ?: cfTrace?.status
            return HealthFinding(
                stage = stage,
                code = DiagnosticCode.CF_CHALLENGE,
                message = "Cloudflare/anti-bot challenge detected (HTTP ${status ?: "?"})",
                url = cfTrace?.url ?: traces.lastOrNull()?.url,
                status = status,
            )
        }
        val postRedirect = detectPostRedirectBroken(stage, traces).firstOrNull()
        if (postRedirect != null) return postRedirect

        val lastTrace = traces.lastOrNull()
        val httpStatus = (error as? AppError.Network.Http)?.statusCode ?: lastTrace?.status
        return when {
            httpStatus == HTTP_UPGRADE_REQUIRED ->
                HealthFinding(
                    stage = stage,
                    code = DiagnosticCode.CRYPTO_UPGRADE_426,
                    message = "Upstream requires protocol upgrade (HTTP 426)",
                    url = lastTrace?.url,
                    status = httpStatus,
                )
            isEncryptedEndpoint &&
                (
                    httpStatus == HTTP_UNAUTHORIZED ||
                        httpStatus == HTTP_FORBIDDEN ||
                        error is AppError.Unexpected
                ) ->
                HealthFinding(
                    stage = stage,
                    code = DiagnosticCode.ENCRYPTED_ACCESS_REQUIRED,
                    message = "Encrypted reader endpoint requires session/access token ($error)",
                    url = lastTrace?.url,
                    status = httpStatus,
                )
            httpStatus == HTTP_UNAUTHORIZED ->
                HealthFinding(
                    stage = stage,
                    code = DiagnosticCode.AUTH_WALL_401,
                    message = "Authentication wall encountered (HTTP 401)",
                    url = lastTrace?.url,
                    status = httpStatus,
                )
            error is AppError.Network.Timeout || error is AppError.Network.NoConnectivity ->
                HealthFinding(
                    stage = stage,
                    code = DiagnosticCode.NETWORK_TIMEOUT_OR_DNS,
                    message = "Network timeout or DNS error: $error",
                    url = lastTrace?.url,
                    status = httpStatus,
                )
            httpStatus == HTTP_FORBIDDEN ->
                HealthFinding(
                    stage = stage,
                    code = DiagnosticCode.OKHTTP_UA_BLOCKED_403,
                    message = "HTTP 403 forbidden without Cloudflare markers",
                    url = lastTrace?.url,
                    status = httpStatus,
                )
            else ->
                HealthFinding(
                    stage = stage,
                    code = DiagnosticCode.PARSER_EMPTY,
                    message = "Engine failure: $error",
                    url = lastTrace?.url,
                    status = httpStatus,
                )
        }
    }

    fun aggregateStatus(findings: List<HealthFinding>): StageStatus =
        when {
            findings.any { it.severity == FindingSeverity.SCHEMA_OR_PARSE_BROKEN } -> StageStatus.FAIL_HARD
            findings.any { it.severity == FindingSeverity.CHALLENGE_BLOCKED } -> StageStatus.CHALLENGE_BLOCKED
            else -> StageStatus.PASS
        }

    private fun isJpeg(bytes: ByteArray): Boolean = bytes[0] == JPEG_B0 && bytes[1] == JPEG_B1 && bytes[2] == JPEG_B2

    private fun isPng(bytes: ByteArray): Boolean =
        bytes[0] == PNG_B0 &&
            bytes[1] == PNG_B1 &&
            bytes[2] == PNG_B2 &&
            bytes[3] == PNG_B3

    private fun isWebp(bytes: ByteArray): Boolean =
        bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()

    private fun isGif(bytes: ByteArray): Boolean {
        val prefix = bytes.decodeToString(startIndex = 0, endIndex = 6)
        return prefix == "GIF87a" || prefix == "GIF89a"
    }

    private fun isAvifOrHeif(bytes: ByteArray): Boolean =
        bytes[4] == 'f'.code.toByte() &&
            bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() &&
            bytes[7] == 'p'.code.toByte()
}
