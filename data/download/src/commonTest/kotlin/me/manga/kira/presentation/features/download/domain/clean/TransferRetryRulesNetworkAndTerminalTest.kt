package me.manga.kira.presentation.features.download.domain.clean

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pure-logic tests for P1-3 retry rules in [TransferRetryRules]:
 * - terminal HTTP 400/404/410 fail fast with zero retries,
 * - transient `NSURLError:` codes receive an extended retry budget (5 attempts, 60s cap),
 * - HTTP 429/503 `[retry-after=<seconds>]` delays are parsed and clamped to 1..60 seconds,
 * - Cloudflare challenge classification (`isChallenge = true`) is preserved on exhausted 403/429/503/520..524.
 */
class TransferRetryRulesNetworkAndTerminalTest {
    @Test
    fun terminalHttpErrorsFailFastOnFirstAttempt() {
        for (status in listOf(400, 404, 410)) {
            assertEquals(
                TransferRetryRules.Decision.FailChapter(isChallenge = false),
                TransferRetryRules.decide(attempts = 1, maxAttempts = 3, message = "HTTP $status"),
                "HTTP $status must fail fast without retrying",
            )
        }
    }

    @Test
    fun transientNsUrlErrorsReceiveExtendedBudgetAnd60sBackoffCap() {
        val transientCodes = listOf(-1009, -1005, -1001, -1003, -1004, -1006)
        for (code in transientCodes) {
            val message = "NSURLError:$code: transient network failure"
            assertEquals(
                TransferRetryRules.Decision.Retry(delayMs = 2_000L),
                TransferRetryRules.decide(attempts = 1, maxAttempts = 3, message = message),
                "code=$code attempt=1",
            )
            assertEquals(
                TransferRetryRules.Decision.Retry(delayMs = 8_000L),
                TransferRetryRules.decide(attempts = 3, maxAttempts = 3, message = message),
                "code=$code attempt=3 must still retry under extended budget",
            )
            assertEquals(
                TransferRetryRules.Decision.Retry(delayMs = 16_000L),
                TransferRetryRules.decide(attempts = 4, maxAttempts = 3, message = message),
                "code=$code attempt=4 must still retry under extended budget",
            )
            assertEquals(
                TransferRetryRules.Decision.FailChapter(isChallenge = false),
                TransferRetryRules.decide(
                    attempts = TransferRetryRules.MAX_TRANSIENT_NETWORK_ATTEMPTS,
                    maxAttempts = 3,
                    message = message,
                ),
                "code=$code attempt=5 must exhaust extended budget",
            )
        }
        assertEquals(
            TransferRetryRules.Decision.Retry(delayMs = 60_000L),
            TransferRetryRules.decide(
                attempts = 6,
                maxAttempts = 8,
                message = "NSURLError:-1009: offline",
            ),
            "Transient network backoff must cap at 60_000ms",
        )
    }

    @Test
    fun retryAfterTagOn429And503ControlsDelayAndClampsToOneThroughSixtySeconds() {
        assertEquals(
            TransferRetryRules.Decision.Retry(delayMs = 15_000L),
            TransferRetryRules.decide(attempts = 1, maxAttempts = 3, message = "HTTP 429 [retry-after=15]"),
        )
        assertEquals(
            TransferRetryRules.Decision.Retry(delayMs = 1_000L),
            TransferRetryRules.decide(attempts = 1, maxAttempts = 3, message = "HTTP 429 [retry-after=0]"),
        )
        assertEquals(
            TransferRetryRules.Decision.Retry(delayMs = 60_000L),
            TransferRetryRules.decide(attempts = 1, maxAttempts = 3, message = "HTTP 503 [retry-after=300]"),
        )
        assertEquals(
            TransferRetryRules.Decision.Retry(delayMs = 2_000L),
            TransferRetryRules.decide(attempts = 1, maxAttempts = 3, message = "HTTP 500 [retry-after=30]"),
            "Retry-After only overrides delay on HTTP 429/503",
        )
    }

    @Test
    fun exhaustedChallengeStatusesPreserveCloudflareClassification() {
        val challengeMessages =
            listOf(
                "HTTP 403",
                "HTTP 429 [retry-after=15]",
                "HTTP 503 [retry-after=10]",
                "HTTP 520",
                "HTTP 521",
                "HTTP 522",
                "HTTP 523",
                "HTTP 524",
            )
        for (message in challengeMessages) {
            assertEquals(
                TransferRetryRules.Decision.FailChapter(isChallenge = true),
                TransferRetryRules.decide(attempts = 3, maxAttempts = 3, message = message),
                "Exhausted $message must route to Cloudflare challenge",
            )
        }
    }
}
