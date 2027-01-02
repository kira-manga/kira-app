package me.manga.kira.presentation.features.download.domain.clean

import me.manga.kira.platform.media.isPagePolicyRejection

/**
 * Pure retry policy for a failed page **transfer** in the iOS background engine
 * (`BackgroundUrlSessionDownloadRepository.handlePageFailedLocked`). No I/O — fully unit-tested.
 *
 * Given the page's durable attempt count (from [DownloadManifestStore.incrementAttempt]) and the
 * transport's failure message, decides between:
 *  - **[Decision.Retry]** — attempts remain: re-enqueue just this page after a bounded exponential
 *    backoff ([backoffMs]: 2s, 4s, 8s, … capped at 30s). The retry itself re-reads FRESH site
 *    headers (B3), so a WebView re-solve that happened meanwhile is honored.
 *  - **[Decision.FailChapter]** — the retry budget is exhausted: the chapter fails, and
 *    [Decision.FailChapter.isChallenge] says whether the terminal failure classifies as a
 *    WebView-solvable Cloudflare/anti-bot challenge ([HeaderRefreshRules.isCloudflareChallengeFailure],
 *    which recognizes the transport's bare "HTTP 403" shape). A challenge → the engine stamps the
 *    Cloudflare sentinel so the Details VM auto-routes to the solver — the transfer-stage analogue
 *    of the resolve-stage stamping. Without it, the most common real-world batch killer (an expired
 *    `cf_clearance` 403ing every page mid-batch) died as a plain FAILED with no solver.
 */
object TransferRetryRules {
    sealed interface Decision {
        /** Attempts remain — re-enqueue this page after [delayMs] (bounded exponential backoff). */
        data class Retry(
            val delayMs: Long,
        ) : Decision

        /** Budget exhausted — fail the chapter; [isChallenge] routes to the Cloudflare sentinel. */
        data class FailChapter(
            val isChallenge: Boolean,
        ) : Decision
    }

    const val MAX_TRANSIENT_NETWORK_ATTEMPTS = 5
    private const val DEFAULT_BASE_BACKOFF_MS = 2_000L
    private const val DEFAULT_MAX_BACKOFF_MS = 30_000L
    private const val TRANSIENT_NETWORK_MAX_BACKOFF_MS = 60_000L
    private const val MAX_BACKOFF_SHIFT = 16
    private const val RETRY_AFTER_MIN_SECONDS = 1L
    private const val RETRY_AFTER_MAX_SECONDS = 60L
    private const val MILLIS_PER_SECOND = 1_000L

    private const val HTTP_BAD_REQUEST = 400
    private const val HTTP_NOT_FOUND = 404
    private const val HTTP_GONE = 410
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private const val HTTP_SERVICE_UNAVAILABLE = 503

    private const val NSURL_ERROR_TIMED_OUT = -1001
    private const val NSURL_ERROR_CANNOT_FIND_HOST = -1003
    private const val NSURL_ERROR_CANNOT_CONNECT_TO_HOST = -1004
    private const val NSURL_ERROR_NETWORK_CONNECTION_LOST = -1005
    private const val NSURL_ERROR_DNS_LOOKUP_FAILED = -1006
    private const val NSURL_ERROR_NOT_CONNECTED_TO_INTERNET = -1009

