package me.manga.kira.sources.config

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.sources.contracts.SourceCatalogRateLimitedException
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.time.TimeSource

/**
 * Coordinates cold-start local cache restoration, foreground-resume throttling,
 * server `Retry-After`, and capped exponential backoff without fixed-interval polling.
 */
class SourceCatalogRefreshScheduler(
    private val updateManager: SourceUpdateManager,
    private val nowMillis: () -> Long = defaultMonotonicClock(),
    private val delayMillis: suspend (Long) -> Unit = { ms -> delay(ms) },
) {
    private var hasInitialized = false
    private var lastAttemptAtMillis: Long? = null
    private var lastAttemptFailed = false
    private var consecutiveFailures = 0
    private var rateLimitedUntilMillis = 0L

    /** Runs one foreground lifecycle session; cancel when the app leaves STARTED. */
    suspend fun onForegroundSession() {
        if (!hasInitialized) {
            hasInitialized = true
            updateManager.restoreLocalSelection()
            runRefreshWithBackoff(force = false)
        } else {
            consecutiveFailures = 0
            val now = nowMillis()
            val throttleMs = if (lastAttemptFailed) FAILED_RESUME_THROTTLE_MS else SUCCESS_RESUME_THROTTLE_MS
            val lastAttempt = lastAttemptAtMillis
            if (lastAttempt == null || now - lastAttempt >= throttleMs) {
                val remainingRateLimit = rateLimitedUntilMillis - now
                if (remainingRateLimit > 0L) {
                    delayMillis(remainingRateLimit)
                }
                runRefreshWithBackoff(force = false)
            }
        }
    }

    /** Explicit user-initiated refresh: resets backoff, bypasses throttle, and sends `no-cache`. */
    suspend fun manualRefresh(): AppResult<SourceConfigDocument> {
        hasInitialized = true
        consecutiveFailures = 0
        return executeAttempt(force = true)
    }

    private suspend fun runRefreshWithBackoff(force: Boolean) {
        while (true) {
            val result = executeAttempt(force = force)
            if (result is AppResult.Success) {
                return
            }
            val delayMs = computeNextBackoffDelayMillis(result)
            delayMillis(delayMs)
        }
    }

    private suspend fun executeAttempt(force: Boolean): AppResult<SourceConfigDocument> {
        val result =
            try {
                updateManager.refresh(force = force)
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
        val now = nowMillis()
        lastAttemptAtMillis = now
        if (result is AppResult.Success) {
            lastAttemptFailed = false
            consecutiveFailures = 0
            rateLimitedUntilMillis = 0L
        } else {
            lastAttemptFailed = true
            val rateLimited = findRateLimitedException(result)
            val retryAfterMs = rateLimited?.retryAfterSeconds?.coerceAtLeast(0L)?.times(MILLIS_PER_SECOND)
            if (retryAfterMs != null && retryAfterMs > 0L) {
                rateLimitedUntilMillis = maxOf(rateLimitedUntilMillis, now + retryAfterMs)
            }
        }
        return result
    }

    private fun computeNextBackoffDelayMillis(failure: AppResult<SourceConfigDocument>): Long {
        val stepIndex = minOf(consecutiveFailures, BACKOFF_STEPS_MS.lastIndex)
        consecutiveFailures = minOf(consecutiveFailures + 1, BACKOFF_STEPS_MS.size)
        val exponentialMs = BACKOFF_STEPS_MS[stepIndex]
        val retryAfterMs =
            findRateLimitedException(failure)
                ?.retryAfterSeconds
                ?.coerceAtLeast(0L)
                ?.times(MILLIS_PER_SECOND)
                ?: 0L
        return maxOf(exponentialMs, retryAfterMs)
    }

    private fun findRateLimitedException(
        result: AppResult<SourceConfigDocument>,
    ): SourceCatalogRateLimitedException? {
        val failure = result as? AppResult.Failure ?: return null
        val unexpected = failure.error as? AppError.Unexpected ?: return null
        var cursor: Throwable? = unexpected.cause
        var depth = 0
        while (cursor != null && depth < MAX_CAUSE_DEPTH) {
            val matched = cursor as? SourceCatalogRateLimitedException
            if (matched != null) return matched
            cursor = cursor.cause
            depth++
        }
        return null
    }

    companion object {
        const val SUCCESS_RESUME_THROTTLE_MS = 300_000L
        const val FAILED_RESUME_THROTTLE_MS = 60_000L
        private const val BACKOFF_STEP_1_MS = 30_000L
        private const val BACKOFF_STEP_2_MS = 60_000L
        private const val BACKOFF_STEP_3_MS = 120_000L
        private const val BACKOFF_STEP_4_MS = 300_000L
        private const val BACKOFF_STEP_5_MS = 900_000L
        val BACKOFF_STEPS_MS: List<Long> =
            listOf(
                BACKOFF_STEP_1_MS,
                BACKOFF_STEP_2_MS,
                BACKOFF_STEP_3_MS,
                BACKOFF_STEP_4_MS,
                BACKOFF_STEP_5_MS,
            )
        private const val MILLIS_PER_SECOND = 1_000L
        private const val MAX_CAUSE_DEPTH = 8
    }
}

private fun defaultMonotonicClock(): () -> Long {
    val start = TimeSource.Monotonic.markNow()
    return { start.elapsedNow().inWholeMilliseconds }
}
