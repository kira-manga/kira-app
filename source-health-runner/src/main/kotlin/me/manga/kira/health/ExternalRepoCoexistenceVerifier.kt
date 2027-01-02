package me.manga.kira.health

import androidx.room.Room
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import me.manga.kira.core.identity.CanonicalUrlNormalizer
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.identity.SourceCanonicalIdentity
import me.manga.kira.data.identity.SourceIdentityDescriptor
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.data.local.MangaDatabase
import me.manga.kira.data.local.ReaderProgressConstraints
import me.manga.kira.data.local.SourcesOriginConstraints
import me.manga.kira.data.local.entity.SourcesEntity
import me.manga.kira.data.sources.CustomSourceRepoRepositoryImpl
import me.manga.kira.data.sources.ExternalRepoCatalogOperations
import me.manga.kira.data.sources.KtorExternalRepoFetcher
import me.manga.kira.data.sources.RoomExternalRepoStore
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.identity.WorkLocator
import me.manga.kira.domain.model.library.FetchedWorkDetails
import me.manga.kira.presentation.features.repo_settings.domain.SourceState
import me.manga.kira.sources.config.CompositeSourceCatalogProvider
import me.manga.kira.sources.config.ExternalRepoCatalogManager
import me.manga.kira.sources.contracts.ExternalRepoFetcher
import me.manga.kira.sources.contracts.ExternalRepoRecord
import me.manga.kira.sources.contracts.HeaderStore
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import me.manga.kira.sources.engine.DefaultStrategyRegistry
import me.manga.kira.sources.engine.ExternalSourceConfigValidator
import me.manga.kira.sources.engine.GenericSourceClient
import me.manga.kira.sources.runtime.ConfigHostTrust
import me.manga.kira.sources.runtime.CryptographySourceSessionCryptography
import me.manga.kira.sources.runtime.DefaultSourceRegistry
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class ExternalRepoScenarioInputs(
    val externalRepoUrl: String,
    val singleSourceUrl: String = "",
    val apis: Set<String> = emptySet(),
    val uaProfile: UaProfile = UaProfile.OKHTTP_5_3_2,
    val fetcherOverride: ExternalRepoFetcher? = null,
    val transport: OkHttpSourceTransport = OkHttpSourceTransport(uaProfile = uaProfile),
    val imageVerifier: OkHttpImageVerifier = OkHttpImageVerifier(uaProfile = uaProfile, client = transport.client),
)

data class CoexistenceScenarioInputs(
    val officialDocument: SourceConfigDocument,
    val externalRepoUrl: String,
    val apis: Set<String> = emptySet(),
    val uaProfile: UaProfile = UaProfile.OKHTTP_5_3_2,
    val fetcherOverride: ExternalRepoFetcher? = null,
    val transport: OkHttpSourceTransport = OkHttpSourceTransport(uaProfile = uaProfile),
    val imageVerifier: OkHttpImageVerifier = OkHttpImageVerifier(uaProfile = uaProfile, client = transport.client),
)

/**
 * Real-runtime verification harness for:
 * - **Scenario A**: External JSON repo (`kind: "kira-source-repo"`) + optional standalone single
 *   source (`kind: "kira-source"`) via real `KtorExternalRepoFetcher`, `ExternalRepoCatalogManager`,
 *   `ExternalSourceConfigValidator`, `RoomExternalRepoStore`, `SourcesOriginConstraints`,
 *   `CustomSourceRepoRepositoryImpl`, and Stages 1-5 (`SourceStageVerifier`).
 * - **Scenario B**: Dual coexistence of the official signed catalog + an external JSON repo via
 *   `CompositeSourceCatalogProvider`, `DefaultSourceRegistry`, `ConfigHostTrust`, isolated per-API
 *   header buckets, dual `saved_manga` rows for the same URL under both APIs, toggle/refresh, and
 *   `removeRepo` leaving official data 100% intact.
 */
