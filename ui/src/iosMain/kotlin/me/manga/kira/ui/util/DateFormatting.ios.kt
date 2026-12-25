package me.manga.kira.ui.util

import kotlinx.datetime.LocalDate
import kotlinx.datetime.number
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarIdentifierGregorian
import platform.Foundation.NSDate
import platform.Foundation.NSDateComponents
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSDateFormatterMediumStyle
import platform.Foundation.NSDateFormatterNoStyle
import platform.Foundation.NSDateFormatterShortStyle
import platform.Foundation.NSLocale
import platform.Foundation.NSTimeZone
import platform.Foundation.currentLocale
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.localTimeZone
import platform.Foundation.localeIdentifier
import platform.Foundation.preferredLanguages
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

private const val MILLIS_PER_SECOND = 1000.0
private const val NOON_HOUR = 12L

/**
 * Cached iOS date/time formatters and Gregorian calendar keyed on `(localeId, timeZoneId)`.
 *
 * Mirrors `NumberFormatting.ios.kt`: all call sites are main-thread composition (`NSDateFormatter`
 * is not thread-safe), so the single cache slot avoids allocating a formatter per recomposition
 * while rebuilding immediately after an in-app language switch (`AppleLanguages`) or time-zone
 * change.
 */
private class LocaleDateFormatters(
    val localeId: String,
    val timeZoneId: String,
    val timeZone: NSTimeZone,
) {
    private val locale = NSLocale(localeIdentifier = localeId)

    /**
     * Explicit Gregorian calendar for converting ISO-8601 [LocalDate] components to [NSDate],
     * preventing year corruption when the device uses Hijri, Japanese, Buddhist, or other
     * non-Gregorian calendars.
     */
    val gregorianCalendar: NSCalendar =
        NSCalendar(calendarIdentifier = NSCalendarIdentifierGregorian).apply {
            setTimeZone(timeZone)
        }

    val dateFormatter: NSDateFormatter =
        NSDateFormatter().apply {
            dateStyle = NSDateFormatterMediumStyle
            timeStyle = NSDateFormatterNoStyle
            locale = this@LocaleDateFormatters.locale
            this.timeZone = this@LocaleDateFormatters.timeZone
        }

    val dateTimeFormatter: NSDateFormatter =
        NSDateFormatter().apply {
            dateStyle = NSDateFormatterMediumStyle
            timeStyle = NSDateFormatterShortStyle
            locale = this@LocaleDateFormatters.locale
            this.timeZone = this@LocaleDateFormatters.timeZone
        }
}

private var cachedDateFormatters: LocaleDateFormatters? = null

private fun dateFormatters(): LocaleDateFormatters {
    val localeId =
        (NSLocale.preferredLanguages.firstOrNull() as? String)
            ?: NSLocale.currentLocale.localeIdentifier
    val timeZone = NSTimeZone.localTimeZone
    val timeZoneId = timeZone.name
    cachedDateFormatters
        ?.takeIf { it.localeId == localeId && it.timeZoneId == timeZoneId }
        ?.let { return it }
    return LocaleDateFormatters(localeId, timeZoneId, timeZone)
        .also { cachedDateFormatters = it }
}

/** iOS: `NSDateFormatter` medium date against the active app language and local time zone. */
actual fun formatLocalizedDate(date: LocalDate): String {
    val formatters = dateFormatters()
    val components =
        NSDateComponents().apply {
            year = date.year.toLong()
            month = date.month.number.toLong()
            day = date.day.toLong()
            hour = NOON_HOUR
            timeZone = formatters.timeZone
        }
    val nsDate = formatters.gregorianCalendar.dateFromComponents(components) ?: return date.toString()
    return formatters.dateFormatter.stringFromDate(nsDate)
}

/** iOS: `NSDateFormatter` medium date + short time against the active app language and local time zone. */
@OptIn(ExperimentalTime::class)
actual fun formatLocalizedDateTime(instant: Instant): String {
    val nsDate = NSDate.dateWithTimeIntervalSince1970(instant.toEpochMilliseconds() / MILLIS_PER_SECOND)
    return dateFormatters().dateTimeFormatter.stringFromDate(nsDate)
}
