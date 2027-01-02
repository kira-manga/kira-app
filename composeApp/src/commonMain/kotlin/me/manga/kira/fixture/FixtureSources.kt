@file:Suppress("MagicNumber")

package me.manga.kira.fixture

import com.russhwolf.settings.ObservableSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.identity.SourceIdentityDescriptor
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.filters.FilterSelections
import me.manga.kira.domain.model.home.FeaturedManga
import me.manga.kira.domain.model.home.HomeFeedItem
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.domain.model.sources.CustomSourceRepo
import me.manga.kira.domain.model.sources.SourceAccessState
import me.manga.kira.domain.model.whatsnew.MediaType
import me.manga.kira.domain.model.whatsnew.WhatsNewFeature
import me.manga.kira.domain.repository.CustomSourceRepoRepository
import me.manga.kira.domain.repository.SourceAccessRepository
import me.manga.kira.domain.repository.WhatsNewRepository
import me.manga.kira.platform.storage.DataStoreHelper
import me.manga.kira.sources.contracts.ActiveSourceCatalogProvider
import me.manga.kira.sources.contracts.ActiveSourceDiagnostics
import me.manga.kira.sources.contracts.ExternalSourceProvenance
import me.manga.kira.sources.contracts.MangaSourceClient
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.SourceCatalogDiagnostics
import me.manga.kira.sources.contracts.SourceCatalogDiagnosticsProvider
import me.manga.kira.sources.contracts.SourceRegistry
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.UpdateState
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import me.manga.kira.sources.contracts.model.SourceCatalogSnapshot
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

internal class FixtureSourceUpdateManager :
    SourceUpdateManager,
    ActiveSourceCatalogProvider,
    SourceCatalogDiagnosticsProvider {
    private val document: SourceConfigDocument = FixtureCatalogData.configDocument()

    private val mutableState =
        MutableStateFlow<UpdateState>(
            UpdateState.Active(
                revision = document.revision,
                source = UpdateState.Origin.CACHE,
            ),
        )
    override val state: StateFlow<UpdateState> = mutableState.asStateFlow()

    private val mutableDocument = MutableStateFlow(document)
    override val acceptedDocument: StateFlow<SourceConfigDocument> = mutableDocument.asStateFlow()
    override val activeDocument: StateFlow<SourceConfigDocument> = mutableDocument.asStateFlow()

    override val diagnostics: StateFlow<SourceCatalogDiagnostics> =
        MutableStateFlow(buildDiagnostics(document)).asStateFlow()

    override fun activeDocument(): SourceConfigDocument = document

    override fun currentDocument(): SourceConfigDocument = document

    override fun originFor(api: String): ExternalSourceProvenance? = null

    override suspend fun refresh(): AppResult<SourceConfigDocument> = AppResult.Success(document)

    private fun buildDiagnostics(doc: SourceConfigDocument): SourceCatalogDiagnostics =
        SourceCatalogDiagnostics(
            origin = UpdateState.Origin.CACHE,
            catalogRevision = doc.revision,
            catalogSchemaVersion = doc.schemaVersion,
            sourceSchemaVersion = doc.schemaVersion,
            generatedAt = doc.generatedAt,
            manifestChecksum = "fixture-sha256-0123456789abcdef",
            manifestSigningKeyId = "fixture-ed25519-key-01",
            signatureAlgorithm = "Ed25519",
            signatureFormat = "detached-v1",
            previousCatalogRevision = doc.revision - 1L,
            previousCatalogChecksum = "fixture-sha256-fedcba9876543210",
            removedSourceCount = 0,
            inactiveSourceCount = 0,
            activeSources =
                doc.sources.mapIndexed { idx, cfg ->
                    ActiveSourceDiagnostics(
                        api = cfg.api,
                        displayName = cfg.displayName,
                        language = cfg.language,
                        baseUrl = cfg.baseUrl,
                        engine = cfg.engine,
                        lifecycle = cfg.lifecycle,
                        order = idx + 1,
                        sourceRevision = 100L + idx,
                        checksum = "fixture-src-${cfg.api}-sha256",
                        signingKeyId = "fixture-ed25519-key-01",
                    )
                },
        )
}

internal class FixtureSourceRegistry(
    private val assets: FixtureAssets,
) : SourceRegistry {
    private val descriptorsList: List<RuntimeSourceDescriptor> = FixtureCatalogData.descriptors()
    private val descriptorsByApi: Map<String, RuntimeSourceDescriptor> =
        descriptorsList.associateBy { it.api }

    private val snapshot =
        SourceCatalogSnapshot(
            revision = FixtureCatalogData.configDocument().revision,
            descriptors = descriptorsList,
        )

    private val clients: Map<String, MangaSourceClient> =
        mapOf(
            FixtureCatalogData.API_EN to FixtureSourceClient(FixtureCatalogData.API_EN, assets),
            FixtureCatalogData.API_AR to FixtureSourceClient(FixtureCatalogData.API_AR, assets),
        )

    override val catalog: Flow<SourceCatalogSnapshot> = MutableStateFlow(snapshot)

    override fun get(api: String): MangaSourceClient? = clients[api]

    override fun isConfigBacked(api: String): Boolean = api in descriptorsByApi

    override fun descriptor(api: String): RuntimeSourceDescriptor? = descriptorsByApi[api]

    override fun genericDescriptors(): List<RuntimeSourceDescriptor> = descriptorsList
}

