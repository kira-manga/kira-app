package me.manga.kira.sources.config

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.sources.contracts.SourceCatalogRateLimitedException
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.TimeSource

/**
 * Coordinates cold-start local cache restoration, foreground-resume throttling,
 * server `Retry-After`, and capped exponential backoff without fixed-interval polling.
 */
class SourceCatalogRefreshScheduler(
    private val updateManager: SourceUpdateManager,
    private val nowMillis: () -> Long = defaultMonotonicClock(),
    private val delayMillis: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val futureIsoTimestamp: (Long) -> String = ::defaultFutureIsoTimestamp,
) {
    private val nextRefreshAt = MutableStateFlow<String?>(null)
    val nextScheduledRefreshAt: StateFlow<String?> = nextRefreshAt.asStateFlow()

    private val stateMutex = Mutex()
    private var hasInitialized = false
    private var lastAttemptAtMillis: Long? = null
    private var lastAttemptFailed = false
    private var consecutiveFailures = 0
    private var rateLimitedUntilMillis = 0L
    private var successGeneration = 0L

    /** Runs one foreground lifecycle session; cancel when the app leaves STARTED. */
    suspend fun onForegroundSession() {
        val alreadyInitialized = stateMutex.withLock { hasInitialized }
        if (!alreadyInitialized) {
            updateManager.restoreLocalSelection()
            stateMutex.withLock { hasInitialized = true }
            runRefreshWithBackoff(force = false)
        } else {
            val action =
                stateMutex.withLock {
                    consecutiveFailures = 0
                    val now = nowMillis()
                    val throttleMs = if (lastAttemptFailed) FAILED_RESUME_THROTTLE_MS else SUCCESS_RESUME_THROTTLE_MS
                    val lastAttempt = lastAttemptAtMillis
                    if (lastAttempt == null || now - lastAttempt >= throttleMs) {
                        val remainingRateLimit = (rateLimitedUntilMillis - now).coerceAtLeast(0L)
                        ResumeAction.Run(remainingRateLimit = remainingRateLimit, generation = successGeneration)
                    } else {
                        ResumeAction.Throttled
                    }
                }
            if (action is ResumeAction.Run) {
                if (action.remainingRateLimit > 0L) {
                    publishNextRefreshAt(futureIsoTimestamp(action.remainingRateLimit))
                    delayMillis(action.remainingRateLimit)
                    if (stateMutex.withLock { successGeneration != action.generation }) {
                        return
                    }
                }
                runRefreshWithBackoff(force = false)
            }
        }
    }

    /** Explicit user-initiated refresh: resets backoff, bypasses throttle, and sends `no-cache`. */
    suspend fun manualRefresh(): AppResult<SourceConfigDocument> {
        stateMutex.withLock {
            hasInitialized = true
            consecutiveFailures = 0
        }
        return executeAttempt(force = true)
    }

    private suspend fun runRefreshWithBackoff(force: Boolean) {
        while (true) {
            val result = executeAttempt(force = force)
            if (result is AppResult.Success) {
                return
            }
            val (delayMs, generationBeforeDelay) =
                stateMutex.withLock {
                    computeNextBackoffDelayMillisLocked(result) to successGeneration
                }
            publishNextRefreshAt(futureIsoTimestamp(delayMs))
            delayMillis(delayMs)
            if (stateMutex.withLock { successGeneration != generationBeforeDelay }) {
                return
            }
        }
    }

    private suspend fun executeAttempt(force: Boolean): AppResult<SourceConfigDocument> {
        publishNextRefreshAt(null)
        val result = updateManager.refresh(force = force)
        val nextIso =
            stateMutex.withLock {
                val now = nowMillis()
                lastAttemptAtMillis = now
                if (result is AppResult.Success) {
                    lastAttemptFailed = false
                    consecutiveFailures = 0
                    rateLimitedUntilMillis = 0L
                    successGeneration++
                    futureIsoTimestamp(SUCCESS_RESUME_THROTTLE_MS)
                } else {
                    lastAttemptFailed = true
                    val rateLimited = findRateLimitedException(result)
                    val retryAfterMs = rateLimited?.retryAfterSeconds?.coerceAtLeast(0L)?.times(MILLIS_PER_SECOND)
                    if (retryAfterMs != null && retryAfterMs > 0L) {
                        rateLimitedUntilMillis = maxOf(rateLimitedUntilMillis, now + retryAfterMs)
                    }
                    null
                }
            }
        if (nextIso != null) {
            publishNextRefreshAt(nextIso)
        }
        return result
    }

    private fun publishNextRefreshAt(isoTimestamp: String?) {
        nextRefreshAt.value = isoTimestamp
        (updateManager as? IncrementalSourceCatalogManager)?.recordNextScheduledRefreshAt(isoTimestamp)
    }

    private fun computeNextBackoffDelayMillisLocked(failure: AppResult<SourceConfigDocument>): Long {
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

    private fun findRateLimitedException(result: AppResult<SourceConfigDocument>): SourceCatalogRateLimitedException? {
        var cursor: Throwable? = ((result as? AppResult.Failure)?.error as? AppError.Unexpected)?.cause
        var matched: SourceCatalogRateLimitedException? = null
        var depth = 0
        while (cursor != null && matched == null && depth < MAX_CAUSE_DEPTH) {
            matched = cursor as? SourceCatalogRateLimitedException
            cursor = cursor.cause
            depth++
        }
        return matched
    }

    private sealed interface ResumeAction {
        data object Throttled : ResumeAction

        data class Run(
            val remainingRateLimit: Long,
            val generation: Long,
        ) : ResumeAction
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

@OptIn(ExperimentalTime::class)
private fun defaultFutureIsoTimestamp(delayMs: Long): String = (Clock.System.now() + delayMs.milliseconds).toString()
