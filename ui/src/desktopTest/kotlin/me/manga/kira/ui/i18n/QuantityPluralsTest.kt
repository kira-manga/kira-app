@file:Suppress("MagicNumber")

package me.manga.kira.ui.i18n

import androidx.compose.ui.test.ExperimentalTestApi
import me.manga.kira.ui.accessibility.runSharedControlSemanticsTest
import me.manga.kira.ui.generated.resources.Res
import me.manga.kira.ui.generated.resources.chapters_count
import me.manga.kira.ui.generated.resources.details_downloaded_header
import me.manga.kira.ui.generated.resources.items_count
import me.manga.kira.ui.generated.resources.time_days_ago
import me.manga.kira.ui.util.formatLocalizedInt
import me.manga.kira.ui.util.localizedPlural
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class QuantityPluralsTest {
    @Test
    fun allTwelveLocaleCatalogsHaveCompletePluralKeysAndCldrCategories() {
        val resRoot = resolveUiComposeResourcesRoot()
        assertTrue(resRoot.isDirectory, "Expected composeResources directory at ${resRoot.absolutePath}")

        EXPECTED_LOCALE_CLDR_CATEGORIES.forEach { (folder, expectedCategories) ->
            val xmlFile = File(resRoot, "$folder/strings_plurals.xml")
            assertTrue(xmlFile.isFile, "Missing $folder/strings_plurals.xml")

            val parsed = parsePluralsXml(xmlFile)
            assertEquals(
                EXPECTED_PLURAL_KEYS,
                parsed.plurals.keys,
                "Plural key mismatch in $folder/strings_plurals.xml",
            )
            assertEquals(
                EXPECTED_STRING_KEYS,
                parsed.strings,
                "String key mismatch in $folder/strings_plurals.xml",
            )
            parsed.plurals.forEach { (key, quantities) ->
                assertEquals(
                    expectedCategories,
                    quantities,
                    "CLDR quantity mismatch for $folder/$key",
                )
            }
        }

        val idContent = File(resRoot, "values-id/strings_plurals.xml").readText()
        val inContent = File(resRoot, "values-in/strings_plurals.xml").readText()
        assertEquals(idContent, inContent, "values-in/strings_plurals.xml must match values-id/strings_plurals.xml")
    }

    @Test
    fun englishPluralsResolveSingularAndPluralForms() =
        runSharedControlSemanticsTest(Locale.US) {
            val items = mutableMapOf<Int, String>()
            val days = mutableMapOf<Int, String>()
            val chapters = mutableMapOf<Int, String>()
            val downloaded = mutableMapOf<Int, String>()

            setContent {
                listOf(0, 1, 2, 5).forEach { count ->
                    items[count] = localizedPlural(Res.plurals.items_count, count)
                    days[count] = localizedPlural(Res.plurals.time_days_ago, count)
                    chapters[count] = localizedPlural(Res.plurals.chapters_count, count)
                }
                listOf(1, 2).forEach { count ->
                    downloaded[count] = localizedPlural(Res.plurals.details_downloaded_header, count, "13.00 MB")
                }
            }
            awaitIdle()

            assertEquals("0 items", items[0])
            assertEquals("1 item", items[1])
            assertEquals("2 items", items[2])
            assertEquals("5 items", items[5])

            assertEquals("0 days ago", days[0])
            assertEquals("1 day ago", days[1])
            assertEquals("2 days ago", days[2])
            assertEquals("5 days ago", days[5])

            assertEquals("0 Chapters", chapters[0])
            assertEquals("1 Chapter", chapters[1])
            assertEquals("2 Chapters", chapters[2])
            assertEquals("5 Chapters", chapters[5])

            assertEquals("13.00 MB • 1 downloaded", downloaded[1])
            assertEquals("13.00 MB • 2 downloaded", downloaded[2])
        }

    @Test
    fun arabicPluralsResolveAllSixCldrForms() =
        runSharedControlSemanticsTest(Locale.forLanguageTag("ar")) {
            val counts = listOf(0, 1, 2, 3, 11, 100)
            val items = mutableMapOf<Int, String>()
            val days = mutableMapOf<Int, String>()
            val formatted = mutableMapOf<Int, String>()

            setContent {
                counts.forEach { count ->
                    formatted[count] = formatLocalizedInt(count)
                    items[count] = localizedPlural(Res.plurals.items_count, count)
                    days[count] = localizedPlural(Res.plurals.time_days_ago, count)
                }
            }
            awaitIdle()

            assertEquals("${formatted[0]} عنصر", items[0])
            assertEquals("عنصر واحد", items[1])
            assertEquals("عنصران", items[2])
            assertEquals("${formatted[3]} عناصر", items[3])
            assertEquals("${formatted[11]} عنصرًا", items[11])
            assertEquals("${formatted[100]} عنصر", items[100])

            assertEquals("قبل ${formatted[0]} يوم", days[0])
            assertEquals("قبل يوم واحد", days[1])
            assertEquals("قبل يومين", days[2])
            assertEquals("قبل ${formatted[3]} أيام", days[3])
            assertEquals("قبل ${formatted[11]} يومًا", days[11])
            assertEquals("قبل ${formatted[100]} يوم", days[100])
        }

    @Test
    fun russianPluralsResolveOneFewAndManyForms() =
        runSharedControlSemanticsTest(Locale.forLanguageTag("ru")) {
            val counts = listOf(1, 2, 5, 21, 22, 25)
            val items = mutableMapOf<Int, String>()
            val days = mutableMapOf<Int, String>()

            setContent {
                counts.forEach { count ->
                    items[count] = localizedPlural(Res.plurals.items_count, count)
                    days[count] = localizedPlural(Res.plurals.time_days_ago, count)
                }
            }
            awaitIdle()

            assertEquals("1 элемент", items[1])
            assertEquals("2 элемента", items[2])
            assertEquals("5 элементов", items[5])
            assertEquals("21 элемент", items[21])
            assertEquals("22 элемента", items[22])
            assertEquals("25 элементов", items[25])

            assertEquals("1 день назад", days[1])
            assertEquals("2 дня назад", days[2])
            assertEquals("5 дней назад", days[5])
            assertEquals("21 день назад", days[21])
            assertEquals("22 дня назад", days[22])
            assertEquals("25 дней назад", days[25])
        }

    @Test
    fun frenchPluralsUseSingularForZeroAndOneAndPluralForTwo() =
        runSharedControlSemanticsTest(Locale.FRENCH) {
            val counts = listOf(0, 1, 2)
            val items = mutableMapOf<Int, String>()
            val chapters = mutableMapOf<Int, String>()

            setContent {
                counts.forEach { count ->
                    items[count] = localizedPlural(Res.plurals.items_count, count)
                    chapters[count] = localizedPlural(Res.plurals.chapters_count, count)
                }
            }
            awaitIdle()

            assertEquals("0 élément", items[0])
            assertEquals("1 élément", items[1])
            assertEquals("2 éléments", items[2])

            assertEquals("0 chapitre", chapters[0])
            assertEquals("1 chapitre", chapters[1])
            assertEquals("2 chapitres", chapters[2])
        }

    @Test
    fun japanesePluralsUseOtherFormAcrossAllCounts() =
        runSharedControlSemanticsTest(Locale.JAPANESE) {
            val counts = listOf(0, 1, 5)
            val items = mutableMapOf<Int, String>()
            val chapters = mutableMapOf<Int, String>()

            setContent {
                counts.forEach { count ->
                    items[count] = localizedPlural(Res.plurals.items_count, count)
                    chapters[count] = localizedPlural(Res.plurals.chapters_count, count)
                }
            }
            awaitIdle()

            assertEquals("0アイテム", items[0])
            assertEquals("1アイテム", items[1])
            assertEquals("5アイテム", items[5])

            assertEquals("0チャプター", chapters[0])
            assertEquals("1チャプター", chapters[1])
            assertEquals("5チャプター", chapters[5])
        }

    private fun resolveUiComposeResourcesRoot(): File =
        listOf(
            File("src/commonMain/composeResources"),
            File("ui/src/commonMain/composeResources"),
        ).firstOrNull { it.isDirectory } ?: File("src/commonMain/composeResources")

    private fun parsePluralsXml(file: File): ParsedPluralsXml {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val plurals = mutableMapOf<String, Set<String>>()
        val pluralNodes = doc.getElementsByTagName("plurals")
        for (i in 0 until pluralNodes.length) {
            val element = pluralNodes.item(i)
            val name = element.attributes.getNamedItem("name").nodeValue
            val quantities = mutableSetOf<String>()
            val children = element.childNodes
            for (j in 0 until children.length) {
                val child = children.item(j)
                if (child.nodeName == "item") {
                    quantities += child.attributes.getNamedItem("quantity").nodeValue
                }
            }
            plurals[name] = quantities
        }
        val strings = mutableSetOf<String>()
        val stringNodes = doc.getElementsByTagName("string")
        for (i in 0 until stringNodes.length) {
            val node = stringNodes.item(i)
            strings += node.attributes.getNamedItem("name").nodeValue
        }
        return ParsedPluralsXml(plurals = plurals, strings = strings)
    }

    private data class ParsedPluralsXml(
        val plurals: Map<String, Set<String>>,
        val strings: Set<String>,
    )

    private companion object {
        val ONE_OTHER = setOf("one", "other")
        val ONLY_OTHER = setOf("other")
        val ARABIC_CLDR = setOf("zero", "one", "two", "few", "many", "other")
        val RUSSIAN_CLDR = setOf("one", "few", "many", "other")

        val EXPECTED_LOCALE_CLDR_CATEGORIES: Map<String, Set<String>> =
            mapOf(
                "values" to ONE_OTHER,
                "values-ar" to ARABIC_CLDR,
                "values-de" to ONE_OTHER,
                "values-es" to ONE_OTHER,
                "values-fr" to ONE_OTHER,
                "values-id" to ONLY_OTHER,
                "values-in" to ONLY_OTHER,
                "values-it" to ONE_OTHER,
                "values-ja" to ONLY_OTHER,
                "values-pt" to ONE_OTHER,
                "values-ru" to RUSSIAN_CLDR,
                "values-tr" to ONE_OTHER,
            )

        val EXPECTED_PLURAL_KEYS: Set<String> =
            setOf(
                "items_count",
                "time_minutes_ago",
                "time_hours_ago",
                "time_days_ago",
                "time_weeks_ago",
                "time_months_ago",
                "time_years_ago",
                "chapters_count",
                "library_bulk_removed",
                "library_delete_selected_title",
                "selected_count",
                "details_downloaded_header",
                "user_feedbacks_found_count",
                "admin_complaints_found_count",
                "chapters_converted_successfully",
                "chapters_remaining",
                "cbz_chapters_failed",
                "backup_export_skipped_hint",
                "backup_export_manga_count",
                "backup_export_chapter_count",
                "at_least_n_characters",
            )

        val EXPECTED_STRING_KEYS: Set<String> = setOf("backup_export_summary_format")
    }
}
