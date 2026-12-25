package me.manga.kira.platform.notification

/**
 * Localized copy contract for download-progress notifications across platforms that construct
 * system notification text outside Compose (currently iOS `UNUserNotificationCenter`).
 */
interface DownloadNotificationStrings {
    fun progressBody(
        current: Int,
        total: Int,
    ): String

    fun finalizingBody(): String

    fun finalizeDeferredBody(): String

    fun completeBody(): String

    fun failedBody(): String

    fun fallbackTitle(): String

    fun chapterTitle(
        mangaTitle: String,
        chapterNumber: String,
    ): String

    fun continuedTaskTitle(): String

    fun continuedTaskSubtitle(): String

    object English : DownloadNotificationStrings {
        override fun progressBody(
            current: Int,
            total: Int,
        ): String = "$current/$total pages"

        override fun finalizingBody(): String = "Finalizing chapter…"

        override fun finalizeDeferredBody(): String =
            "Chapter ready — compression paused (Low Power Mode)"

        override fun completeBody(): String = "Download complete"

        override fun failedBody(): String = "Download failed"

        override fun fallbackTitle(): String = "Download"

        override fun chapterTitle(
            mangaTitle: String,
            chapterNumber: String,
        ): String = "$mangaTitle - Ch $chapterNumber"

        override fun continuedTaskTitle(): String = "Downloading chapters"

        override fun continuedTaskSubtitle(): String = "Kira is finishing your downloads"
    }
}

@Suppress("LongParameterList")
internal data class DownloadNotificationCopy(
    val pagesSuffix: String,
    val finalizing: String,
    val finalizeDeferred: String,
    val complete: String,
    val failed: String,
    val fallbackTitle: String,
    val chapterAbbrev: String,
    val continuedTitle: String,
    val continuedSubtitle: String,
) : DownloadNotificationStrings {
    override fun progressBody(
        current: Int,
        total: Int,
    ): String = "$current/$total $pagesSuffix"

    override fun finalizingBody(): String = finalizing

    override fun finalizeDeferredBody(): String = finalizeDeferred

    override fun completeBody(): String = complete

    override fun failedBody(): String = failed

    override fun fallbackTitle(): String = fallbackTitle

    override fun chapterTitle(
        mangaTitle: String,
        chapterNumber: String,
    ): String = "$mangaTitle - $chapterAbbrev $chapterNumber"

    override fun continuedTaskTitle(): String = continuedTitle

    override fun continuedTaskSubtitle(): String = continuedSubtitle
}

/**
 * Bundled translations for every shipping Kira locale so iOS background download notifications
 * localize cleanly without relying on Xcode `.lproj` string-table compilation.
 */
object LocalizedDownloadNotificationCatalog {
    private val indonesian =
        DownloadNotificationCopy(
            pagesSuffix = "halaman",
            finalizing = "Menyelesaikan bab…",
            finalizeDeferred = "Bab siap — kompresi dijeda (Mode Daya Rendah)",
            complete = "Unduhan selesai",
            failed = "Unduhan gagal",
            fallbackTitle = "Unduhan",
            chapterAbbrev = "Bab",
            continuedTitle = "Mengunduh bab",
            continuedSubtitle = "Kira sedang menyelesaikan unduhan Anda",
        )

