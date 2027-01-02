package me.manga.kira.di

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import me.manga.kira.core.logging.KermitLoggerAdapter
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.local.dao.ExternalSourceRepoDao
import me.manga.kira.data.local.dao.SourceCatalogDao
import me.manga.kira.data.local.dao.SourcesDao
import me.manga.kira.data.remote.ktor.createHttpClient
import me.manga.kira.data.remote.ktor.createSensitiveHttpClient
import me.manga.kira.data.sources.CustomSourceRepoRepositoryImpl
import me.manga.kira.data.sources.ExternalRepoCatalogOperations
import me.manga.kira.data.sources.KtorExternalRepoFetcher
import me.manga.kira.data.sources.RoomExternalRepoStore
import me.manga.kira.domain.repository.CustomSourceRepoRepository
import me.manga.kira.domain.repository.SourceAccessRepository
import me.manga.kira.platform.storage.DataStoreHelper
import me.manga.kira.presentation.features.download.domain.clean.ChapterPageProvider
import me.manga.kira.sources.config.CompositeSourceCatalogProvider
import me.manga.kira.sources.config.ExternalRepoCatalogManager
import me.manga.kira.sources.config.IncrementalSourceCatalogManager
import me.manga.kira.sources.config.SourceCatalogRefreshScheduler
import me.manga.kira.sources.contracts.ActiveSourceCatalogProvider
import me.manga.kira.sources.contracts.CloudflareChallengeSignal
import me.manga.kira.sources.contracts.ExternalRepoFetcher
import me.manga.kira.sources.contracts.ExternalRepoRecord
import me.manga.kira.sources.contracts.ExternalRepoStore
import me.manga.kira.sources.contracts.ExternalSourceValidator
import me.manga.kira.sources.contracts.HeaderStore
import me.manga.kira.sources.contracts.HttpExecutor
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.RemoteSourceCatalog
import me.manga.kira.sources.contracts.SensitiveHttpExecutor
import me.manga.kira.sources.contracts.SourceBaseUrlProvider
import me.manga.kira.sources.contracts.SourceCatalogDiagnosticsProvider
import me.manga.kira.sources.contracts.SourceCatalogSignatureVerifier
import me.manga.kira.sources.contracts.SourceCatalogStore
import me.manga.kira.sources.contracts.SourceConfigValidator
import me.manga.kira.sources.contracts.SourceRegistry
import me.manga.kira.sources.contracts.SourceSessionCryptography
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.StrategyRegistry
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.engine.DefaultSourceConfigValidator
import me.manga.kira.sources.engine.DefaultStrategyRegistry
import me.manga.kira.sources.engine.ExternalSourceConfigValidator
import me.manga.kira.sources.engine.GenericSourceClient
import me.manga.kira.sources.runtime.CONFIG_BACKED_SOURCES_JSON
import me.manga.kira.sources.runtime.ConfigHostTrust
import me.manga.kira.sources.runtime.CryptographySourceSessionCryptography
import me.manga.kira.sources.runtime.DataStoreHeaderStore
import me.manga.kira.sources.runtime.DbSourceBaseUrlProvider
import me.manga.kira.sources.runtime.DefaultSourceRegistry
import me.manga.kira.sources.runtime.Ed25519ConfigSignatureVerifier
import me.manga.kira.sources.runtime.KtorHttpExecutor
import me.manga.kira.sources.runtime.KtorRemoteSourceCatalog
import me.manga.kira.sources.runtime.KtorSensitiveHttpExecutor
import me.manga.kira.sources.runtime.RegistryChapterPageProvider
import me.manga.kira.sources.runtime.RoomSourceCatalogStore
import me.manga.kira.sources.runtime.SourceRemoteConfiguration
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.koin.dsl.onClose

internal val sourceCatalogHttpClientQualifier = named("source-catalog-http")
internal val genericSourceHttpClientQualifier = named("generic-source-http")
internal val sensitiveSourceHttpClientQualifier = named("sensitive-source-http")
internal val externalRepoHttpClientQualifier = named("external-repo-http")