    private val TERMINAL_HTTP_STATUS_CODES = setOf(HTTP_BAD_REQUEST, HTTP_NOT_FOUND, HTTP_GONE)
    private val RETRY_AFTER_HTTP_STATUS_CODES = setOf(HTTP_TOO_MANY_REQUESTS, HTTP_SERVICE_UNAVAILABLE)
    private val TRANSIENT_NSURL_ERROR_CODES =
        setOf(
            NSURL_ERROR_NOT_CONNECTED_TO_INTERNET,
            NSURL_ERROR_NETWORK_CONNECTION_LOST,
            NSURL_ERROR_TIMED_OUT,
            NSURL_ERROR_CANNOT_FIND_HOST,
            NSURL_ERROR_CANNOT_CONNECT_TO_HOST,
            NSURL_ERROR_DNS_LOOKUP_FAILED,
        )
    private val HTTP_STATUS_REGEX = Regex("""(?i)\bhttp\s+(\d{3})(?!\d)""")
    private val STATUS_CODE_REGEX = Regex("""(?i)statuscode=(\d{3})(?!\d)""")
    private val NSURL_ERROR_REGEX = Regex("""NSURLError:(-?\d+)""")
    private val RETRY_AFTER_REGEX = Regex("""\[retry-after=(\d+)]""", RegexOption.IGNORE_CASE)

    fun decide(
        attempts: Int,
        maxAttempts: Int,
        message: String?,
    ): Decision {
        val httpStatus = parseHttpStatus(message)
        val isTransientNetwork = isTransientNetworkError(message)
        val effectiveMaxAttempts =
            if (isTransientNetwork) maxOf(maxAttempts, MAX_TRANSIENT_NETWORK_ATTEMPTS) else maxAttempts
        return when {
            isPagePolicyRejection(message) -> Decision.FailChapter(isChallenge = false)
            httpStatus != null && httpStatus in TERMINAL_HTTP_STATUS_CODES ->
                Decision.FailChapter(isChallenge = false)
            attempts >= effectiveMaxAttempts ->
                Decision.FailChapter(isChallenge = HeaderRefreshRules.isCloudflareChallengeFailure(message))
            else -> {
                val retryAfterMs =
                    if (httpStatus in RETRY_AFTER_HTTP_STATUS_CODES) parseRetryAfterMs(message) else null
                val maxBackoffMs =
                    if (isTransientNetwork) TRANSIENT_NETWORK_MAX_BACKOFF_MS else DEFAULT_MAX_BACKOFF_MS
                Decision.Retry(delayMs = retryAfterMs ?: backoffMs(attempts, maxMs = maxBackoffMs))
            }
        }
    }

    /**
     * Exponential backoff for the Nth attempt (1-based): 2s, 4s, 8s, … capped at [maxMs]. The shift
     * is clamped to 16 so a corrupt/huge attempt count can never overflow into a negative delay;
     * attempt values ≤ 1 (including the 0 a missing manifest reports) all get the base delay.
     */
    fun backoffMs(
        attempt: Int,
        baseMs: Long = DEFAULT_BASE_BACKOFF_MS,
        maxMs: Long = DEFAULT_MAX_BACKOFF_MS,
    ): Long {
        val shift = (attempt - 1).coerceIn(0, MAX_BACKOFF_SHIFT)
        return (baseMs shl shift).coerceAtMost(maxMs)
    }

    private fun parseHttpStatus(message: String?): Int? =
        message
            ?.takeIf { it.isNotBlank() }
            ?.let { text ->
                extractGroupInt(HTTP_STATUS_REGEX, text) ?: extractGroupInt(STATUS_CODE_REGEX, text)
            }

    private fun isTransientNetworkError(message: String?): Boolean =
        message
            ?.takeIf { it.isNotBlank() }
            ?.let { extractGroupInt(NSURL_ERROR_REGEX, it) }
            ?.let { it in TRANSIENT_NSURL_ERROR_CODES }
            ?: false

    private fun parseRetryAfterMs(message: String?): Long? =
        message
            ?.takeIf { it.isNotBlank() }
            ?.let { RETRY_AFTER_REGEX.find(it) }
            ?.groupValues
            ?.get(1)
            ?.toLongOrNull()
            ?.coerceIn(RETRY_AFTER_MIN_SECONDS, RETRY_AFTER_MAX_SECONDS)
            ?.times(MILLIS_PER_SECOND)

    private fun extractGroupInt(
        regex: Regex,
        text: String,
    ): Int? =
        regex
            .find(text)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
}
