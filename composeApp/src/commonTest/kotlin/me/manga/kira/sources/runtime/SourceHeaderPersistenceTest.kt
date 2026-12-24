package me.manga.kira.sources.runtime

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SourceHeaderPersistenceTest {
    @Test
    fun outOfOrderDelayedWritesConvergeToLatestCookieAndUserAgent() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val stored = mutableMapOf<String, Map<String, String>>()
            val persistence =
                SourceHeaderPersistence(
                    readHeaders = { api -> stored[api] },
                    writeHeaders = { api, headers ->
                        stored[api] = headers
                        true
                    },
                    ioDispatcher = dispatcher,
                )

            // Newer sequence 2 commits before delayed sequence 1 reaches the store.
            assertTrue(
                persistence.persistHeadersWithSequence(
                    api = "source-a",
                    headers = mapOf("Cookie" to "cf=new", "User-Agent" to "UA-2"),
                    sequence = 2L,
                ),
            )
            assertTrue(
                persistence.persistHeadersWithSequence(
                    api = "source-a",
                    headers = mapOf("Cookie" to "cf=old", "User-Agent" to "UA-1"),
                    sequence = 1L,
                ),
            )

            assertEquals(mapOf("Cookie" to "cf=new", "User-Agent" to "UA-2"), stored["source-a"])
        }

    @Test
    fun cookieOnlyUpdatePreservesExistingUserAgent() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val stored = mutableMapOf<String, Map<String, String>>()
            val persistence =
                SourceHeaderPersistence(
                    readHeaders = { api -> stored[api] },
                    writeHeaders = { api, headers ->
                        stored[api] = headers
                        true
                    },
                    ioDispatcher = dispatcher,
                )

            assertTrue(
                persistence.persistHeaders(
                    api = "source-a",
                    headers = mapOf("Cookie" to "cf=1", "User-Agent" to "UA-1"),
                ),
            )
            assertTrue(
                persistence.persistHeaders(
                    api = "source-a",
                    headers = mapOf("Cookie" to "cf=2"),
                ),
            )

            assertEquals(mapOf("Cookie" to "cf=2", "User-Agent" to "UA-1"), stored["source-a"])
        }

    @Test
    fun inFlightPersistCompletesUnderNonCancellableEvenWhenCallerCancels() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val stored = mutableMapOf<String, Map<String, String>>()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val persistence =
                SourceHeaderPersistence(
                    readHeaders = { api -> stored[api] },
                    writeHeaders = { api, headers ->
                        started.complete(Unit)
                        release.await()
                        stored[api] = headers
                        true
                    },
                    ioDispatcher = dispatcher,
                )

            val caller =
                launch(dispatcher) {
                    persistence.persistHeaders("source-a", mapOf("Cookie" to "cf=durable", "User-Agent" to "UA"))
                }
            advanceUntilIdle()
            started.await()
            caller.cancel()
            release.complete(Unit)
            advanceUntilIdle()

            assertEquals(mapOf("Cookie" to "cf=durable", "User-Agent" to "UA"), stored["source-a"])
        }

    @Test
    fun failedWriteReturnsFalseAndDoesNotPoisonSubsequentRetry() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val stored = mutableMapOf<String, Map<String, String>>()
            var shouldFail = true
            val persistence =
                SourceHeaderPersistence(
                    readHeaders = { api -> stored[api] },
                    writeHeaders = { api, headers ->
                        if (shouldFail) {
                            false
                        } else {
                            stored[api] = headers
                            true
                        }
                    },
                    ioDispatcher = dispatcher,
                )

            assertFalse(persistence.persistHeaders("source-a", mapOf("Cookie" to "cf=1")))
            assertEquals(null, stored["source-a"])

            shouldFail = false
            val retry = async(dispatcher) { persistence.persistHeaders("source-a", mapOf("Cookie" to "cf=1")) }
            assertTrue(retry.await())
            assertEquals(mapOf("Cookie" to "cf=1"), stored["source-a"])
        }
}
