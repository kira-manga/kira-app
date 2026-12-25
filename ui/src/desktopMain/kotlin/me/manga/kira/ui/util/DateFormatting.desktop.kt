package me.manga.kira.ui.util

import kotlinx.datetime.LocalDate
import kotlinx.datetime.number
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import java.time.Instant as JavaInstant
import java.time.LocalDate as JavaLocalDate

/** Desktop (JVM): `DateTimeFormatter` against the active JVM default locale and system time zone. */
actual fun formatLocalizedDate(date: LocalDate): String {
    val javaDate = JavaLocalDate.of(date.year, date.month.number, date.day)
    return DateTimeFormatter
        .ofLocalizedDate(FormatStyle.MEDIUM)
        .withLocale(Locale.getDefault())
        .format(javaDate)
}

/** Desktop (JVM): `DateTimeFormatter` medium-date + short-time in the active locale and system time zone. */
@OptIn(ExperimentalTime::class)
actual fun formatLocalizedDateTime(instant: Instant): String {
    val zoned = JavaInstant.ofEpochMilli(instant.toEpochMilliseconds()).atZone(ZoneId.systemDefault())
    return DateTimeFormatter
        .ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withLocale(Locale.getDefault())
        .format(zoned)
}
