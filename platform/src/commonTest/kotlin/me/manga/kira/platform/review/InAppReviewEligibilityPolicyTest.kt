@file:Suppress("MagicNumber")

package me.manga.kira.platform.review

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InAppReviewEligibilityPolicyTest {
    private val dayMillis = 24L * 60L * 60L * 1000L
    private val t0 = 1_700_000_000_000L

    @Test
    fun firstLaunchRecordsFirstOpenWithoutPrompting() {
        val decision =
            InAppReviewEligibilityPolicy.evaluate(
                state = InAppReviewState(),
                nowMillis = t0,
                currentAppVersion = "1.0.0",
            )
        assertFalse(decision.shouldPrompt)
        assertEquals(t0, decision.updatedState.firstOpenTimeMillis)
        assertEquals(null, decision.updatedState.lastAttemptTimeMillis)
        assertEquals(null, decision.updatedState.lastAttemptVersion)
    }

    @Test
    fun suppressesPromptBeforeTwentyDaysAndAllowsAtTwentyDays() {
        val seeded = InAppReviewState(firstOpenTimeMillis = t0)
        val tooEarly =
            InAppReviewEligibilityPolicy.evaluate(
                state = seeded,
                nowMillis = t0 + 19L * dayMillis,
                currentAppVersion = "1.0.0",
            )
        assertFalse(tooEarly.shouldPrompt)
        assertEquals(seeded, tooEarly.updatedState)

        val eligibleAt = t0 + 20L * dayMillis
        val allowed =
            InAppReviewEligibilityPolicy.evaluate(
                state = seeded,
                nowMillis = eligibleAt,
                currentAppVersion = "1.0.0",
            )
        assertTrue(allowed.shouldPrompt)
        assertEquals(eligibleAt, allowed.updatedState.lastAttemptTimeMillis)
        assertEquals("1.0.0", allowed.updatedState.lastAttemptVersion)
    }

    @Test
    fun enforcesNinetyDayCooldownEvenAfterAppUpgrade() {
        val firstAttemptAt = t0 + 25L * dayMillis
        val afterFirst =
            InAppReviewState(
                firstOpenTimeMillis = t0,
                lastAttemptTimeMillis = firstAttemptAt,
                lastAttemptVersion = "1.0.0",
            )

        val duringCooldown =
            InAppReviewEligibilityPolicy.evaluate(
                state = afterFirst,
                nowMillis = firstAttemptAt + 89L * dayMillis,
                currentAppVersion = "2.0.0",
            )
        assertFalse(duringCooldown.shouldPrompt)

        val afterCooldown =
            InAppReviewEligibilityPolicy.evaluate(
                state = afterFirst,
                nowMillis = firstAttemptAt + 90L * dayMillis,
                currentAppVersion = "2.0.0",
            )
        assertTrue(afterCooldown.shouldPrompt)
        assertEquals("2.0.0", afterCooldown.updatedState.lastAttemptVersion)
    }

    @Test
    fun allowsAtMostOneAttemptPerAppVersionEvenAfterCooldown() {
        val firstAttemptAt = t0 + 25L * dayMillis
        val afterFirst =
            InAppReviewState(
                firstOpenTimeMillis = t0,
                lastAttemptTimeMillis = firstAttemptAt,
                lastAttemptVersion = "1.0.0",
            )

        val sameVersionLater =
            InAppReviewEligibilityPolicy.evaluate(
                state = afterFirst,
                nowMillis = firstAttemptAt + 120L * dayMillis,
                currentAppVersion = "1.0.0",
            )
        assertFalse(sameVersionLater.shouldPrompt)
    }

    @Test
    fun suppressesPromptWhenSystemClockRollsBack() {
        val seeded =
            InAppReviewState(
                firstOpenTimeMillis = t0 + 30L * dayMillis,
                lastAttemptTimeMillis = t0 + 60L * dayMillis,
                lastAttemptVersion = "1.0.0",
            )

        val rolledBackBeforeFirstOpen =
            InAppReviewEligibilityPolicy.evaluate(
                state = InAppReviewState(firstOpenTimeMillis = t0),
                nowMillis = t0 - dayMillis,
                currentAppVersion = "1.0.0",
            )
        assertFalse(rolledBackBeforeFirstOpen.shouldPrompt)

        val rolledBackBeforeLastAttempt =
            InAppReviewEligibilityPolicy.evaluate(
                state = seeded,
                nowMillis = t0 + 50L * dayMillis,
                currentAppVersion = "2.0.0",
            )
        assertFalse(rolledBackBeforeLastAttempt.shouldPrompt)
    }
}