internal class FixtureSourceClient(
    override val api: String,
    private val assets: FixtureAssets,
) : MangaSourceClient {
    override suspend fun home(page: Int): AppResult<List<HomeFeedItem>> {
        if (page > 1) return AppResult.Success(emptyList())
        val generated = assets.ensureGenerated()
        val works =
            FixtureCatalogData
                .fixtureWorks(generated.coverUrls)
                .filter { it.api == api && it.url != FixtureCatalogData.ADULT_MANGA_URL }
        return AppResult.Success(works.map(FixtureCatalogData::toHomeFeedItem))
    }

    override suspend fun featured(page: Int): AppResult<List<FeaturedManga>> {
        if (page > 1) return AppResult.Success(emptyList())
        val generated = assets.ensureGenerated()
        val works =
            FixtureCatalogData
                .fixtureWorks(generated.coverUrls)
                .filter { it.api == api && it.url != FixtureCatalogData.ADULT_MANGA_URL }
        return AppResult.Success(works.map(FixtureCatalogData::toFeaturedManga))
    }

    override suspend fun search(
        query: String,
        page: Int,
        filters: FilterSelections,
    ): AppResult<List<HomeFeedItem>> {
        if (page > 1) return AppResult.Success(emptyList())
        val generated = assets.ensureGenerated()
        val works =
            FixtureCatalogData
                .fixtureWorks(generated.coverUrls)
                .filter { it.api == api && it.url != FixtureCatalogData.ADULT_MANGA_URL }
        val trimmed = query.trim()
        val matched =
            if (trimmed.isEmpty()) {
                works
            } else {
                works
                    .filter { work ->
                        work.title.contains(trimmed, ignoreCase = true) ||
                            work.genres.any { it.contains(trimmed, ignoreCase = true) } ||
                            work.author.contains(trimmed, ignoreCase = true)
                    }.ifEmpty { works }
            }
        return AppResult.Success(matched.map(FixtureCatalogData::toHomeFeedItem))
    }

    override suspend fun details(manga: Manga): AppResult<MangaDetails> {
        if (manga.url == FixtureCatalogData.ERROR_PROBE_URL) {
            return AppResult.Failure(AppError.Network.Timeout())
        }
        val generated = assets.ensureGenerated()
        val works = FixtureCatalogData.fixtureWorks(generated.coverUrls)
        val match =
            works.firstOrNull { it.url == manga.url }
                ?: works.firstOrNull { it.api == api }
                ?: works.first()
        return AppResult.Success(FixtureCatalogData.toDetails(match))
    }

    override fun pages(
        manga: Manga,
        chapter: Chapter,
    ): Flow<AppResult<List<Page>>> {
        val generated = assets.ensureGenerated()
        val pageList = generated.pageUrls.map { url -> Page(url = url, headers = emptyMap()) }
        return flowOf(AppResult.Success(pageList))
    }
}

internal class FixtureWhatsNewRepository(
    private val assets: FixtureAssets,
    private val dataStore: DataStoreHelper,
) : WhatsNewRepository {
    override suspend fun getFeatures(): AppResult<List<WhatsNewFeature>> {
        val covers = assets.ensureGenerated().coverUrls
        val isArabic = dataStore.currentLanguage().startsWith(UiFixtureConfig.LOCALE_AR)
        val features = if (isArabic) arabicFeatures(covers) else englishFeatures(covers)
        return AppResult.Success(features)
    }

    private fun arabicFeatures(covers: List<String>): List<WhatsNewFeature> =
        listOf(
            WhatsNewFeature(
                title = "تباين محسّن في الوضع الفاتح",
                description = "تحديث ألوان الشرائح والعناوين لضمان قراءة أوضح في جميع الشاشات.",
                mediaType = MediaType.IMAGE,
                imageUrl = covers[0],
                isNew = true,
                version = "1.0.7",
            ),
            WhatsNewFeature(
                title = "دعم صيغ الجمع العربية",
                description = "تحسين عرض الفصول والعناصر والتواريخ النسبية وفق قواعد اللغة العربية.",
                mediaType = MediaType.IMAGE,
                imageUrl = covers[1],
                isNew = true,
                version = "1.0.7",
            ),
            WhatsNewFeature(
                title = "قارئ أسرع للوضع المتصل والمقسّم",
                description = "تمرير أكثر سلاسة وتبديل فوري بين وضع الويبتون والصفحات.",
                mediaType = MediaType.IMAGE,
                imageUrl = covers[2],
                isNew = false,
                version = "1.0.7",
            ),
        )

    private fun englishFeatures(covers: List<String>): List<WhatsNewFeature> =
        listOf(
            WhatsNewFeature(
                title = "WCAG AA Light Theme Contrast",
                description =
                    "Refined light surface contrast, chips, and brand gradient legibility " +
                        "across Library, Home, Details, and Settings.",
                mediaType = MediaType.IMAGE,
                imageUrl = covers[0],
                isNew = true,
                version = "1.0.7",
            ),
            WhatsNewFeature(
                title = "Full CLDR Pluralization",
                description =
                    "Accurate plural forms for chapters, selected items, and relative dates " +
                        "in English, Arabic, and all supported languages.",
                mediaType = MediaType.IMAGE,
                imageUrl = covers[1],
                isNew = true,
                version = "1.0.7",
            ),
            WhatsNewFeature(
                title = "Offline CBZ & Reader Polish",
                description =
                    "Smoother webtoon and paged transitions with reliable offline archive playback.",
                mediaType = MediaType.IMAGE,
                imageUrl = covers[2],
                isNew = false,
                version = "1.0.7",
            ),
        )

    override suspend fun markSeen() = Unit
}

