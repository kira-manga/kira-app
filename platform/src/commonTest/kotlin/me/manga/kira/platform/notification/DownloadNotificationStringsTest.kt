@file:Suppress("MagicNumber")

package me.manga.kira.platform.notification

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class DownloadNotificationStringsTest {
    @Test
    fun shippingLocalesResolveLocalizedNotificationCopy() {
        val arabic = LocalizedDownloadNotificationCatalog.forLocaleTag("ar-EG")
        assertEquals("3/12 صفحة", arabic.progressBody(3, 12))
        assertEquals("اكتمل التنزيل", arabic.completeBody())
        assertEquals("فشل التنزيل", arabic.failedBody())
        assertNotEquals(DownloadNotificationStrings.English.finalizingBody(), arabic.finalizingBody())
        assertNotEquals(DownloadNotificationStrings.English.finalizeDeferredBody(), arabic.finalizeDeferredBody())

        listOf(
            "de-DE",
            "es-ES",
            "fr-FR",
            "id-ID",
            "in-ID",
            "it-IT",
            "ja-JP",
            "pt-BR",
            "ru-RU",
            "tr-TR",
        ).forEach { tag ->
            val strings = LocalizedDownloadNotificationCatalog.forLocaleTag(tag)
            assertNotEquals(DownloadNotificationStrings.English.completeBody(), strings.completeBody(), tag)
            assertNotEquals(DownloadNotificationStrings.English.failedBody(), strings.failedBody(), tag)
            assertNotEquals(DownloadNotificationStrings.English.finalizingBody(), strings.finalizingBody(), tag)
            assertNotEquals(
                DownloadNotificationStrings.English.finalizeDeferredBody(),
                strings.finalizeDeferredBody(),
                tag,
            )
        }
    }

    @Test
    fun unknownLocaleFallsBackToEnglish() {
        val fallback = LocalizedDownloadNotificationCatalog.forLocaleTag("zz-ZZ")
        assertEquals("Download complete", fallback.completeBody())
        assertEquals("Manga - Ch 5", fallback.chapterTitle("Manga", "5"))
    }
}
