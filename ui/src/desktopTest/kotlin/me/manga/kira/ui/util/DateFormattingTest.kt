@file:Suppress("MagicNumber")

package me.manga.kira.ui.util

import kotlinx.datetime.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import java.time.Instant as JavaInstant
import java.time.LocalDate as JavaLocalDate

@OptIn(ExperimentalTime::class)
class DateFormattingTest {
    private val sampleDate = LocalDate(year = 2026, month = 6, day = 15)
    private val sampleInstant = Instant.parse("2026-06-15T14:30:00Z")

    private val shippingLocales =
        listOf(
            Locale.forLanguageTag("en-US"),
            Locale.forLanguageTag("de-DE"),
            Locale.forLanguageTag("ar"),
            Locale.forLanguageTag("ja-JP"),
            Locale.forLanguageTag("ru-RU"),
        )

    @Test
    fun formatLocalizedDateFollowsJvmDefaultLocale() {
        val renderedByLocale = mutableMapOf<String, String>()
        val javaDate = JavaLocalDate.of(2026, 6, 15)

        shippingLocales.forEach { locale ->
            val formatted = withLocale(locale) { formatLocalizedDate(sampleDate) }
            val expected =
                DateTimeFormatter
                    .ofLocalizedDate(FormatStyle.MEDIUM)
                    .withLocale(locale)
                    .format(javaDate)
            assertEquals(expected, formatted, locale.toLanguageTag())
            renderedByLocale[locale.toLanguageTag()] = formatted
        }

        assertNotEquals(renderedByLocale["en-US"], renderedByLocale["de-DE"])
        assertNotEquals(renderedByLocale["en-US"], renderedByLocale["ja-JP"])
        assertNotEquals(renderedByLocale["en-US"], renderedByLocale["ru-RU"])
        assertNotEquals(renderedByLocale["en-US"], renderedByLocale["ar"])
    }

    @Test
    fun formatLocalizedDateTimeFollowsJvmDefaultLocale() {
        val zoned = JavaInstant.ofEpochMilli(sampleInstant.toEpochMilliseconds()).atZone(ZoneId.systemDefault())
        val renderedByLocale = mutableMapOf<String, String>()

        shippingLocales.forEach { locale ->
            val formatted = withLocale(locale) { formatLocalizedDateTime(sampleInstant) }
            val expected =
                DateTimeFormatter
                    .ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                    .withLocale(locale)
                    .format(zoned)
            assertEquals(expected, formatted, locale.toLanguageTag())
            renderedByLocale[locale.toLanguageTag()] = formatted
        }

        assertNotEquals(renderedByLocale["en-US"], renderedByLocale["de-DE"])
        assertNotEquals(renderedByLocale["en-US"], renderedByLocale["ja-JP"])
        assertNotEquals(renderedByLocale["en-US"], renderedByLocale["ru-RU"])
        assertNotEquals(renderedByLocale["en-US"], renderedByLocale["ar"])
    }

    private fun <T> withLocale(
        locale: Locale,
        block: () -> T,
    ): T {
        val previous = Locale.getDefault()
        Locale.setDefault(locale)
        return try {
            block()
        } finally {
            Locale.setDefault(previous)
        }
    }
}