internal class FixtureSourceAccessRepository(
    private val settings: ObservableSettings,
    initialState: SourceAccessState,
) : SourceAccessRepository {
    private val mutableState = MutableStateFlow(initialState)
    override val state: StateFlow<SourceAccessState> = mutableState.asStateFlow()

    init {
        persistState(initialState)
    }

    override suspend fun activatePermanently(): Boolean {
        val changed = mutableState.value != SourceAccessState.ACTIVATED
        setAccessState(SourceAccessState.ACTIVATED)
        return changed
    }

    fun setAccessState(newState: SourceAccessState) {
        persistState(newState)
        mutableState.value = newState
    }

    private fun persistState(accessState: SourceAccessState) {
        val version = if (accessState == SourceAccessState.ACTIVATED) 1 else 0
        settings.putInt(SOURCE_ACCESS_VERSION_KEY, version)
    }

    private companion object {
        const val SOURCE_ACCESS_VERSION_KEY = "source_access_version"
    }
}

internal class FixtureSourceIdentityProvider : SourceIdentityProvider {
    private val descriptors =
        mapOf(
            FixtureCatalogData.API_EN to
                SourceIdentityDescriptor(
                    api = FixtureCatalogData.API_EN,
                    baseUrl = FixtureCatalogData.BASE_URL_EN,
                ),
            FixtureCatalogData.API_AR to
                SourceIdentityDescriptor(
                    api = FixtureCatalogData.API_AR,
                    baseUrl = FixtureCatalogData.BASE_URL_AR,
                ),
            FixtureCatalogData.API_MAINT to
                SourceIdentityDescriptor(
                    api = FixtureCatalogData.API_MAINT,
                    baseUrl = FixtureCatalogData.BASE_URL_MAINT,
                ),
        )

    override fun descriptorFor(api: String): SourceIdentityDescriptor? = descriptors[api]
}

@OptIn(ExperimentalTime::class)
internal class FixtureCustomSourceRepoRepository : CustomSourceRepoRepository {
    private val repos =
        MutableStateFlow(
            listOf(
                CustomSourceRepo(
                    repoId = "fixture000000001",
                    url = "https://community-sources.kira.invalid/repo.json",
                    name = "Community Open Sources",
                    description = "Deterministic offline external JSON repository fixture",
                    homepageUrl = "https://community-sources.kira.invalid",
                    authorName = "Kira Community",
                    sourceCount = 3,
                    isEnabled = true,
                    lastSyncedAt = Instant.fromEpochMilliseconds(1_760_000_000_000L),
                    addedAt = Instant.fromEpochMilliseconds(1_759_000_000_000L),
                ),
            ),
        )

    override fun observeRepos(): Flow<List<CustomSourceRepo>> = repos.asStateFlow()

    override fun currentRepos(): List<CustomSourceRepo> = repos.value

    override suspend fun addRepo(url: String): AppResult<CustomSourceRepo> {
        val normalized =
            OpenSourceNamespace.normalizeRepoUrl(url)
                ?: return AppResult.Failure(AppError.SourcePolicy.InvalidRepoUrl(url))
        val repo =
            CustomSourceRepo(
                repoId = OpenSourceNamespace.repoIdForUrl(normalized),
                url = normalized,
                name = "Custom JSON Repo",
                sourceCount = 1,
                isEnabled = true,
            )
        repos.value = repos.value.filterNot { it.repoId == repo.repoId } + repo
        return AppResult.Success(repo)
    }

    override suspend fun refreshRepo(repoId: String): AppResult<CustomSourceRepo> {
        val existing =
            repos.value.firstOrNull { it.repoId == repoId }
                ?: return AppResult.Failure(AppError.Storage.NotFound(repoId))
        return AppResult.Success(existing)
    }

    override suspend fun refreshAllRepos(): AppResult<Unit> = AppResult.Success(Unit)

    override suspend fun setRepoEnabled(
        repoId: String,
        enabled: Boolean,
    ): AppResult<Unit> {
        repos.value = repos.value.map { if (it.repoId == repoId) it.copy(isEnabled = enabled) else it }
        return AppResult.Success(Unit)
    }

    override suspend fun removeRepo(repoId: String): AppResult<Unit> {
        repos.value = repos.value.filterNot { it.repoId == repoId }
        return AppResult.Success(Unit)
    }
}