@Suppress("TooManyFunctions")
object ExternalRepoCoexistenceVerifier {
    @Suppress("TooGenericExceptionCaught", "LongMethod", "CyclomaticComplexMethod")
    suspend fun runScenarioA(inputs: ExternalRepoScenarioInputs): ExternalRepoScenarioReport {
        val startedNs = System.nanoTime()
        val tempDir = Files.createTempDirectory("kira-scenario-a-").toFile()
        val dbFile = File(tempDir, "scenario_a.db")
        val ownedHttpClient = if (inputs.fetcherOverride == null) createIsolatedKtorClient() else null
        var db: MangaDatabase? = null
        return try {
            val activeDb = openVersion19Database(dbFile)
            db = activeDb
            val fetcher = inputs.fetcherOverride ?: KtorExternalRepoFetcher(checkNotNull(ownedHttpClient))
            val manager =
                ExternalRepoCatalogManager(
                    store = RoomExternalRepoStore(activeDb.externalSourceRepoDao()),
                    fetcher = fetcher,
                    externalValidator = ExternalSourceConfigValidator(DefaultStrategyRegistry()),
                )
            val repoRepo =
                CustomSourceRepoRepositoryImpl(
                    catalog = ExternalRepoManagerAdapter(manager),
                    sourcesDao = activeDb.sourcesDao(),
                    dataStoreHelper = null,
                )

            val installedRepoIds = mutableListOf<String>()
            val urlsToInstall =
                buildList {
                    if (inputs.externalRepoUrl.isNotBlank()) add(inputs.externalRepoUrl)
                    if (inputs.singleSourceUrl.isNotBlank()) add(inputs.singleSourceUrl)
                }
            check(urlsToInstall.isNotEmpty()) { "Scenario A requires --external-repo-url or --single-source-url" }

            for (url in urlsToInstall) {
                val added = repoRepo.addRepo(url)
                check(added is AppResult.Success) { "addRepo('$url') failed: $added" }
                installedRepoIds += added.value.repoId
            }

            val projectedRows = installedRepoIds.flatMap { id -> activeDb.sourcesDao().getExternalByRepoId(id) }
            val allOriginExternal =
                projectedRows.isNotEmpty() &&
                    projectedRows.all { row -> row.origin == SourcesEntity.ORIGIN_EXTERNAL && row.repoId != null }
            val allNamespaced =
                projectedRows.isNotEmpty() &&
                    projectedRows.all { row ->
                        val repoId = row.repoId
                        repoId != null && row.name.startsWith("ext:$repoId:")
                    }

            val emptyOfficial = SourceConfigDocument(schemaVersion = 1, revision = 0L, sources = emptyList())
            val composite =
                CompositeSourceCatalogProvider(
                    officialDocument = MutableStateFlow(emptyOfficial),
                    externalSources = manager.activeExternalSources,
                    defaultCatalogEnabled = MutableStateFlow(false),
                    isDefaultCatalogEnabled = { false },
                )
            composite.refreshSnapshot()

            val externalConfigs = filterScenarioSources(composite.currentDocument().sources, inputs.apis)
            val verifier =
                SourceStageVerifier(
                    catalogProvider = composite,
                    uaProfile = inputs.uaProfile,
                    transport = inputs.transport,
                    imageVerifier = inputs.imageVerifier,
                )
            val sourceResults = externalConfigs.map { cfg -> verifier.verifySource(cfg).result }

            activeDb.close()
            db = null
            val fkViolations = RoomPersistenceSimulator.countForeignKeyViolations(dbFile)

            val structuralOk =
                installedRepoIds.size == urlsToInstall.size &&
                    allOriginExternal &&
                    allNamespaced &&
                    fkViolations == 0 &&
                    sourceResults.isNotEmpty()
            val status = aggregateScenarioStatus(structuralOk, sourceResults)

            ExternalRepoScenarioReport(
                status = status,
                externalRepoUrl = inputs.externalRepoUrl,
                singleSourceUrl = inputs.singleSourceUrl.takeIf { it.isNotBlank() },
                installedRepoIds = installedRepoIds,
                externalSourceApis = projectedRows.map { it.name },
                allSourcesOriginExternal = allOriginExternal,
                allApisNamespaced = allNamespaced,
                foreignKeyViolations = fkViolations,
                sources = sourceResults,
                errorMessage =
                    if (structuralOk) {
                        null
                    } else {
                        "originExternal=$allOriginExternal namespaced=$allNamespaced fk=$fkViolations " +
                            "sources=${sourceResults.size}"
                    },
                elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
            )
        } catch (failure: Exception) {
            runCatching { db?.close() }
            ExternalRepoScenarioReport(
                status = StageStatus.FAIL_HARD,
                externalRepoUrl = inputs.externalRepoUrl,
                singleSourceUrl = inputs.singleSourceUrl.takeIf { it.isNotBlank() },
                errorMessage = "${failure::class.simpleName}: ${failure.message}",
                elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
            )
        } finally {
            runCatching { ownedHttpClient?.close() }
            tempDir.deleteRecursively()
        }
    }

