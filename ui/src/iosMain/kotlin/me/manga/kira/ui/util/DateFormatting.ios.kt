package me.manga.kira.ui.util

import kotlinx.datetime.LocalDate
import kotlinx.datetime.number
import platform.Foundation.NSCalendar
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

private fun activeLocale(): NSLocale {
    val localeId =
        (NSLocale.preferredLanguages.firstOrNull() as? String)
            ?: NSLocale.currentLocale.localeIdentifier
    return NSLocale(localeIdentifier = localeId)
}

/** iOS: `NSDateFormatter` medium date against the active app language and local time zone. */
actual fun formatLocalizedDate(date: LocalDate): String {
    val timeZone = NSTimeZone.localTimeZone
    val calendar = NSCalendar.currentCalendar.apply { setTimeZone(timeZone) }
    val components =
        NSDateComponents().apply {
            year = date.year.toLong()
            month = date.month.number.toLong()
            day = date.day.toLong()
            hour = NOON_HOUR
            this.timeZone = timeZone
        }
    val nsDate = calendar.dateFromComponents(components) ?: return date.toString()
    val formatter =
        NSDateFormatter().apply {
            dateStyle = NSDateFormatterMediumStyle
            timeStyle = NSDateFormatterNoStyle
            locale = activeLocale()
            this.timeZone = timeZone
        }
    return formatter.stringFromDate(nsDate)
}

/** iOS: `NSDateFormatter` medium date + short time against the active app language and local time zone. */
@OptIn(ExperimentalTime::class)
actual fun formatLocalizedDateTime(instant: Instant): String {
    val nsDate = NSDate.dateWithTimeIntervalSince1970(instant.toEpochMilliseconds() / MILLIS_PER_SECOND)
    val formatter =
        NSDateFormatter().apply {
            dateStyle = NSDateFormatterMediumStyle
            timeStyle = NSDateFormatterShortStyle
            locale = activeLocale()
            timeZone = NSTimeZone.localTimeZone
        }
    return formatter.stringFromDate(nsDate)
}
