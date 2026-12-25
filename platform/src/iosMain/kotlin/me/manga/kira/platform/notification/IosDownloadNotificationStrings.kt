package me.manga.kira.platform.notification

import platform.Foundation.NSLocale
import platform.Foundation.currentLocale
import platform.Foundation.localeIdentifier
import platform.Foundation.preferredLanguages

/**
 * Resolves localized download notification strings from the active iOS app language
 * (`NSLocale.preferredLanguages`, matching `LocalAppLocale`'s `AppleLanguages` override).
 */
class IosDownloadNotificationStrings(
    private val localeTagProvider: () -> String = {
        (NSLocale.preferredLanguages.firstOrNull() as? String)
            ?: NSLocale.currentLocale.localeIdentifier
    },
) : DownloadNotificationStrings {
    private fun active(): DownloadNotificationStrings =
        LocalizedDownloadNotificationCatalog.forLocaleTag(localeTagProvider())

    override fun progressBody(
        current: Int,
        total: Int,
    ): String = active().progressBody(current, total)

    override fun finalizingBody(): String = active().finalizingBody()

    override fun finalizeDeferredBody(): String = active().finalizeDeferredBody()

    override fun completeBody(): String = active().completeBody()

    override fun failedBody(): String = active().failedBody()

    override fun fallbackTitle(): String = active().fallbackTitle()

    override fun chapterTitle(
        mangaTitle: String,
        chapterNumber: String,
    ): String = active().chapterTitle(mangaTitle, chapterNumber)

    override fun continuedTaskTitle(): String = active().continuedTaskTitle()

    override fun continuedTaskSubtitle(): String = active().continuedTaskSubtitle()
}