/**
 * Assembles the generic-sources subsystem at the composition root and binds the
 * [SourceRegistry]/[SourceUpdateManager]/[ActiveSourceCatalogProvider] facades the rest of the app
 * consumes.
 *
 * Combines the signed official Kira catalog ([IncrementalSourceCatalogManager]) with zero or more
 * user-installed external `kira-source-engine` JSON repositories ([ExternalRepoCatalogManager])
 * via [CompositeSourceCatalogProvider], enforcing strict transport, validation, host-trust, and
 * credential isolation for every `ext:*` source.
 */
val sourcesGenericModule =
    module {

        // Engine governance + validation (pure, from :sources:engine).
        single<StrategyRegistry> { DefaultStrategyRegistry() }
        single<SourceConfigValidator> { DefaultSourceConfigValidator(get()) }
        single<ExternalSourceValidator> { ExternalSourceConfigValidator(get()) }

        // Ports (composition-root implementations of :sources:contracts interfaces).
        single<HttpExecutor> { KtorHttpExecutor(get<HttpClient>(genericSourceHttpClientQualifier)) }
        single<HeaderStore> { DataStoreHeaderStore(get<DataStoreHelper>()) }
        single<SourceCatalogStore> {
            RoomSourceCatalogStore(
                catalogDao = get<SourceCatalogDao>(),
                commits = get(),
                bundledJson = CONFIG_BACKED_SOURCES_JSON,
            )
        }
        single { SourceRemoteConfiguration.fromGenerated() }
        single<SourceCatalogSignatureVerifier> {
            Ed25519ConfigSignatureVerifier(get<SourceRemoteConfiguration>().pinnedPublicKeys)
        }
        single<HttpClient>(sourceCatalogHttpClientQualifier) {
            createHttpClient(cacheResponses = false)
        } onClose { it?.close() }
        single<HttpClient>(genericSourceHttpClientQualifier) {
            createHttpClient(cacheResponses = false, followRedirects = false)
        } onClose { it?.close() }
        single<HttpClient>(sensitiveSourceHttpClientQualifier) {
            createSensitiveHttpClient()
        } onClose { it?.close() }
        single<HttpClient>(externalRepoHttpClientQualifier) {
            createHttpClient(cacheResponses = false, followRedirects = false)
        } onClose { it?.close() }
        single<SensitiveHttpExecutor> {
            KtorSensitiveHttpExecutor(get<HttpClient>(sensitiveSourceHttpClientQualifier))
        }
        single<SourceSessionCryptography> { CryptographySourceSessionCryptography() }
        single<RemoteSourceCatalog> {
            KtorRemoteSourceCatalog(get<HttpClient>(sourceCatalogHttpClientQualifier), get())
        }
        // Isolated external JSON repository store, fetcher, and lifecycle manager.
        single<ExternalRepoStore> { RoomExternalRepoStore(get<ExternalSourceRepoDao>()) }
        single<ExternalRepoFetcher> {
            KtorExternalRepoFetcher(get<HttpClient>(externalRepoHttpClientQualifier))
        }
        single {
            ExternalRepoCatalogManager(
                store = get(),
                fetcher = get(),
                externalValidator = get(),
            )
        }
        single<ExternalRepoCatalogOperations> {
            ExternalRepoCatalogManagerOperationsAdapter(get())
        }
        single<CustomSourceRepoRepository> {
            CustomSourceRepoRepositoryImpl(
                catalog = get(),
                sourcesDao = get(),
                dataStoreHelper = get(),
            )
        }
        // Live base URL from the active catalog projection, while preserving a user's explicitly
        // configured mirror according to the descriptor's previous-host policy.
        single<SourceBaseUrlProvider> { DbSourceBaseUrlProvider(get<SourcesDao>()) }
        single<CloudflareChallengeSignal> {
            val logger = KermitLoggerAdapter()
            CloudflareChallengeSignal { api, _ ->
                logger.w(
                    "SourceCatalog",
                    "$api reported an upstream challenge; no alternate source implementation is allowed",
                )
            }
        }

        // Official signed config lifecycle.
        single {
            val logger = KermitLoggerAdapter()
            IncrementalSourceCatalogManager(
                store = get(),
                verifier = get(),
                validator = get(),
                remote = get(),
                onRejected = { reason ->
                    logger.e(
                        "SourceConfig",
                        "source catalog candidate rejected; the complete previous catalog stays active: $reason",
                    )
                },
            )
        }
        single<SourceUpdateManager> { get<IncrementalSourceCatalogManager>() }
        single<SourceCatalogDiagnosticsProvider> { get<IncrementalSourceCatalogManager>() }
        single { SourceCatalogRefreshScheduler(get()) }

        // Composite catalog combining optional Default Kira official catalog + external JSON repos.
        single<ActiveSourceCatalogProvider> {
            val access = get<SourceAccessRepository>()
            CompositeSourceCatalogProvider(
                officialDocument = get<SourceUpdateManager>().acceptedDocument,
                externalSources = get<ExternalRepoCatalogManager>().activeExternalSources,
                defaultCatalogEnabled = access.defaultCatalogEnabled,
                isDefaultCatalogEnabled = access::isDefaultCatalogEnabled,
                scope = get<CoroutineScope>(),
            )
        }

        // Host trust reads the composite catalog with strict official-vs-external host isolation.
        single { ConfigHostTrust(catalogProvider = get()) }
        single<SourceHostTrust> { get<ConfigHostTrust>() }

        // The registry: generic-ONLY for every WORKING engine="generic" stanza in the active
        // composite document. External `ext:*` sources NEVER receive sensitiveHttp or
        // sessionCryptography privileges.
        single<SourceRegistry> {
            val httpExecutor = get<HttpExecutor>()
            val headerStore = get<HeaderStore>()
            val cloudflare = get<CloudflareChallengeSignal>()
            val baseUrlProvider = get<SourceBaseUrlProvider>()
            val sensitiveHttp = get<SensitiveHttpExecutor>()
            val sessionCryptography = get<SourceSessionCryptography>()
            DefaultSourceRegistry(
                catalogProvider = get(),
                genericClientFactory = { config ->
                    val isExternal = OpenSourceNamespace.isExternalApi(config.api)
                    GenericSourceClient(
                        config = config,
                        http = httpExecutor,
                        headerStore = headerStore,
                        cloudflare = cloudflare,
                        baseUrlProvider = baseUrlProvider,
                        sensitiveHttp = if (isExternal) null else sensitiveHttp,
                        sessionCryptography = if (isExternal) null else sessionCryptography,
                    )
                },
            )
        }

        // Download engines' routing seam (generic-ONLY, fails closed when absent).
        single<ChapterPageProvider> { RegistryChapterPageProvider(sourceRegistry = get()) }
    }

private class ExternalRepoCatalogManagerOperationsAdapter(
    private val manager: ExternalRepoCatalogManager,
) : ExternalRepoCatalogOperations {
    override val repos: StateFlow<List<ExternalRepoRecord>> = manager.repos

    override suspend fun addRepo(rawUrl: String): AppResult<ExternalRepoRecord> = manager.addRepo(rawUrl)

    override suspend fun refreshRepo(repoId: String): AppResult<ExternalRepoRecord> = manager.refreshRepo(repoId)

    override suspend fun refreshAllRepos(): AppResult<Unit> = manager.refreshAllRepos()

    override suspend fun setRepoEnabled(
        repoId: String,
        enabled: Boolean,
    ): AppResult<Unit> = manager.setRepoEnabled(repoId, enabled)

    override suspend fun removeRepo(repoId: String): AppResult<Unit> = manager.removeRepo(repoId)

    override fun activeSourceConfigsForRepo(repoId: String): List<SourceConfig> =
        manager.activeExternalSources.value
            .filter { it.repoId == repoId }
            .map { it.config }
}
