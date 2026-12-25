package me.manga.kira.ui.util

import kotlinx.datetime.LocalDate
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Formats a calendar [LocalDate] using the active platform locale's medium date style
 * (e.g., `Jun 1, 2026` in `en-US`, `01.06.2026` in `de-DE`, `2026/06/01` in `ja-JP`).
 */
expect fun formatLocalizedDate(date: LocalDate): String

/**
 * Formats an [Instant] in the local system timezone using the active platform locale's medium
 * date + short time style.
 */
@OptIn(ExperimentalTime::class)
expect fun formatLocalizedDateTime(instant: Instant): String
