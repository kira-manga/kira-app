package me.manga.kira.platform.review

/** Persisted signals governing automatic in-app review prompt eligibility. */
data class InAppReviewState(
    val firstOpenTimeMillis: Long? = null,
    val lastAttemptTimeMillis: Long? = null,
    val lastAttemptVersion: String? = null,
)

/** Pure evaluation outcome from [InAppReviewEligibilityPolicy.evaluate]. */
data class InAppReviewDecision(
    val shouldPrompt: Boolean,
    val updatedState: InAppReviewState,
)

/**
 * Pure eligibility gate for automatic in-app review prompts:
 *  - Records `firstOpenTimeMillis` on first launch without prompting.
 *  - Requires at least [MIN_AGE_SINCE_FIRST_OPEN_MILLIS] (20 days) since first open.
 *  - Enforces a [COOLDOWN_MILLIS] (90-day) cooldown between automatic attempts.
 *  - Caps automatic attempts at once per app version ([currentAppVersion]).
 *  - Guards against backward system-clock rollbacks.
 */
object InAppReviewEligibilityPolicy {
    private const val MILLIS_PER_DAY: Long = 24L * 60L * 60L * 1000L
    const val MIN_AGE_SINCE_FIRST_OPEN_MILLIS: Long = 20L * MILLIS_PER_DAY
    const val COOLDOWN_MILLIS: Long = 90L * MILLIS_PER_DAY

    fun evaluate(
        state: InAppReviewState,
        nowMillis: Long,
        currentAppVersion: String,
    ): InAppReviewDecision {
        val firstOpen = state.firstOpenTimeMillis?.takeIf { it > 0L }
        val normalizedVersion = currentAppVersion.trim()
        val lastAttempt = state.lastAttemptTimeMillis?.takeIf { it > 0L }
        val lastVersion = state.lastAttemptVersion?.trim()?.takeIf { it.isNotEmpty() }

        val decision =
            when {
                firstOpen == null ->
                    InAppReviewDecision(
                        shouldPrompt = false,
                        updatedState = state.copy(firstOpenTimeMillis = nowMillis),
                    )
                nowMillis < firstOpen ->
                    InAppReviewDecision(shouldPrompt = false, updatedState = state)
                lastAttempt != null && nowMillis < lastAttempt ->
                    InAppReviewDecision(shouldPrompt = false, updatedState = state)
                nowMillis - firstOpen < MIN_AGE_SINCE_FIRST_OPEN_MILLIS ->
                    InAppReviewDecision(shouldPrompt = false, updatedState = state)
                lastAttempt != null && nowMillis - lastAttempt < COOLDOWN_MILLIS ->
                    InAppReviewDecision(shouldPrompt = false, updatedState = state)
                normalizedVersion.isNotEmpty() && lastVersion == normalizedVersion ->
                    InAppReviewDecision(shouldPrompt = false, updatedState = state)
                else ->
                    InAppReviewDecision(
                        shouldPrompt = true,
                        updatedState =
                            state.copy(
                                firstOpenTimeMillis = firstOpen,
                                lastAttemptTimeMillis = nowMillis,
                                lastAttemptVersion = normalizedVersion.ifEmpty { lastVersion },
                            ),
                    )
            }
        return decision
    }
}
