@file:Suppress("LongMethod", "MagicNumber", "TooManyFunctions")

package me.manga.kira.fixture

import kotlinx.coroutines.flow.first
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.manga.kira.core.storage.SharedPrefsHelper
import me.manga.kira.core.storage.StorageKeys
import me.manga.kira.data.local.dao.ChapterDao
import me.manga.kira.data.local.dao.ChapterDownloadDao
import me.manga.kira.data.local.dao.HistoryDao
import me.manga.kira.data.local.dao.LibraryDeo
import me.manga.kira.data.local.dao.MangaDao
import me.manga.kira.data.local.dao.NotificationDao
import me.manga.kira.data.local.dao.SourcesDao
import me.manga.kira.data.local.entity.ChapterDownloadEntity
import me.manga.kira.data.local.entity.ChapterNotification
import me.manga.kira.data.local.entity.HistoryItemD
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.data.local.entity.SourcesEntity
import me.manga.kira.domain.model.sources.SourceAccessState
import me.manga.kira.platform.cbz.CbzWriter
import me.manga.kira.platform.storage.DataStoreHelper
import me.manga.kira.platform.version.AppVersionProvider
import me.manga.kira.presentation.features.download.data.DownloadingState
import me.manga.kira.presentation.features.repo_settings.domain.SourceState
import me.manga.kira.presentation.features.repo_settings.domain.SourcesRepository
import me.manga.kira.presentation.features.settings.domain.SettingsRepository
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime

internal data class UiFixtureStorageDeps(
    val mangaDao: MangaDao,
    val libraryDeo: LibraryDeo,
    val chapterDao: ChapterDao,
    val chapterDownloadDao: ChapterDownloadDao,
    val historyDao: HistoryDao,
    val notificationDao: NotificationDao,
    val sourcesDao: SourcesDao,
)

internal data class UiFixtureServiceDeps(
    val assets: FixtureAssets,
    val cbzWriter: CbzWriter,
    val prefs: SharedPrefsHelper,
    val appVersionProvider: AppVersionProvider,
    val dataStore: DataStoreHelper,
    val settingsRepository: SettingsRepository,
    val sourcesRepository: SourcesRepository,
    val sourceAccessRepository: FixtureSourceAccessRepository,
)

/**
 * Deterministic offline seeder for Room (v17) + multiplatform preferences + sandboxed PNG/CBZ files.
 */
