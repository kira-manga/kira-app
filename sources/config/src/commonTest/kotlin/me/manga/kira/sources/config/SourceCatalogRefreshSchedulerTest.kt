package me.manga.kira.sources.config

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.sources.contracts.SourceCatalogRateLimitedException
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.UpdateState
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SourceCatalogRefreshSchedulerTest {
    @Test
    fun coldStartRestoresLocalSelectionBeforeRemoteAndDoesNotPollAfterSuccess() =
        runTest {
            val events = mutableListOf<String>()
            val manager =
                RecordingUpdateManager(
                    onRestore = { events += "restore" },
                    onRefresh = { force ->
                        events += "refresh:$force"
                        AppResult.Success(EMPTY_DOC)
                    },
                )
            var now = 0L
            val delays = mutableListOf<Long>()
            val scheduler =
                SourceCatalogRefreshScheduler(
                    updateManager = manager,
                    nowMillis = { now },
                    delayMillis = { ms ->
                        delays += ms
                        now += ms
                    },
                )

            scheduler.onForegroundSession()

            assertEquals(listOf("restore", "refresh:false"), events)
            assertTrue(delays.isEmpty())
        }

    @Test
    fun foregroundResumeIsThrottledFiveMinutesAfterSuccessAndOneMinuteAfterFailure() =
        runTest {
            val forceFlags = mutableListOf<Boolean>()
            var failNext = false
            val manager =
                RecordingUpdateManager(
                    onRefresh = { force ->
                        forceFlags += force
                        if (failNext) {
                            AppResult.Failure(AppError.Unexpected("boom", IllegalStateException("offline")))
                        } else {
                            AppResult.Success(EMPTY_DOC)
                        }
                    },
                )
            var now = 0L
            val scheduler =
                SourceCatalogRefreshScheduler(
                    updateManager = manager,
                    nowMillis = { now },
                    delayMillis = { throw CancellationException("backgrounded") },
                )

            scheduler.onForegroundSession()
            assertEquals(listOf(false), forceFlags)

            now += FOUR_MINUTES_MS
            scheduler.onForegroundSession()
            assertEquals(listOf(false), forceFlags)

            now += ONE_MINUTE_MS
            failNext = true
            runCatching { scheduler.onForegroundSession() }
            assertEquals(listOf(false, false), forceFlags)

            now += THIRTY_SECONDS_MS
            scheduler.onForegroundSession()
            assertEquals(listOf(false, false), forceFlags)

            now += THIRTY_SECONDS_MS
            failNext = false
            scheduler.onForegroundSession()
            assertEquals(listOf(false, false, false), forceFlags)
        }

    @Test
    fun retryAfterAndExponentialBackoffAreHonoredAndResetOnResumeOrManualRefresh() =
        runTest {
            val results =
                ArrayDeque<AppResult<SourceConfigDocument>>(
                    listOf(
                        rateLimitedFailure(retryAfterSeconds = RETRY_AFTER_90S),
                        plainFailure(),
                        plainFailure(),
                        plainFailure(),
                        plainFailure(),
                        plainFailure(),
                        AppResult.Success(EMPTY_DOC),
                    ),
                )
            val forceFlags = mutableListOf<Boolean>()
            val manager =
                RecordingUpdateManager(
                    onRefresh = { force ->
                        forceFlags += force
                        results.removeFirst()
                    },
                )
            var now = 0L
            val delays = mutableListOf<Long>()
            val scheduler =
                SourceCatalogRefreshScheduler(
                    updateManager = manager,
                    nowMillis = { now },
                    delayMillis = { ms ->
                        delays += ms
                        now += ms
                    },
                )

            scheduler.onForegroundSession()

            assertEquals(
                listOf(
                    RETRY_AFTER_90S_MS,
                    BACKOFF_60S_MS,
                    BACKOFF_2M_MS,
                    BACKOFF_5M_MS,
                    BACKOFF_15M_MS,
                    BACKOFF_15M_MS,
                ),
                delays,
            )
            assertTrue(forceFlags.all { !it })

            // Manual refresh bypasses throttle and sends force = true (Cache-Control: no-cache).
            results.addLast(AppResult.Success(EMPTY_DOC))
            val manual = scheduler.manualRefresh()
            assertTrue(manual is AppResult.Success)
            assertEquals(true, forceFlags.last())
        }

    @Test
    fun foregroundResumeResetsExponentialBackoffStepToThirtySeconds() =
        runTest {
            var now = 0L
            val delays = mutableListOf<Long>()
            val manager =
                RecordingUpdateManager(
                    onRefresh = { plainFailure() },
                )
            var attemptsBeforeCancel = 2
            val scheduler =
                SourceCatalogRefreshScheduler(
                    updateManager = manager,
                    nowMillis = { now },
                    delayMillis = { ms ->
                        delays += ms
                        now += ms
                        attemptsBeforeCancel--
                        if (attemptsBeforeCancel <= 0) {
                            throw CancellationException("left foreground")
                        }
                    },
                )

            runCatching { scheduler.onForegroundSession() }
            assertEquals(listOf(BACKOFF_30S_MS, BACKOFF_60S_MS), delays)

            // Resume after >= 60s throttle: backoff must restart from 30s, not 2m.
            attemptsBeforeCancel = 1
            now += ONE_MINUTE_MS
            runCatching { scheduler.onForegroundSession() }
            assertEquals(listOf(BACKOFF_30S_MS, BACKOFF_60S_MS, BACKOFF_30S_MS), delays)
        }

    private fun plainFailure(): AppResult.Failure =
        AppResult.Failure(
            AppError.Unexpected("network", IllegalStateException("offline")),
        )

    private fun rateLimitedFailure(retryAfterSeconds: Long): AppResult.Failure =
        AppResult.Failure(
            AppError.Unexpected(
                "rate limited",
                SourceCatalogRateLimitedException(HTTP_TOO_MANY_REQUESTS, retryAfterSeconds, "429"),
            ),
        )

    private class RecordingUpdateManager(
        private val onRestore: () -> Unit = {},
        private val onRefresh: (Boolean) -> AppResult<SourceConfigDocument>,
    ) : SourceUpdateManager {
        override val state: StateFlow<UpdateState> =
            MutableStateFlow(UpdateState.Active(1L, UpdateState.Origin.BUNDLED))
        override val acceptedDocument: StateFlow<SourceConfigDocument> = MutableStateFlow(EMPTY_DOC)

        override fun activeDocument(): SourceConfigDocument = EMPTY_DOC

        override suspend fun refresh(): AppResult<SourceConfigDocument> = refresh(force = false)

        override suspend fun refresh(force: Boolean): AppResult<SourceConfigDocument> = onRefresh(force)

        override suspend fun restoreLocalSelection(): AppResult<SourceConfigDocument> {
            onRestore()
            return AppResult.Success(EMPTY_DOC)
        }
    }

    private companion object {
        val EMPTY_DOC = SourceConfigDocument(schemaVersion = 1, revision = 1L)
        const val HTTP_TOO_MANY_REQUESTS = 429
        const val RETRY_AFTER_90S = 90L
        const val RETRY_AFTER_90S_MS = 90_000L
        const val THIRTY_SECONDS_MS = 30_000L
        const val ONE_MINUTE_MS = 60_000L
        const val FOUR_MINUTES_MS = 240_000L
        const val BACKOFF_30S_MS = 30_000L
        const val BACKOFF_60S_MS = 60_000L
        const val BACKOFF_2M_MS = 120_000L
        const val BACKOFF_5M_MS = 300_000L
        const val BACKOFF_15M_MS = 900_000L
    }
}
