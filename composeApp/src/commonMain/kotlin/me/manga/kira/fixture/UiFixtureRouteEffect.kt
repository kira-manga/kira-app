package me.manga.kira.fixture

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.navigation.NavHostController
import me.manga.kira.domain.model.reader.ReadingMode
import me.manga.kira.navigation.Screen
import me.manga.kira.platform.storage.DataStoreHelper
import org.koin.compose.koinInject

/**
 * Debug-only route/profile/theme/locale command consumer mounted inside `MainScreen`.
 *
 * Completely inert (`if (!UiFixtureRuntime.isActive) return`) in production and ordinary debug
 * launches without UI-test fixture arguments.
 */
@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
internal fun UiFixtureRouteEffect(navController: NavHostController) {
    if (!UiFixtureRuntime.isActive) return
    val command by UiFixtureRuntime.pendingCommand.collectAsState()
    val seeder: UiFixtureSeeder = koinInject()
    val assets: FixtureAssets = koinInject()
    val dataStore: DataStoreHelper = koinInject()

    LaunchedEffect(command) {
        val pending = command ?: return@LaunchedEffect
        try {
            seeder.applyRuntimeUpdate(
                profile = pending.profile,
                theme = pending.theme,
                locale = pending.locale,
            )
            val route = pending.route
            if (!route.isNullOrBlank()) {
                navigateFixtureRoute(
                    route = route,
                    navController = navController,
                    assets = assets,
                    dataStore = dataStore,
                )
            }
        } finally {
            UiFixtureRuntime.consumeCommand(pending.seq)
        }
    }
}

private suspend fun navigateFixtureRoute(
    route: String,
    navController: NavHostController,
    assets: FixtureAssets,
    dataStore: DataStoreHelper,
) {
    val covers = assets.ensureGenerated().coverUrls
    val locale = UiFixtureRuntime.activeLocale
    val destination = resolveFixtureDestination(route, locale, covers, dataStore) ?: return
    runCatching {
        navController.navigate(destination) {
            popUpTo(navController.graph.id) {
                inclusive = true
            }
            launchSingleTop = false
        }
    }
}

@Suppress("CyclomaticComplexMethod")
private suspend fun resolveFixtureDestination(
    route: String,
    locale: String,
    covers: List<String>,
    dataStore: DataStoreHelper,
): Screen? =
    when (route) {
        UiFixtureConfig.ROUTE_WELCOME -> Screen.Welcome
        UiFixtureConfig.ROUTE_THEME_ONBOARDING -> Screen.Theme
        UiFixtureConfig.ROUTE_START_READING -> Screen.StartReading(onboarding = true)
        UiFixtureConfig.ROUTE_SOURCES_ONBOARDING -> Screen.Sources
        UiFixtureConfig.ROUTE_LIBRARY -> Screen.Library
        UiFixtureConfig.ROUTE_UPDATES -> Screen.Updates
        UiFixtureConfig.ROUTE_HOME -> Screen.Home
        UiFixtureConfig.ROUTE_HISTORY -> Screen.History
        UiFixtureConfig.ROUTE_SETTINGS -> Screen.Setting
        UiFixtureConfig.ROUTE_DETAILS -> buildDetailsScreen(FixtureCatalogData.primaryWorkForLocale(locale, covers))
        UiFixtureConfig.ROUTE_DETAILS_ADULT -> buildDetailsScreen(FixtureCatalogData.adultWork(covers))
        UiFixtureConfig.ROUTE_DETAILS_ERROR -> buildErrorDetailsScreen(covers)
        UiFixtureConfig.ROUTE_READER_WEBTOON -> {
            dataStore.setReadingMode(ReadingMode.WEBTOON.name)
            buildReaderScreen(FixtureCatalogData.primaryWorkForLocale(locale, covers))
        }
        UiFixtureConfig.ROUTE_READER_PAGED -> {
            val pagedMode =
                if (locale == UiFixtureConfig.LOCALE_AR) {
                    ReadingMode.RIGHT_TO_LEFT
                } else {
                    ReadingMode.LEFT_TO_RIGHT
                }
            dataStore.setReadingMode(pagedMode.name)
            buildReaderScreen(FixtureCatalogData.primaryWorkForLocale(locale, covers))
        }
        UiFixtureConfig.ROUTE_DOWNLOADS -> Screen.DownloadsRework
        UiFixtureConfig.ROUTE_STATISTICS -> Screen.StatisticsRework
        UiFixtureConfig.ROUTE_BACKUP -> Screen.BackupRework()
        UiFixtureConfig.ROUTE_THEME -> Screen.ThemeRework
        UiFixtureConfig.ROUTE_LANGUAGE -> Screen.LanguageRework
        UiFixtureConfig.ROUTE_ABOUT -> Screen.AboutRework
        UiFixtureConfig.ROUTE_WHATS_NEW -> Screen.WhatsNewRework
        UiFixtureConfig.ROUTE_REPO_SETTINGS -> Screen.RepoSettings(isFirstOpen = false)
        UiFixtureConfig.ROUTE_SOURCE_DIAGNOSTICS -> Screen.SourceCatalogDiagnostics
        UiFixtureConfig.ROUTE_COMPLAINT_UNAVAILABLE -> Screen.Complaint
        UiFixtureConfig.ROUTE_WEBVIEW ->
            Screen.WebView(
                url = UiFixtureRuntime.FIXTURE_WEBVIEW_URL,
                api = FixtureCatalogData.API_EN,
            )
        else -> null
    }

private fun buildDetailsScreen(work: FixtureCatalogData.FixtureWork): Screen.MangaDetailsRework =
    Screen.MangaDetailsRework(
        api = work.api,
        language = work.language,
        title = work.title,
        url = work.url,
        coverUrl = work.coverUrl,
        rating = work.rating,
        genres = work.genres,
    )

private fun buildErrorDetailsScreen(covers: List<String>): Screen.MangaDetailsRework {
    val probe = FixtureCatalogData.errorProbeManga(covers)
    return Screen.MangaDetailsRework(
        api = probe.api,
        language = probe.language,
        title = probe.title,
        url = probe.url,
        coverUrl = probe.coverUrl,
        rating = probe.rating,
        genres = probe.genres,
    )
}

private fun buildReaderScreen(work: FixtureCatalogData.FixtureWork): Screen.ChapterImagesRework {
    val chapter = work.chapters.firstOrNull { it.isCbzDownload } ?: work.chapters.first()
    return Screen.ChapterImagesRework(
        api = work.api,
        language = work.language,
        title = work.title,
        mangaUrl = work.url,
        coverUrl = work.coverUrl,
        chapterNumber = chapter.number,
        chapterName = chapter.name,
        chapterUrl = chapter.url,
    )
}