    @Suppress("TooGenericExceptionCaught", "LongMethod", "CyclomaticComplexMethod")
    suspend fun runScenarioB(inputs: CoexistenceScenarioInputs): CoexistenceScenarioReport {
        val startedNs = System.nanoTime()
        val tempDir = Files.createTempDirectory("kira-scenario-b-").toFile()
        val dbFile = File(tempDir, "scenario_b.db")
        val ownedHttpClient = if (inputs.fetcherOverride == null) createIsolatedKtorClient() else null
        var db: MangaDatabase? = null
        return try {
            val activeDb = openVersion19Database(dbFile)
            db = activeDb
            seedOfficialSources(activeDb, inputs.officialDocument)

            val fetcher = inputs.fetcherOverride ?: KtorExternalRepoFetcher(checkNotNull(ownedHttpClient))
            val manager =
                ExternalRepoCatalogManager(
                    store = RoomExternalRepoStore(activeDb.externalSourceRepoDao()),
                    fetcher = fetcher,
                    externalValidator = ExternalSourceConfigValidator(DefaultStrategyRegistry()),
                )
            val repoRepo =
                CustomSourceRepoRepositoryImpl(
                    catalog = ExternalRepoManagerAdapter(manager),
                    sourcesDao = activeDb.sourcesDao(),
                    dataStoreHelper = null,
                )
            val added = repoRepo.addRepo(inputs.externalRepoUrl)
            check(added is AppResult.Success) { "Coexistence addRepo failed: $added" }
            val repoId = added.value.repoId

            val composite =
                CompositeSourceCatalogProvider(
                    officialDocument = MutableStateFlow(inputs.officialDocument),
                    externalSources = manager.activeExternalSources,
                    defaultCatalogEnabled = MutableStateFlow(true),
                    isDefaultCatalogEnabled = { true },
                )
            composite.refreshSnapshot()

            val pairs = findCoexistencePairs(inputs.officialDocument.sources, manager, inputs.apis)
            check(pairs.isNotEmpty()) {
                "No official+external source pairs available for coexistence verification"
            }

            val headerStore = InMemoryHeaderStore()
            val trustChecks = verifyRegistryTrustAndHeaders(composite, pairs, inputs.transport, headerStore)

            val verifier =
                SourceStageVerifier(
                    catalogProvider = composite,
                    uaProfile = inputs.uaProfile,
                    transport = inputs.transport,
                    imageVerifier = inputs.imageVerifier,
                    headerStore = headerStore,
                )
            val officialOutputs = pairs.map { (off, _) -> off to verifier.verifySource(off) }
            val externalOutputs = pairs.map { (_, ext) -> ext to verifier.verifySource(ext) }

            val primaryPair = pairs.first()
            val primarySample =
                officialOutputs.firstNotNullOfOrNull { it.second.harvestedSample }
                    ?: externalOutputs.firstNotNullOfOrNull { it.second.harvestedSample }
            val dualPersistence =
                verifyDualPersistence(
                    db = activeDb,
                    tempDir = tempDir,
                    official = primaryPair.first,
                    external = primaryPair.second,
                    harvestedSample = primarySample,
                )

            val lifecycleChecks =
                verifyToggleRefreshAndRemove(
                    db = activeDb,
                    repoRepo = repoRepo,
                    composite = composite,
                    repoId = repoId,
                    officialApi = primaryPair.first.api,
                    officialMangaId = dualPersistence.officialMangaId,
                )

            activeDb.close()
            db = null
            val fkViolations = RoomPersistenceSimulator.countForeignKeyViolations(dbFile)

            val structuralOk =
                trustChecks.registryResolvedBoth &&
                    trustChecks.hostTrustOfficialFirst &&
                    trustChecks.hostTrustExternalOwnExactOrigin &&
                    trustChecks.headerBucketsIsolated &&
                    dualPersistence.distinctSavedMangaRows == 2 &&
                    dualPersistence.distinctWorkKeys &&
                    lifecycleChecks.toggleAndRefreshSucceeded &&
                    lifecycleChecks.removeRepoLeftOfficialIntact &&
                    fkViolations == 0

            val officialResults = officialOutputs.map { it.second.result }
            val externalResults = externalOutputs.map { it.second.result }
            val status = aggregateScenarioStatus(structuralOk, officialResults + externalResults)

            CoexistenceScenarioReport(
                status = status,
                externalRepoUrl = inputs.externalRepoUrl,
                externalRepoId = repoId,
                overlappingSourcePairs = pairs.map { (off, ext) -> "${off.api} <-> ${ext.api}" },
                officialSourcesVerified = officialResults,
                externalSourcesVerified = externalResults,
                registryResolvedBoth = trustChecks.registryResolvedBoth,
                hostTrustOfficialFirst = trustChecks.hostTrustOfficialFirst,
                hostTrustExternalOwnExactOrigin = trustChecks.hostTrustExternalOwnExactOrigin,
                distinctSavedMangaRows = dualPersistence.distinctSavedMangaRows,
                distinctWorkKeys = dualPersistence.distinctWorkKeys,
                foreignKeyViolations = fkViolations,
                headerBucketsIsolated = trustChecks.headerBucketsIsolated,
                toggleAndRefreshSucceeded = lifecycleChecks.toggleAndRefreshSucceeded,
                removeRepoLeftOfficialIntact = lifecycleChecks.removeRepoLeftOfficialIntact,
                errorMessage =
                    if (structuralOk) {
                        null
                    } else {
                        "registry=${trustChecks.registryResolvedBoth} " +
                            "officialFirst=${trustChecks.hostTrustOfficialFirst} " +
                            "extTierA=${trustChecks.hostTrustExternalOwnExactOrigin} " +
                            "headers=${trustChecks.headerBucketsIsolated} " +
                            "rows=${dualPersistence.distinctSavedMangaRows} " +
                            "workKeys=${dualPersistence.distinctWorkKeys} " +
                            "toggleRefresh=${lifecycleChecks.toggleAndRefreshSucceeded} " +
                            "removeIntact=${lifecycleChecks.removeRepoLeftOfficialIntact} fk=$fkViolations"
                    },
                elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
            )
        } catch (failure: Exception) {
            runCatching { db?.close() }
            CoexistenceScenarioReport(
                status = StageStatus.FAIL_HARD,
                externalRepoUrl = inputs.externalRepoUrl,
                errorMessage = "${failure::class.simpleName}: ${failure.message}",
                elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
            )
        } finally {
            runCatching { ownedHttpClient?.close() }
            tempDir.deleteRecursively()
        }
    }

