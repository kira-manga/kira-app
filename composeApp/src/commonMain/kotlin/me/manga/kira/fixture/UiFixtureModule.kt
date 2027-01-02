package me.manga.kira.fixture

import kotlinx.coroutines.runBlocking
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.download.selection.DownloadCatalogAdmission
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.domain.model.sources.SourceAccessState
import me.manga.kira.domain.repository.CustomSourceRepoRepository
import me.manga.kira.domain.repository.SourceAccessRepository
import me.manga.kira.domain.repository.WhatsNewRepository
import me.manga.kira.platform.download.DownloadOperationExclusion
import me.manga.kira.sources.contracts.ActiveSourceCatalogProvider
import me.manga.kira.sources.contracts.SourceCatalogDiagnosticsProvider
import me.manga.kira.sources.contracts.SourceRegistry
import me.manga.kira.sources.contracts.SourceUpdateManager
import org.koin.core.Koin
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * Debug-only Koin override module loaded ONLY when a debug host explicitly passes UI-test
 * fixture launch arguments. Never included in `allReworkModules()` or `allSharedModules()`.
 */
internal fun uiFixtureModule(config: UiFixtureConfig): Module =
    module {
        single { FixtureAssets(get()) }
        single { FixtureSourceUpdateManager() }
        single<SourceUpdateManager> { get<FixtureSourceUpdateManager>() }
        single<ActiveSourceCatalogProvider> { get<FixtureSourceUpdateManager>() }
        single<SourceCatalogDiagnosticsProvider> { get<FixtureSourceUpdateManager>() }
        single<SourceIdentityProvider> { FixtureSourceIdentityProvider() }
        single<SourceRegistry> { FixtureSourceRegistry(get()) }
        single<DownloadCatalogAdmission> { FixtureDownloadCatalogAdmission(get()) }
        single { FixtureCustomSourceRepoRepository() }
        single<CustomSourceRepoRepository> { get<FixtureCustomSourceRepoRepository>() }
        single<WhatsNewRepository> { FixtureWhatsNewRepository(get(), get()) }
        single {
            val initialAccess =
                when (config.profile) {
                    UiFixtureConfig.PROFILE_ONBOARDING,
                    UiFixtureConfig.PROFILE_LOCKED,
                    -> SourceAccessState.LOCKED
                    else -> SourceAccessState.ACTIVATED
                }
            FixtureSourceAccessRepository(get(), initialAccess)
        }
        single<SourceAccessRepository> { get<FixtureSourceAccessRepository>() }
        single {
            UiFixtureSeeder(
                db =
                    UiFixtureStorageDeps(
                        mangaDao = get(),
                        libraryDeo = get(),
                        chapterDao = get(),
                        chapterDownloadDao = get(),
                        historyDao = get(),
                        notificationDao = get(),
                        sourcesDao = get(),
                    ),
                services =
                    UiFixtureServiceDeps(
                        assets = get(),
                        cbzWriter = get(),
                        prefs = get(),
                        appVersionProvider = get(),
                        dataStore = get(),
                        settingsRepository = get(),
                        sourcesRepository = get(),
                        sourceAccessRepository = get(),
                    ),
            )
        }
    }

private class FixtureDownloadCatalogAdmission(
    private val operations: DownloadOperationExclusion,
) : DownloadCatalogAdmission {
    override suspend fun prepareLocal(): AppResult<Unit> = AppResult.Success(Unit)

    override suspend fun <T> withAdmittedOperation(block: suspend (DownloadOperationExclusion.Operation) -> T): T =
        operations.withOperation(block)
}

/**
 * Installs [uiFixtureModule] into the running Koin container and synchronously seeds Room + prefs
 * before the first Compose frame renders.
 */
object UiFixtureBootstrap {
    fun installAndSeed(
        config: UiFixtureConfig,
        koin: Koin,
        loadModule: (Module) -> Unit,
    ) {
        if (!UiFixtureRuntime.isActive) {
            UiFixtureRuntime.activate(config)
            loadModule(uiFixtureModule(config))
        }
        runBlocking {
            koin.get<UiFixtureSeeder>().applyProfile(
                profile = config.profile,
                theme = config.theme,
                locale = config.locale,
            )
        }
        if (config.initialRoute.isNotBlank()) {
            UiFixtureRuntime.submitCommand(
                route = config.initialRoute,
                explicitSeq = 0L,
            )
        }
    }
}