@OptIn(ExperimentalTime::class)
internal class UiFixtureSeeder(
    private val db: UiFixtureStorageDeps,
    private val services: UiFixtureServiceDeps,
) {
    private var currentProfile: String? = null

    suspend fun applyProfile(
        profile: String,
        theme: String?,
        locale: String?,
    ) {
        services.assets.ensureGenerated()
        applyThemeAndLocale(theme, locale)
        when (profile) {
            UiFixtureConfig.PROFILE_ONBOARDING -> seedOnboarding()
            UiFixtureConfig.PROFILE_LOCKED -> seedLocked()
            UiFixtureConfig.PROFILE_EMPTY -> seedEmpty()
            else -> seedFullCatalog(locale ?: UiFixtureRuntime.activeLocale)
        }
        currentProfile = profile
    }

    suspend fun applyRuntimeUpdate(
        profile: String?,
        theme: String?,
        locale: String?,
    ) {
        if (profile != null && profile != currentProfile) {
            applyProfile(profile = profile, theme = theme, locale = locale)
            return
        }
        applyThemeAndLocale(theme, locale)
        if (locale != null && currentProfile == UiFixtureConfig.PROFILE_FULL_CATALOG) {
            val activeApi =
                if (locale == UiFixtureConfig.LOCALE_AR) {
                    FixtureCatalogData.API_AR
                } else {
                    FixtureCatalogData.API_EN
                }
            services.sourcesRepository.updateActiveByApi(activeApi)
        }
    }

    suspend fun applyThemeAndLocale(
        theme: String?,
        locale: String?,
    ) {
        when (theme) {
            UiFixtureConfig.THEME_LIGHT -> {
                services.settingsRepository.setFollowSystem(false)
                services.settingsRepository.setDarkMode(false)
                services.settingsRepository.setPureBlack(false)
            }
            UiFixtureConfig.THEME_PURE_BLACK -> {
                services.settingsRepository.setFollowSystem(false)
                services.settingsRepository.setDarkMode(true)
                services.settingsRepository.setPureBlack(true)
            }
            UiFixtureConfig.THEME_DARK -> {
                services.settingsRepository.setFollowSystem(false)
                services.settingsRepository.setDarkMode(true)
                services.settingsRepository.setPureBlack(false)
            }
        }
        if (!locale.isNullOrBlank()) {
            UiFixtureRuntime.activeLocale = locale
            services.dataStore.setLanguage(locale)
        }
    }

    private suspend fun clearUserData() {
        db.notificationDao.deleteAllNotifications()
        db.historyDao.deleteAllHistory()
        val existingManga = db.mangaDao.getAllSavedMangaFlow().first()
        existingManga.forEach { manga ->
            db.libraryDeo.removeMangaWithChapters(manga.id)
        }
    }

    private suspend fun seedSources(enabled: Boolean) {
        val apis =
            listOf(
                FixtureCatalogData.API_EN,
                FixtureCatalogData.API_AR,
                FixtureCatalogData.API_MAINT,
            )
        db.sourcesDao.deleteOutsideCatalog(apis)
        val rows =
            listOf(
                SourcesEntity(
                    name = FixtureCatalogData.API_EN,
                    isEnabled = enabled,
                    priority = 1,
                    language = "(EN)",
                    siteState = SourceState.WORKING,
                    baseUrl = FixtureCatalogData.BASE_URL_EN,
                    baseVersion = 1,
                    imageBaseUrl = FixtureCatalogData.BASE_URL_EN,
                    imageUrlVersion = 1,
                ),
                SourcesEntity(
                    name = FixtureCatalogData.API_AR,
                    isEnabled = enabled,
                    priority = 2,
                    language = "(AR)",
                    siteState = SourceState.WORKING,
                    baseUrl = FixtureCatalogData.BASE_URL_AR,
                    baseVersion = 1,
                    imageBaseUrl = FixtureCatalogData.BASE_URL_AR,
                    imageUrlVersion = 1,
                ),
                SourcesEntity(
                    name = FixtureCatalogData.API_MAINT,
                    isEnabled = enabled,
                    priority = 3,
                    language = "(EN)",
                    siteState = SourceState.UNDER_MAINTENANCE,
                    baseUrl = FixtureCatalogData.BASE_URL_MAINT,
                    baseVersion = 1,
                    imageBaseUrl = FixtureCatalogData.BASE_URL_MAINT,
                    imageUrlVersion = 1,
                ),
            )
        rows.forEach { entity ->
            db.sourcesDao.insert(entity)
            db.sourcesDao.setEnabledByName(entity.name, enabled)
            db.sourcesDao.updateCatalogMetadata(
                api = entity.name,
                priority = entity.priority,
                language = entity.language,
                siteState = entity.siteState,
            )
        }
    }

    private suspend fun seedOnboarding() {
        clearUserData()
        seedSources(enabled = false)
        services.prefs.putBoolean(StorageKeys.FIRST_LAUNCH, true)
        services.prefs.putBoolean(StorageKeys.NOTIF_PERMISSION_ASKED, true)
        services.dataStore.setReadMinutes(0)
        services.sourceAccessRepository.setAccessState(SourceAccessState.LOCKED)
    }

    private suspend fun seedLocked() {
        clearUserData()
        seedSources(enabled = false)
        services.prefs.putBoolean(StorageKeys.FIRST_LAUNCH, false)
        services.prefs.putBoolean(StorageKeys.NOTIF_PERMISSION_ASKED, true)
        suppressWhatsNewRedirect()
        services.dataStore.setReadMinutes(0)
        services.sourceAccessRepository.setAccessState(SourceAccessState.LOCKED)
    }

    private suspend fun seedEmpty() {
        clearUserData()
        seedSources(enabled = true)
        services.prefs.putBoolean(StorageKeys.FIRST_LAUNCH, false)
        services.prefs.putBoolean(StorageKeys.NOTIF_PERMISSION_ASKED, true)
        suppressWhatsNewRedirect()
        services.dataStore.setReadMinutes(0)
        services.sourceAccessRepository.setAccessState(SourceAccessState.ACTIVATED)
        services.sourcesRepository.updateActiveByApi(FixtureCatalogData.API_EN)
    }

    private suspend fun seedFullCatalog(locale: String) {
        clearUserData()
        seedSources(enabled = true)
        services.prefs.putBoolean(StorageKeys.FIRST_LAUNCH, false)
        services.prefs.putBoolean(StorageKeys.NOTIF_PERMISSION_ASKED, true)
        suppressWhatsNewRedirect()
        services.dataStore.setUseCbzFormat(true)
        services.dataStore.setReadMinutes(SEEDED_READ_MINUTES)
        services.sourceAccessRepository.setAccessState(SourceAccessState.ACTIVATED)
        val activeApi =
            if (locale == UiFixtureConfig.LOCALE_AR) {
                FixtureCatalogData.API_AR
            } else {
                FixtureCatalogData.API_EN
            }
        services.sourcesRepository.updateActiveByApi(activeApi)

        val generated = services.assets.ensureGenerated()
        val works = FixtureCatalogData.fixtureWorks(generated.coverUrls)
        val now = Clock.System.now()
        val nowMs = now.toEpochMilliseconds()
        val tz = TimeZone.currentSystemDefault()

        val insertedRecords = insertMangaAndChapters(works, nowMs)
        seedDownloads(insertedRecords)
        seedHistory(insertedRecords, now, tz)
        seedNotifications(insertedRecords, now, tz)
    }

    private suspend fun insertMangaAndChapters(
        works: List<FixtureCatalogData.FixtureWork>,
        nowMs: Long,
    ): List<SeededMangaRecord> {
        val records = mutableListOf<SeededMangaRecord>()
        works.forEachIndexed { workIndex, work ->
            val savedTs = nowMs - (workIndex + 1L) * ONE_DAY_MS
            val mangaId =
                db.libraryDeo.insertManga(
                    SavedMangaEntity(
                        api = work.api,
                        language = work.language,
                        url = work.url,
                        imageUrl = work.coverUrl,
                        title = work.title,
                        description = work.description,
                        author = work.author,
                        status = work.status,
                        rating = work.rating.toString(),
                        genres = work.genres,
                        savedTimestamp = savedTs,
                        lastOpenTimestamp = nowMs - workIndex * 3_600_000L,
                        isLiked = work.isLiked,
                        isWatchingNow = work.isWatchingNow,
                    ),
                )
            val chapterEntities =
                work.chapters.map { ch ->
                    SavedChapterEntity(
                        mangaId = mangaId,
                        name = ch.name,
                        number = ch.number,
                        url = ch.url,
                        date = ch.date,
                        isDownloaded = ch.isCbzDownload || ch.isLooseDownload,
                        isBookmarked = ch.isBookmarked,
                        isRead = ch.isRead,
                        isNew = ch.isNew,
                        lastReadPage = if (ch.isRead) 2 else 0,
                        lastReadDate = if (ch.isRead) nowMs - ONE_DAY_MS else 0L,
                        fetchedAt = if (ch.isNew) nowMs else 0L,
                    )
                }
            val chapterIds = db.chapterDao.insertChapters(chapterEntities)
            val chapterRecords =
                work.chapters.zip(chapterIds).map { (chapterSpec, chapterId) ->
                    var downloadSize = 0L
                    if (chapterSpec.isCbzDownload) {
                        val cbzAsset =
                            services.assets.writeCbzChapter(
                                cbzWriter = services.cbzWriter,
                                mangaId = mangaId,
                                chapterId = chapterId,
                            )
                        db.chapterDao.updateChapterLocalPaths(chapterId, cbzAsset.localPaths)
                        downloadSize = cbzAsset.sizeBytes
                    } else if (chapterSpec.isLooseDownload) {
                        val looseAsset = services.assets.writeLoosePngChapter(mangaId, chapterId)
                        db.chapterDao.updateChapterLocalPaths(chapterId, looseAsset.localPaths)
                        downloadSize = looseAsset.sizeBytes
                    }
                    SeededChapterRecord(
                        chapterId = chapterId,
                        spec = chapterSpec,
                        sizeBytes = downloadSize,
                    )
                }
            records += SeededMangaRecord(mangaId = mangaId, work = work, chapters = chapterRecords)
        }
        return records
    }

    private suspend fun seedDownloads(records: List<SeededMangaRecord>) {
        val primary = records[0]
        val secondary = records[1]
        val arabic = records[3]
        val cbzChapter = primary.chapters.first { it.spec.isCbzDownload }
        val newestEn = primary.chapters.first { it.spec.number == "4" }
        val secondEn = secondary.chapters.first()
        val arabicCh = arabic.chapters.first()
        val downloads =
            listOf(
                ChapterDownloadEntity(
                    number = cbzChapter.spec.number,
                    chapterId = cbzChapter.chapterId,
                    mangaId = primary.mangaId,
                    api = primary.work.api,
                    mangaTitle = primary.work.title,
                    url = cbzChapter.spec.url,
                    state = DownloadingState.SUCCESS,
                    progress = 100,
                    errorMsg = null,
                    sizeBytes = cbzChapter.sizeBytes,
                ),
                ChapterDownloadEntity(
                    number = newestEn.spec.number,
                    chapterId = newestEn.chapterId,
                    mangaId = primary.mangaId,
                    api = primary.work.api,
                    mangaTitle = primary.work.title,
                    url = newestEn.spec.url,
                    state = DownloadingState.RUNNING,
                    progress = 64,
                    errorMsg = null,
                    sizeBytes = 0L,
                ),
                ChapterDownloadEntity(
                    number = secondEn.spec.number,
                    chapterId = secondEn.chapterId,
                    mangaId = secondary.mangaId,
                    api = secondary.work.api,
                    mangaTitle = secondary.work.title,
                    url = secondEn.spec.url,
                    state = DownloadingState.QUEUED,
                    progress = 0,
                    errorMsg = null,
                    sizeBytes = 0L,
                ),
                ChapterDownloadEntity(
                    number = arabicCh.spec.number,
                    chapterId = arabicCh.chapterId,
                    mangaId = arabic.mangaId,
                    api = arabic.work.api,
                    mangaTitle = arabic.work.title,
                    url = arabicCh.spec.url,
                    state = DownloadingState.FAILED,
                    progress = 25,
                    errorMsg = "Simulated offline timeout",
                    sizeBytes = 0L,
                ),
            )
        db.chapterDownloadDao.insertAll(downloads)
    }

    private suspend fun seedHistory(
        records: List<SeededMangaRecord>,
        now: kotlin.time.Instant,
        tz: TimeZone,
    ) {
        val entries =
            listOf(
                Triple(records[0], records[0].chapters[2], now.minus(10.minutes)),
                Triple(records[3], records[3].chapters[0], now.minus(1.days)),
                Triple(records[1], records[1].chapters[1], now.minus(3.days)),
                Triple(records[2], records[2].chapters[0], now.minus(14.days)),
            )
        entries.forEach { (mangaRec, chRec, instant) ->
            db.historyDao.insertHistory(
                HistoryItemD(
                    api = mangaRec.work.api,
                    language = mangaRec.work.language,
                    mangaId = mangaRec.mangaId,
                    mangaUrl = mangaRec.work.url,
                    mangaTitle = mangaRec.work.title,
                    mangaImageUrl = mangaRec.work.coverUrl,
                    chapterUrl = chRec.spec.url,
                    chapterTitle = chRec.spec.number,
                    isDownloaded = chRec.spec.isCbzDownload || chRec.spec.isLooseDownload,
                    lastReadDate = instant.toLocalDateTime(tz),
                    lastReadPage = 2,
                    totalPages = 3,
                ),
            )
        }
    }

    private suspend fun seedNotifications(
        records: List<SeededMangaRecord>,
        now: kotlin.time.Instant,
        tz: TimeZone,
    ) {
        val today = now.toLocalDateTime(tz).date
        val yesterday = now.minus(1.days).toLocalDateTime(tz).date
        val twoDaysAgo = now.minus(2.days).toLocalDateTime(tz).date
        val items =
            listOf(
                buildNotification(records[0], records[0].chapters[0], today, isRead = false),
                buildNotification(records[3], records[3].chapters[0], today, isRead = false),
                buildNotification(records[1], records[1].chapters[0], yesterday, isRead = false),
                buildNotification(records[0], records[0].chapters[1], yesterday, isRead = true),
                buildNotification(records[4], records[4].chapters[0], twoDaysAgo, isRead = true),
            )
        db.notificationDao.insertNotificationsList(items)
    }

    private fun buildNotification(
        mangaRec: SeededMangaRecord,
        chRec: SeededChapterRecord,
        date: kotlinx.datetime.LocalDate,
        isRead: Boolean,
    ): ChapterNotification =
        ChapterNotification(
            api = mangaRec.work.api,
            language = mangaRec.work.language,
            mangaId = mangaRec.mangaId,
            mangaTitle = mangaRec.work.title,
            mangaImageUrl = mangaRec.work.coverUrl,
            mangaUrl = mangaRec.work.url,
            chapterId = chRec.chapterId,
            chapterNumber = chRec.spec.number,
            chapterUrl = chRec.spec.url,
            notificationDate = date,
            isRead = isRead,
            isDownloaded = chRec.spec.isCbzDownload || chRec.spec.isLooseDownload,
        )

    private data class SeededMangaRecord(
        val mangaId: Long,
        val work: FixtureCatalogData.FixtureWork,
        val chapters: List<SeededChapterRecord>,
    )

    private data class SeededChapterRecord(
        val chapterId: Long,
        val spec: FixtureCatalogData.FixtureChapter,
        val sizeBytes: Long,
    )

    private fun suppressWhatsNewRedirect() {
        services.prefs.putString(
            WHATS_NEW_LAST_SHOWN_VERSION_KEY,
            services.appVersionProvider.versionName,
        )
    }

    private companion object {
        const val ONE_DAY_MS = 86_400_000L
        const val SEEDED_READ_MINUTES = 145
        const val WHATS_NEW_LAST_SHOWN_VERSION_KEY = "whats_new_last_shown_version_name"
    }
}