    private fun openVersion19Database(dbFile: File): MangaDatabase =
        Room
            .databaseBuilder<MangaDatabase>(name = dbFile.absolutePath)
            .addCallback(ReaderProgressConstraints)
            .addCallback(SourcesOriginConstraints)
            .setDriver(ForeignKeysEnforcingDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()

    private fun createIsolatedKtorClient(): HttpClient =
        HttpClient(CIO) {
            followRedirects = false
        }

    private suspend fun seedOfficialSources(
        db: MangaDatabase,
        document: SourceConfigDocument,
    ) {
        val activeOfficial =
            document.sources.filter {
                it.engine == "generic" && it.lifecycle == "active" && !OpenSourceNamespace.isExternalApi(it.api)
            }
        activeOfficial.forEachIndexed { idx, cfg ->
            db.sourcesDao().insert(
                SourcesEntity(
                    name = cfg.api,
                    isEnabled = cfg.enabled,
                    priority = idx,
                    language = cfg.language,
                    siteState = SourceState.entries.firstOrNull { it.name == cfg.siteState } ?: SourceState.WORKING,
                    baseUrl = cfg.baseUrl,
                    baseVersion = 1,
                    imageBaseUrl = cfg.imageBase,
                    imageUrlVersion = 1,
                    origin = SourcesEntity.ORIGIN_OFFICIAL,
                    repoId = null,
                ),
            )
        }
    }

    private fun filterScenarioSources(
        sources: List<SourceConfig>,
        requestedApis: Set<String>,
    ): List<SourceConfig> {
        val active = sources.filter { it.engine == "generic" && it.lifecycle == "active" }
        if (requestedApis.isEmpty()) return active
        val lowered = requestedApis.map { normalizeName(it) }.toSet()
        return active.filter { cfg ->
            val raw = OpenSourceNamespace.rawApiFromExternal(cfg.api)
            normalizeName(cfg.api) in lowered ||
                (raw != null && normalizeName(raw) in lowered) ||
                normalizeName(cfg.displayName) in lowered
        }
    }

    private fun findCoexistencePairs(
        officialSources: List<SourceConfig>,
        manager: ExternalRepoCatalogManager,
        requestedApis: Set<String>,
    ): List<Pair<SourceConfig, SourceConfig>> {
        val activeOfficial =
            officialSources.filter {
                it.engine == "generic" && it.lifecycle == "active" && !OpenSourceNamespace.isExternalApi(it.api)
            }
        val activeExternal = manager.activeExternalSources.value.map { it.config }
        val filteredExternal = filterScenarioSources(activeExternal, requestedApis)
        val overlap = mutableListOf<Pair<SourceConfig, SourceConfig>>()

        for (ext in filteredExternal) {
            val extHost = CanonicalUrlNormalizer.extractOrigin(ext.baseUrl)?.host
            val extRaw = OpenSourceNamespace.rawApiFromExternal(ext.api).orEmpty()
            val matched =
                activeOfficial.firstOrNull { off ->
                    val offHost = CanonicalUrlNormalizer.extractOrigin(off.baseUrl)?.host
                    (extHost != null && offHost == extHost) ||
                        normalizeName(off.api) == normalizeName(extRaw) ||
                        normalizeName(off.displayName) == normalizeName(ext.displayName)
                }
            if (matched != null) {
                overlap += matched to ext
            }
        }
        if (overlap.isNotEmpty()) return overlap
        val fallbackOff = activeOfficial.firstOrNull()
        val fallbackExt = filteredExternal.firstOrNull()
        return if (fallbackOff != null && fallbackExt != null) listOf(fallbackOff to fallbackExt) else emptyList()
    }

    private suspend fun verifyRegistryTrustAndHeaders(
        composite: CompositeSourceCatalogProvider,
        pairs: List<Pair<SourceConfig, SourceConfig>>,
        transport: OkHttpSourceTransport,
        headerStore: InMemoryHeaderStore,
    ): TrustCheckOutcome {
        val cryptography = CryptographySourceSessionCryptography()
        val registry =
            DefaultSourceRegistry(
                catalogProvider = composite,
                genericClientFactory = { cfg ->
                    val isExternal = OpenSourceNamespace.isExternalApi(cfg.api)
                    GenericSourceClient(
                        config = cfg,
                        http = transport,
                        headerStore = headerStore,
                        sensitiveHttp = if (isExternal) null else transport,
                        sessionCryptography = if (isExternal) null else cryptography,
                    )
                },
            )
        val hostTrust = ConfigHostTrust(catalogProvider = composite)

        var registryOk = true
        var officialFirstOk = true
        var externalOwnOriginOk = true
        var headersIsolatedOk = true

        for ((off, ext) in pairs) {
            if (registry.get(off.api) == null || registry.get(ext.api) == null) registryOk = false
            if (!checkOfficialFirst(hostTrust, off, ext)) officialFirstOk = false
            if (!checkExternalExactTierA(hostTrust, off, ext)) externalOwnOriginOk = false
            if (!checkIsolatedHeaderBuckets(headerStore, off.api, ext.api)) headersIsolatedOk = false
        }
        return TrustCheckOutcome(
            registryResolvedBoth = registryOk,
            hostTrustOfficialFirst = officialFirstOk,
            hostTrustExternalOwnExactOrigin = externalOwnOriginOk,
            headerBucketsIsolated = headersIsolatedOk,
        )
    }

    private fun checkOfficialFirst(
        hostTrust: ConfigHostTrust,
        official: SourceConfig,
        external: SourceConfig,
    ): Boolean {
        val offOrigin = CanonicalUrlNormalizer.extractOrigin(official.baseUrl)
        val extOrigin = CanonicalUrlNormalizer.extractOrigin(external.baseUrl)
        val sameHost = offOrigin != null && extOrigin != null && offOrigin.host == extOrigin.host
        return !sameHost || hostTrust.apiForHost(offOrigin.host) == official.api
    }

    private fun checkExternalExactTierA(
        hostTrust: ConfigHostTrust,
        official: SourceConfig,
        external: SourceConfig,
    ): Boolean {
        val extOrigin = CanonicalUrlNormalizer.extractOrigin(external.baseUrl)
        if (extOrigin == null || extOrigin.scheme != "https") return true
        val ownSeriesUrl = "${external.baseUrl.trimEnd('/')}/series/1"
        val ownExactAllowed = hostTrust.allowsSensitiveHeaders(external.api, ownSeriesUrl)
        val httpBlocked = !hostTrust.allowsSensitiveHeaders(external.api, "http://${extOrigin.host}/series/1")
        val subBlocked = !hostTrust.allowsSensitiveHeaders(external.api, "https://sub.${extOrigin.host}/series/1")
        val prevBlocked =
            official.previousHosts.all { prev ->
                !hostTrust.allowsSensitiveHeaders(external.api, "https://$prev/series/1")
            }
        return listOf(ownExactAllowed, httpBlocked, subBlocked, prevBlocked).all { it }
    }

    private suspend fun checkIsolatedHeaderBuckets(
        headerStore: InMemoryHeaderStore,
        officialApi: String,
        externalApi: String,
    ): Boolean {
        headerStore.save(officialApi, mapOf("Cookie" to "kira_official=$officialApi"))
        headerStore.save(externalApi, mapOf("Cookie" to "kira_external=$externalApi"))
        val offRead = headerStore.headersFor(officialApi)["Cookie"]
        val extRead = headerStore.headersFor(externalApi)["Cookie"]
        headerStore.save(officialApi, emptyMap())
        headerStore.save(externalApi, emptyMap())
        return offRead == "kira_official=$officialApi" &&
            extRead == "kira_external=$externalApi" &&
            offRead != extRead
    }

    @Suppress("LongMethod")
    private suspend fun verifyDualPersistence(
        db: MangaDatabase,
        tempDir: File,
        official: SourceConfig,
        external: SourceConfig,
        harvestedSample: HarvestedWorkSample?,
    ): DualPersistenceOutcome {
        val officialDesc =
            SourceIdentityDescriptor(
                api = official.api,
                baseUrl = official.baseUrl,
                identityHosts = official.identityHosts,
                previousHosts = official.previousHosts,
            )
        val externalDesc =
            SourceIdentityDescriptor(
                api = external.api,
                baseUrl = external.baseUrl,
                identityHosts = external.identityHosts,
                previousHosts = external.previousHosts,
            )
        val provider =
            SourceIdentityProvider { api ->
                when (api) {
                    official.api -> officialDesc
                    external.api -> externalDesc
                    else -> null
                }
            }
        val repo = RoomPersistenceSimulator.buildLibraryRepository(db, tempDir, provider)

        val sharedUrl =
            harvestedSample?.mangaUrl ?: "${official.baseUrl.trimEnd('/')}/series/coexistence-probe"
        val sharedChapterUrl =
            harvestedSample?.chapterUrl ?: "$sharedUrl/chapter-1"
        val title = harvestedSample?.title ?: "Coexistence Probe Work"
        val coverUrl = harvestedSample?.coverUrl ?: "${official.baseUrl.trimEnd('/')}/cover.jpg"

        val officialDetails =
            MangaDetails(
                api = official.api,
                language = official.language,
                title = title,
                url = sharedUrl,
                coverUrl = coverUrl,
                description = "Coexistence official copy",
                author = "Author",
                rating = "5.0",
                status = "Ongoing",
                genres = listOf("Action"),
                chapters =
                    listOf(
                        Chapter(
                            number = harvestedSample?.chapterNumber ?: "1",
                            name = harvestedSample?.chapterTitle ?: "Chapter 1",
                            url = sharedChapterUrl,
                            date = null,
                            isDownloaded = false,
                            isBookmarked = false,
                        ),
                    ),
            )
        val externalDetails = officialDetails.copy(api = external.api, language = external.language)

        val offAdd = repo.addToLibrary(FetchedWorkDetails(WorkLocator(official.api, sharedUrl), officialDetails))
        val extAdd = repo.addToLibrary(FetchedWorkDetails(WorkLocator(external.api, sharedUrl), externalDetails))
        check(offAdd is AppResult.Success && extAdd is AppResult.Success) {
            "Dual addToLibrary failed: official=$offAdd external=$extAdd"
        }

        val allSaved = db.backupDao().getAllSavedManga()
        val offWorkKey = SourceCanonicalIdentity.workKey(official.api, sharedUrl, officialDesc)
        val extWorkKey = SourceCanonicalIdentity.workKey(external.api, sharedUrl, externalDesc)
        return DualPersistenceOutcome(
            officialMangaId = offAdd.value.id,
            distinctSavedMangaRows = allSaved.map { it.id }.distinct().size,
            distinctWorkKeys = offWorkKey != extWorkKey && offAdd.value.id != extAdd.value.id,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun verifyToggleRefreshAndRemove(
        db: MangaDatabase,
        repoRepo: CustomSourceRepoRepositoryImpl,
        composite: CompositeSourceCatalogProvider,
        repoId: String,
        officialApi: String,
        officialMangaId: Long,
    ): LifecycleCheckOutcome {
        val disabledRes = repoRepo.setRepoEnabled(repoId, enabled = false)
        composite.refreshSnapshot()
        val disabledRows = db.sourcesDao().getExternalByRepoId(repoId)
        val officialStillEnabled =
            db
                .sourcesDao()
                .getAllSourcesOnce()
                .any { it.name == officialApi && it.origin == SourcesEntity.ORIGIN_OFFICIAL }
        val hiddenWhenDisabled =
            composite.currentDocument().sources.none { it.api.startsWith("ext:$repoId:") } &&
                disabledRows.all { !it.isEnabled }

        val enabledRes = repoRepo.setRepoEnabled(repoId, enabled = true)
        composite.refreshSnapshot()
        val restoredWhenEnabled = composite.currentDocument().sources.any { it.api.startsWith("ext:$repoId:") }
        val refreshRes = repoRepo.refreshRepo(repoId)
        composite.refreshSnapshot()

        val toggleAndRefreshOk =
            disabledRes is AppResult.Success &&
                enabledRes is AppResult.Success &&
                refreshRes is AppResult.Success &&
                officialStillEnabled &&
                hiddenWhenDisabled &&
                restoredWhenEnabled

        val removeRes = repoRepo.removeRepo(repoId)
        composite.refreshSnapshot()
        val repoDeleted = db.externalSourceRepoDao().getById(repoId) == null
        val externalRowsDeleted = db.sourcesDao().getExternalByRepoId(repoId).isEmpty()
        val officialSourcesIntact =
            db
                .sourcesDao()
                .getAllSourcesOnce()
                .any { it.name == officialApi && it.origin == SourcesEntity.ORIGIN_OFFICIAL }
        val officialMangaIntact =
            db
                .backupDao()
                .getAllSavedManga()
                .any { it.id == officialMangaId && it.api == officialApi }

        val removeIntact =
            removeRes is AppResult.Success &&
                repoDeleted &&
                externalRowsDeleted &&
                officialSourcesIntact &&
                officialMangaIntact

        return LifecycleCheckOutcome(
            toggleAndRefreshSucceeded = toggleAndRefreshOk,
            removeRepoLeftOfficialIntact = removeIntact,
        )
    }

    private fun aggregateScenarioStatus(
        structuralOk: Boolean,
        results: List<SourceHealthResult>,
    ): StageStatus =
        when {
            !structuralOk || results.any { it.overallStatus == StageStatus.FAIL_HARD } -> StageStatus.FAIL_HARD
            results.any { it.overallStatus == StageStatus.CHALLENGE_BLOCKED } -> StageStatus.CHALLENGE_BLOCKED
            else -> StageStatus.PASS
        }

    private fun normalizeName(raw: String): String = raw.lowercase().filter { it.isLetterOrDigit() }

    private data class TrustCheckOutcome(
        val registryResolvedBoth: Boolean,
        val hostTrustOfficialFirst: Boolean,
        val hostTrustExternalOwnExactOrigin: Boolean,
        val headerBucketsIsolated: Boolean,
    )

    private data class DualPersistenceOutcome(
        val officialMangaId: Long,
        val distinctSavedMangaRows: Int,
        val distinctWorkKeys: Boolean,
    )

    private data class LifecycleCheckOutcome(
        val toggleAndRefreshSucceeded: Boolean,
        val removeRepoLeftOfficialIntact: Boolean,
    )

    private class InMemoryHeaderStore : HeaderStore {
        private val buckets = ConcurrentHashMap<String, Map<String, String>>()

        override suspend fun headersFor(api: String): Map<String, String> = buckets[api].orEmpty()

        override suspend fun save(
            api: String,
            headers: Map<String, String>,
        ) {
            if (headers.isEmpty()) {
                buckets.remove(api)
            } else {
                buckets[api] = headers.toMap()
            }
        }
    }

    private class ExternalRepoManagerAdapter(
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
}