    private val byLanguage: Map<String, DownloadNotificationStrings> =
        mapOf(
            "en" to DownloadNotificationStrings.English,
            "ar" to
                DownloadNotificationCopy(
                    pagesSuffix = "صفحة",
                    finalizing = "جارٍ إنهاء الفصل…",
                    finalizeDeferred =
                        "الفصل جاهز — تم إيقاف الضغط مؤقتاً (وضع الطاقة المنخفضة)",
                    complete = "اكتمل التنزيل",
                    failed = "فشل التنزيل",
                    fallbackTitle = "تنزيل",
                    chapterAbbrev = "فصل",
                    continuedTitle = "جارٍ تنزيل الفصول",
                    continuedSubtitle = "كيرا يُكمل تنزيلاتك",
                ),
            "de" to
                DownloadNotificationCopy(
                    pagesSuffix = "Seiten",
                    finalizing = "Kapitel wird abgeschlossen…",
                    finalizeDeferred = "Kapitel bereit — Komprimierung pausiert (Stromsparmodus)",
                    complete = "Download abgeschlossen",
                    failed = "Download fehlgeschlagen",
                    fallbackTitle = "Download",
                    chapterAbbrev = "Kap.",
                    continuedTitle = "Kapitel werden heruntergeladen",
                    continuedSubtitle = "Kira schließt deine Downloads ab",
                ),
            "es" to
                DownloadNotificationCopy(
                    pagesSuffix = "páginas",
                    finalizing = "Finalizando capítulo…",
                    finalizeDeferred = "Capítulo listo — compresión en pausa (Modo de bajo consumo)",
                    complete = "Descarga completada",
                    failed = "Error en la descarga",
                    fallbackTitle = "Descarga",
                    chapterAbbrev = "Cap.",
                    continuedTitle = "Descargando capítulos",
                    continuedSubtitle = "Kira está terminando tus descargas",
                ),
            "fr" to
                DownloadNotificationCopy(
                    pagesSuffix = "pages",
                    finalizing = "Finalisation du chapitre…",
                    finalizeDeferred = "Chapitre prêt — compression en pause (Mode économie d'énergie)",
                    complete = "Téléchargement terminé",
                    failed = "Échec du téléchargement",
                    fallbackTitle = "Téléchargement",
                    chapterAbbrev = "Ch.",
                    continuedTitle = "Téléchargement des chapitres",
                    continuedSubtitle = "Kira termine vos téléchargements",
                ),
            "id" to indonesian,
            "in" to indonesian,
            "it" to
                DownloadNotificationCopy(
                    pagesSuffix = "pagine",
                    finalizing = "Finalizzazione del capitolo…",
                    finalizeDeferred = "Capitolo pronto — compressione in pausa (Risparmio energetico)",
                    complete = "Download completato",
                    failed = "Download non riuscito",
                    fallbackTitle = "Download",
                    chapterAbbrev = "Cap.",
                    continuedTitle = "Download dei capitoli",
                    continuedSubtitle = "Kira sta completando i tuoi download",
                ),
            "ja" to
                DownloadNotificationCopy(
                    pagesSuffix = "ページ",
                    finalizing = "チャプターを仕上げています…",
                    finalizeDeferred =
                        "チャプターの準備完了 — 圧縮を一時停止中（低電力モード）",
                    complete = "ダウンロード完了",
                    failed = "ダウンロード失敗",
                    fallbackTitle = "ダウンロード",
                    chapterAbbrev = "第",
                    continuedTitle = "チャプターをダウンロード中",
                    continuedSubtitle = "Kiraがダウンロードを完了しています",
                ),
            "pt" to
                DownloadNotificationCopy(
                    pagesSuffix = "páginas",
                    finalizing = "Finalizando capítulo…",
                    finalizeDeferred = "Capítulo pronto — compressão pausada (Modo Pouca Energia)",
                    complete = "Download concluído",
                    failed = "Falha no download",
                    fallbackTitle = "Download",
                    chapterAbbrev = "Cap.",
                    continuedTitle = "Baixando capítulos",
                    continuedSubtitle = "Kira está concluindo seus downloads",
                ),
            "ru" to
                DownloadNotificationCopy(
                    pagesSuffix = "стр.",
                    finalizing = "Завершение главы…",
                    finalizeDeferred =
                        "Глава готова — сжатие приостановлено (режим энергосбережения)",
                    complete = "Загрузка завершена",
                    failed = "Ошибка загрузки",
                    fallbackTitle = "Загрузка",
                    chapterAbbrev = "Гл.",
                    continuedTitle = "Загрузка глав",
                    continuedSubtitle = "Kira завершает ваши загрузки",
                ),
            "tr" to
                DownloadNotificationCopy(
                    pagesSuffix = "sayfa",
                    finalizing = "Bölüm tamamlanıyor…",
                    finalizeDeferred = "Bölüm hazır — sıkıştırma duraklatıldı (Düşük Güç Modu)",
                    complete = "İndirme tamamlandı",
                    failed = "İndirme başarısız",
                    fallbackTitle = "İndirme",
                    chapterAbbrev = "Böl.",
                    continuedTitle = "Bölümler indiriliyor",
                    continuedSubtitle = "Kira indirmelerinizi tamamlıyor",
                ),
        )

    fun forLocaleTag(localeTag: String?): DownloadNotificationStrings {
        val language =
            localeTag
                ?.trim()
                ?.replace('_', '-')
                ?.substringBefore('-')
                ?.lowercase()
                .orEmpty()
        return byLanguage[language] ?: DownloadNotificationStrings.English
    }
}
