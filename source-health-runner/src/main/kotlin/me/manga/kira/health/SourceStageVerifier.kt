package me.manga.kira.health

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import me.manga.kira.core.identity.CanonicalUrlNormalizer
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.filters.FilterSelections
import me.manga.kira.domain.model.home.FeaturedManga
import me.manga.kira.domain.model.home.HomeFeedItem
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.sources.contracts.ActiveSourceCatalogProvider
import me.manga.kira.sources.contracts.ExternalSourceProvenance
import me.manga.kira.sources.contracts.HeaderStore
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import me.manga.kira.sources.engine.GenericSourceClient
import me.manga.kira.sources.runtime.ConfigHostTrust
import me.manga.kira.sources.runtime.CryptographySourceSessionCryptography
import java.util.concurrent.TimeUnit

data class SourceVerificationOutput(
    val result: SourceHealthResult,
    val harvestedSample: HarvestedWorkSample?,
)

/**
 * Executes Stages 1-5 against a single [SourceConfig] through the real production stack:
 * `GenericSourceClient` (`GenericSourceEngine`), `OkHttpSourceTransport`, `OkHttpImageVerifier`,
 * `ConfigHostTrust`, `SourceRequestHeaderSanitizer`, `CryptographySourceSessionCryptography`, and
 * `RoomPersistenceSimulator`.
 */
@Suppress("TooManyFunctions", "LargeClass")
class SourceStageVerifier(
    private val catalogProvider: ActiveSourceCatalogProvider,
    private val uaProfile: UaProfile = UaProfile.OKHTTP_5_3_2,
    private val transport: OkHttpSourceTransport = OkHttpSourceTransport(uaProfile = uaProfile),
    private val imageVerifier: OkHttpImageVerifier =
        OkHttpImageVerifier(uaProfile = uaProfile, client = transport.client),
    private val headerStore: HeaderStore = EmptyHeaderStore,
) {
    constructor(
        document: SourceConfigDocument,
        uaProfile: UaProfile = UaProfile.OKHTTP_5_3_2,
        transport: OkHttpSourceTransport = OkHttpSourceTransport(uaProfile = uaProfile),
        imageVerifier: OkHttpImageVerifier =
            OkHttpImageVerifier(uaProfile = uaProfile, client = transport.client),
        headerStore: HeaderStore = EmptyHeaderStore,
    ) : this(
        catalogProvider = StaticActiveSourceCatalogProvider(document),
        uaProfile = uaProfile,
        transport = transport,
        imageVerifier = imageVerifier,
        headerStore = headerStore,
    )

    private val hostTrust = ConfigHostTrust(catalogProvider)
    private val cryptography = CryptographySourceSessionCryptography()

    suspend fun verifySource(config: SourceConfig): SourceVerificationOutput {
        val startedNs = System.nanoTime()
        val isExternal = OpenSourceNamespace.isExternalApi(config.api)
        val client =
            GenericSourceClient(
                config = config,
                http = transport,
                headerStore = headerStore,
                sensitiveHttp = if (isExternal) null else transport,
                sessionCryptography = if (isExternal) null else cryptography,
            )

        val stage1 = runStage1HomeAndCovers(config, client)
        val stage2 = runStage2SearchAndFilters(config, client, stage1.homeItems)
        val stage3 = runStage3DetailsAndPersistence(config, client, stage1.homeItems, stage1.featuredItems)
        val stage4 = runStage4ChaptersIntegrity(stage3.primaryDetails, stage3.report.traces)
        val stage5 = runStage5PagesAndCdn(config, client, stage3.primaryManga, stage3.primaryDetails)

        val stages = listOf(stage1.report, stage2, stage3.report, stage4, stage5.report)
        val allFindings = stages.flatMap { it.findings }
        val missingHosts = allFindings.mapNotNull { it.missingHost }.distinct().sorted()
        val overallStatus = FailureClassifier.aggregateStatus(allFindings)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

        val harvested = buildHarvestedSample(config, stage3.primaryManga, stage3.primaryDetails)
        return SourceVerificationOutput(
            result =
                SourceHealthResult(
                    api = config.api,
                    language = config.language,
                    baseUrl = config.baseUrl,
                    imageBase = config.imageBase,
                    overallStatus = overallStatus,
                    stages = stages,
                    missingTrustedHosts = missingHosts,
                    discoveredCdnHosts = stage5.cdnHosts.sorted(),
                    findings = allFindings,
                    elapsedMs = elapsedMs,
                ),
            harvestedSample = harvested,
        )
    }

    @Suppress("LongMethod")
    private suspend fun runStage1HomeAndCovers(
        config: SourceConfig,
        client: GenericSourceClient,
    ): Stage1Output {
        val startedNs = System.nanoTime()
        transport.clearTraces()
        val findings = mutableListOf<HealthFinding>()
        val metrics = LinkedHashMap<String, String>()
        val startPage = config.pagination.start
        val homeRes = client.home(startPage)
        val homeTraces = transport.snapshotTraces()
        findings += FailureClassifier.detectDomainDrift(STAGE_1, homeTraces)

        val homeItems =
            when (homeRes) {
                is AppResult.Success -> {
                    metrics["homePage1Count"] = homeRes.value.size.toString()
                    if (homeRes.value.isEmpty()) {
                        findings +=
                            emptyResultFinding(
                                STAGE_1,
                                "Home page $startPage returned 0 items",
                                homeTraces,
                                config,
                                "home",
                            )
                    }
                    homeRes.value
                }
                is AppResult.Failure -> {
                    metrics["homePage1Count"] = "0"
                    findings +=
                        FailureClassifier.classifyEngineFailure(
                            stage = STAGE_1,
                            error = homeRes.error,
                            traces = homeTraces,
                            extraChallengeMarkers = config.endpoints["home"]?.challengeMarkers.orEmpty(),
                        )
                    emptyList()
                }
            }

        val isSinglePage = config.endpoints["home"]?.singlePage == true
        if (!isSinglePage && homeItems.isNotEmpty()) {
            val page2Res = client.home(startPage + 1)
            if (page2Res is AppResult.Success) {
                metrics["homePage2Count"] = page2Res.value.size.toString()
                val p1Urls = homeItems.map { it.url }.toSet()
                val p2Urls = page2Res.value.map { it.url }.toSet()
                if (p2Urls.isNotEmpty() && p1Urls == p2Urls) {
                    findings +=
                        HealthFinding(
                            stage = STAGE_1,
                            code = DiagnosticCode.PAGINATION_DUPLICATE_PAGE,
                            message = "Home page ${startPage + 1} returned identical item URLs as page $startPage",
                        )
                }
            }
        }

        val featuredItems = fetchFeaturedIfConfigured(config, client, findings, metrics)
        val imageTraces = verifySampledCovers(config, homeItems, featuredItems, findings, metrics)
        val allTraces = transport.snapshotTraces() + imageTraces
        val report =
            StageReport(
                stage = STAGE_1,
                status = FailureClassifier.aggregateStatus(findings),
                elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
                metrics = metrics,
                findings = findings,
                traces = allTraces.take(MAX_TRACES_PER_STAGE),
            )
        return Stage1Output(report, homeItems, featuredItems)
    }

    private suspend fun fetchFeaturedIfConfigured(
        config: SourceConfig,
        client: GenericSourceClient,
        findings: MutableList<HealthFinding>,
        metrics: MutableMap<String, String>,
    ): List<FeaturedManga> {
        val spec = config.endpoints["featured"] ?: return emptyList()
        val beforeCount = transport.snapshotTraces().size
        val result = client.featured(spec.pageStart.coerceAtLeast(0))
        val newTraces = transport.snapshotTraces().drop(beforeCount)
        findings += FailureClassifier.detectDomainDrift(STAGE_1, newTraces)
        return when (result) {
            is AppResult.Success -> {
                metrics["featuredCount"] = result.value.size.toString()
                result.value
            }
            is AppResult.Failure -> {
                metrics["featuredCount"] = "0"
                val classified =
                    FailureClassifier.classifyEngineFailure(
                        stage = STAGE_1,
                        error = result.error,
                        traces = newTraces,
                        extraChallengeMarkers = spec.challengeMarkers,
                    )
                if (classified.code == DiagnosticCode.CF_CHALLENGE || findings.none { it.code == classified.code }) {
                    findings += classified
                }
                emptyList()
            }
        }
    }

    @Suppress("LongMethod")
    private suspend fun verifySampledCovers(
        config: SourceConfig,
        homeItems: List<HomeFeedItem>,
        featuredItems: List<FeaturedManga>,
        findings: MutableList<HealthFinding>,
        metrics: MutableMap<String, String>,
    ): List<ProbeTrace> {
        val homeCovers =
            homeItems.mapNotNull { it.coverUrl.takeIf(String::isNotBlank) }.distinct().take(HOME_COVER_SAMPLE)
        val featuredCovers =
            featuredItems
                .mapNotNull { it.coverUrl.takeIf(String::isNotBlank) }
                .filter { it !in homeCovers }
                .distinct()
                .take(FEATURED_COVER_SAMPLE)
        val allCovers = homeCovers + featuredCovers
        metrics["coversSampled"] = allCovers.size.toString()

        val imageTraces = mutableListOf<ProbeTrace>()
        val hashToUrls = LinkedHashMap<String, MutableList<String>>()
        var verifiedOk = 0

        for (coverUrl in allCovers) {
            val effectiveHeaders = imageVerifier.filterCoverHeaders(config, coverUrl, hostTrust)
            val res =
                imageVerifier.verifyImage(
                    ImageVerifyRequest(
                        stage = STAGE_1,
                        url = coverUrl,
                        effectiveHeaders = effectiveHeaders,
                        config = config,
                        isCover = true,
                        hostTrust = hostTrust,
                    ),
                )
            imageTraces += res.traces
            if (res.ok && res.sha256Hex != null) {
                verifiedOk++
                hashToUrls.getOrPut(res.sha256Hex) { mutableListOf() }.add(coverUrl)
            } else if (res.finding != null) {
                findings += res.finding
            }
        }
        metrics["coversOk"] = verifiedOk.toString()

        // Cross-item identical cover SHA-256 detection (>= 2 distinct items sharing identical hash).
        hashToUrls.forEach { (hash, urls) ->
            if (urls.size >= DUPLICATE_COVER_THRESHOLD) {
                findings +=
                    HealthFinding(
                        stage = STAGE_1,
                        code = DiagnosticCode.PLACEHOLDER_COVER,
                        message =
                            "${urls.size} distinct items share identical cover SHA-256 ($hash): " +
                                urls.joinToString(", "),
                        url = urls.first(),
                    )
            }
        }
        return imageTraces
    }

    @Suppress("LongMethod", "NestedBlockDepth")
    private suspend fun runStage2SearchAndFilters(
        config: SourceConfig,
        client: GenericSourceClient,
        homeItems: List<HomeFeedItem>,
    ): StageReport {
        val startedNs = System.nanoTime()
        if ("search" !in config.endpoints) {
            return StageReport(STAGE_2, StageStatus.SKIPPED, elapsedMs = 0L)
        }
        transport.clearTraces()
        val findings = mutableListOf<HealthFinding>()
        val metrics = LinkedHashMap<String, String>()
        val keyword = deriveSearchKeyword(config, homeItems)
        metrics["keyword"] = keyword

        val startPage = config.pagination.start
        val searchRes = client.search(keyword, startPage, FilterSelections.EMPTY)
        val traces = transport.snapshotTraces()
        val postRedirects = FailureClassifier.detectPostRedirectBroken(STAGE_2, traces)
        findings += postRedirects

        when (searchRes) {
            is AppResult.Success -> {
                metrics["searchCount"] = searchRes.value.size.toString()
                if (searchRes.value.isEmpty() && postRedirects.isEmpty()) {
                    val cf = traces.lastOrNull { FailureClassifier.isCloudflareChallenge(it) }
                    if (cf != null) {
                        findings +=
                            HealthFinding(
                                stage = STAGE_2,
                                code = DiagnosticCode.CF_CHALLENGE,
                                message = "Search blocked by Cloudflare challenge (HTTP ${cf.status})",
                                url = cf.url,
                                status = cf.status,
                            )
                    } else {
                        findings +=
                            HealthFinding(
                                stage = STAGE_2,
                                code = DiagnosticCode.PARSER_EMPTY,
                                message = "Search for '$keyword' returned 0 items",
                                url = traces.lastOrNull()?.url,
                                status = traces.lastOrNull()?.status,
                            )
                    }
                }
            }
            is AppResult.Failure -> {
                metrics["searchCount"] = "0"
                if (postRedirects.isEmpty()) {
                    findings +=
                        FailureClassifier.classifyEngineFailure(
                            stage = STAGE_2,
                            error = searchRes.error,
                            traces = traces,
                            extraChallengeMarkers = config.endpoints["search"]?.challengeMarkers.orEmpty(),
                        )
                }
            }
        }

        if (config.filters.isNotEmpty() && postRedirects.isEmpty()) {
            exerciseConfiguredFilters(config, client, keyword, startPage, findings, metrics)
        }

        return StageReport(
            stage = STAGE_2,
            status = FailureClassifier.aggregateStatus(findings),
            elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
            metrics = metrics,
            findings = findings,
            traces = transport.snapshotTraces().take(MAX_TRACES_PER_STAGE),
        )
    }

    @Suppress("LongParameterList")
    private suspend fun exerciseConfiguredFilters(
        config: SourceConfig,
        client: GenericSourceClient,
        keyword: String,
        startPage: Int,
        findings: MutableList<HealthFinding>,
        metrics: MutableMap<String, String>,
    ) {
        val selections = LinkedHashMap<String, List<String>>()
        for (filter in config.filters) {
            if (filter.visibleWhen.isNotEmpty()) continue
            when (filter.type) {
                "select", "multiselect" ->
                    filter.options.firstOrNull()?.let { selections[filter.id] = listOf(it.value) }
                "toggle" -> selections[filter.id] = listOf("true")
            }
        }
        if (selections.isEmpty()) return
        metrics["filtersTested"] = selections.keys.joinToString(",")
        val beforeCount = transport.snapshotTraces().size
        val filterRes = client.search(keyword, startPage, FilterSelections(selections))
        val newTraces = transport.snapshotTraces().drop(beforeCount)
        findings += FailureClassifier.detectPostRedirectBroken(STAGE_2, newTraces)
        if (filterRes is AppResult.Success) {
            metrics["filteredSearchCount"] = filterRes.value.size.toString()
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private suspend fun runStage3DetailsAndPersistence(
        config: SourceConfig,
        client: GenericSourceClient,
        homeItems: List<HomeFeedItem>,
        featuredItems: List<FeaturedManga>,
    ): Stage3Output {
        val startedNs = System.nanoTime()
        val firstHome = homeItems.firstOrNull()
        if (firstHome == null) {
            return Stage3Output(
                report =
                    StageReport(
                        STAGE_3,
                        StageStatus.SKIPPED,
                        elapsedMs = 0L,
                        metrics = mapOf("reason" to "no_home_items"),
                    ),
                primaryManga = null,
                primaryDetails = null,
            )
        }

        transport.clearTraces()
        val findings = mutableListOf<HealthFinding>()
        val metrics = LinkedHashMap<String, String>()
        val primaryManga = firstHome.toManga()
        val detailsRes = client.details(primaryManga)
        val traces = transport.snapshotTraces()
        findings += FailureClassifier.detectDomainDrift(STAGE_3, traces)

        val primaryDetails =
            when (detailsRes) {
                is AppResult.Success -> {
                    metrics["detailTitle"] = detailsRes.value.title.take(MAX_METRIC_LEN)
                    metrics["chaptersExtracted"] =
                        detailsRes.value.chapters.size
                            .toString()
                    detailsRes.value
                }
                is AppResult.Failure -> {
                    findings +=
                        FailureClassifier.classifyEngineFailure(
                            stage = STAGE_3,
                            error = detailsRes.error,
                            traces = traces,
                            extraChallengeMarkers = config.endpoints["details"]?.challengeMarkers.orEmpty(),
                        )
                    null
                }
            }

        // Also check featured[0] when it lives on a distinct host from home[0].
        val firstFeatured = featuredItems.firstOrNull()
        val homeHost = CanonicalUrlNormalizer.extractOrigin(primaryManga.url)?.host
        val featuredHost =
            firstFeatured?.let {
                CanonicalUrlNormalizer.extractOrigin(it.url)?.host
            }
        val distinctFeatured =
            firstFeatured?.takeIf { homeHost != null && featuredHost != null && homeHost != featuredHost }
        if (distinctFeatured != null) {
            val featRes = client.details(distinctFeatured.toManga())
            metrics["featuredHostDetailsOk"] = (featRes is AppResult.Success).toString()
        }

        if (primaryDetails != null) {
            val persistence = RoomPersistenceSimulator.verifyStage3Persistence(config, primaryDetails)
            metrics["canonicalKey"] = persistence.canonicalKey.take(MAX_METRIC_LEN)
            metrics["roomOldDomainO1"] = persistence.oldDomainResolvedO1.toString()
            metrics["roomFkViolations"] = persistence.foreignKeyViolations.toString()
            if (!persistence.ok) {
                findings +=
                    HealthFinding(
                        stage = STAGE_3,
                        code = DiagnosticCode.PERSISTENCE_CONSTRAINT_ERROR,
                        message = "Room v18 persistence simulation failed: ${persistence.errorMessage}",
                        url = primaryDetails.url,
                    )
            }
        }

        val report =
            StageReport(
                stage = STAGE_3,
                status = FailureClassifier.aggregateStatus(findings),
                elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
                metrics = metrics,
                findings = findings,
                traces = transport.snapshotTraces().take(MAX_TRACES_PER_STAGE),
            )
        return Stage3Output(report, primaryManga, primaryDetails)
    }

    @Suppress("LongMethod")
    private fun runStage4ChaptersIntegrity(
        details: MangaDetails?,
        stage3Traces: List<ProbeTrace>,
    ): StageReport {
        val startedNs = System.nanoTime()
        if (details == null) {
            return StageReport(STAGE_4, StageStatus.SKIPPED, elapsedMs = 0L, metrics = mapOf("reason" to "no_details"))
        }
        val findings = mutableListOf<HealthFinding>()
        val metrics = LinkedHashMap<String, String>()
        val chapters = details.chapters
        metrics["chapterCount"] = chapters.size.toString()
        metrics["detailsHttpCalls"] = stage3Traces.size.toString()

        if (chapters.isEmpty()) {
            findings +=
                HealthFinding(
                    stage = STAGE_4,
                    code = DiagnosticCode.PARSER_EMPTY,
                    message = "Details returned 0 chapters for '${details.title}'",
                    url = details.url,
                )
        } else {
            val unnavigable = chapters.filter { !isNavigableChapterUrl(it.url) }
            if (unnavigable.isNotEmpty()) {
                findings +=
                    HealthFinding(
                        stage = STAGE_4,
                        code = DiagnosticCode.CHAPTER_URL_UNNAVIGABLE,
                        message =
                            "${unnavigable.size}/${chapters.size} chapter URLs are unnavigable " +
                                "(sample='${unnavigable.first().url}')",
                        url = unnavigable.first().url,
                    )
            }
            val uniqueUrls = chapters.map { it.url }.toSet().size
            val duplicateRatio = (chapters.size - uniqueUrls).toDouble() / chapters.size.toDouble()
            metrics["duplicateRatioPct"] = "%.1f".format(duplicateRatio * PERCENT_SCALE)
            if (duplicateRatio >= MAX_DUPLICATE_RATIO) {
                findings +=
                    HealthFinding(
                        stage = STAGE_4,
                        code = DiagnosticCode.CHAPTER_ORDER_INVALID,
                        message = "Chapter duplicate ratio ${"%.1f".format(duplicateRatio * PERCENT_SCALE)}% >= 10%",
                        url = details.url,
                    )
            }
            if (!isMonotonicChapterOrderSane(chapters)) {
                findings +=
                    HealthFinding(
                        stage = STAGE_4,
                        code = DiagnosticCode.CHAPTER_ORDER_INVALID,
                        message = "Chapter numbering fails monotonic order sanity check",
                        url = details.url,
                    )
            }
        }

        return StageReport(
            stage = STAGE_4,
            status = FailureClassifier.aggregateStatus(findings),
            elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
            metrics = metrics,
            findings = findings,
        )
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private suspend fun runStage5PagesAndCdn(
        config: SourceConfig,
        client: GenericSourceClient,
        manga: Manga?,
        details: MangaDetails?,
    ): Stage5Output {
        val startedNs = System.nanoTime()
        val chapters = details?.chapters.orEmpty()
        if (manga == null || chapters.isEmpty()) {
            return Stage5Output(
                StageReport(STAGE_5, StageStatus.SKIPPED, elapsedMs = 0L, metrics = mapOf("reason" to "no_chapters")),
                emptySet(),
            )
        }

        transport.clearTraces()
        val findings = mutableListOf<HealthFinding>()
        val metrics = LinkedHashMap<String, String>()
        val sampledChapters = selectChaptersToSample(chapters)
        metrics["chaptersSampled"] = sampledChapters.size.toString()

        val allPages = mutableListOf<Page>()
        val primaryPages = mutableListOf<Page>()
        val isEncryptedPages = config.endpoints["pages"]?.format == DILAR_ENCRYPTED_FORMAT

        sampledChapters.forEachIndexed { idx, chapter ->
            val beforeCount = transport.snapshotTraces().size
            val result = client.pages(manga, chapter).first()
            val chapterTraces = transport.snapshotTraces().drop(beforeCount)
            when (result) {
                is AppResult.Success -> {
                    val pages = result.value
                    val rawHtml =
                        transport.rawBodyFor(chapter.url)
                            ?: chapterTraces.lastOrNull()?.let { transport.rawBodyFor(it.url) }
                    if (FailureClassifier.detectSinglePageLazyLoad(pages.size, rawHtml)) {
                        findings +=
                            HealthFinding(
                                stage = STAGE_5,
                                code = DiagnosticCode.SINGLE_PAGE_LAZY_LOAD,
                                message =
                                    "Extracted only ${pages.size} page(s) for '${chapter.name}', " +
                                        "but raw HTML contains multiple reader/lazy-loaded <img> tags",
                                url = chapter.url,
                            )
                    } else if (pages.isEmpty()) {
                        findings +=
                            emptyResultFinding(
                                STAGE_5,
                                "Chapter '${chapter.name}' returned 0 pages",
                                chapterTraces,
                                config,
                                "pages",
                            )
                    }
                    if (idx == 0) primaryPages += pages
                    allPages += pages
                }
                is AppResult.Failure -> {
                    findings +=
                        FailureClassifier.classifyEngineFailure(
                            stage = STAGE_5,
                            error = result.error,
                            traces = chapterTraces,
                            isEncryptedEndpoint = isEncryptedPages,
                            extraChallengeMarkers = config.endpoints["pages"]?.challengeMarkers.orEmpty(),
                        )
                }
            }
        }

        val cdnHosts =
            allPages
                .mapNotNull { CanonicalUrlNormalizer.extractOrigin(it.url)?.host }
                .toCollection(LinkedHashSet())
        metrics["totalPagesDiscovered"] = allPages.size.toString()
        metrics["cdnShardsDiscovered"] = cdnHosts.size.toString()

        val pagesToFetch = selectPagesToVerify(primaryPages, allPages)
        metrics["pagesVerified"] = pagesToFetch.size.toString()

        val imageTraces = mutableListOf<ProbeTrace>()
        var pagesOk = 0
        for (page in pagesToFetch) {
            val effectiveHeaders = imageVerifier.filterPageHeaders(config, page.url, page.headers, hostTrust)
            val res =
                imageVerifier.verifyImage(
                    ImageVerifyRequest(
                        stage = STAGE_5,
                        url = page.url,
                        effectiveHeaders = effectiveHeaders,
                        config = config,
                        isCover = false,
                        hostTrust = hostTrust,
                    ),
                )
            imageTraces += res.traces
            if (res.ok) {
                pagesOk++
            } else if (res.finding != null) {
                findings += res.finding
            }
        }
        metrics["pagesOk"] = pagesOk.toString()

        val report =
            StageReport(
                stage = STAGE_5,
                status = FailureClassifier.aggregateStatus(findings),
                elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
                metrics = metrics,
                findings = findings,
                traces = (transport.snapshotTraces() + imageTraces).take(MAX_TRACES_PER_STAGE),
            )
        return Stage5Output(report, cdnHosts)
    }

    private fun selectChaptersToSample(chapters: List<Chapter>): List<Chapter> {
        val selected = LinkedHashMap<String, Chapter>()
        chapters.firstOrNull()?.let { selected[it.url] = it }
        if (chapters.size >= MIDDLE_CHAPTER_THRESHOLD) {
            val middle = chapters[chapters.size / 2]
            selected[middle.url] = middle
        }
        if (chapters.size >= 2) {
            val last = chapters.last()
            selected[last.url] = last
        }
        return selected.values.toList()
    }

    private fun selectPagesToVerify(
        primaryPages: List<Page>,
        allPages: List<Page>,
    ): List<Page> {
        val chosen = LinkedHashMap<String, Page>()
        val seenOrigins = mutableSetOf<String>()
        for (page in allPages) {
            val origin = CanonicalUrlNormalizer.extractOrigin(page.url)?.toOriginHeaderValue() ?: page.url
            if (seenOrigins.add(origin)) {
                chosen[page.url] = page
            }
        }
        if (primaryPages.isNotEmpty()) {
            chosen[primaryPages.first().url] = primaryPages.first()
            chosen[primaryPages[primaryPages.size / 2].url] = primaryPages[primaryPages.size / 2]
            chosen[primaryPages.last().url] = primaryPages.last()
        }
        return chosen.values.take(MAX_PAGES_TO_VERIFY)
    }

    private fun deriveSearchKeyword(
        config: SourceConfig,
        homeItems: List<HomeFeedItem>,
    ): String {
        val fromTitle =
            homeItems
                .firstOrNull()
                ?.title
                ?.split(Regex("[\\s:()\\-_/]+"))
                ?.firstOrNull { token -> token.length >= MIN_KEYWORD_LEN && token.any(Char::isLetter) }
        return fromTitle ?: if (config.language.contains("AR", ignoreCase = true)) "ال" else "one"
    }

    private fun isNavigableChapterUrl(url: String): Boolean {
        val trimmed = url.trim()
        val isHttp = trimmed.startsWith("http://") || trimmed.startsWith("https://")
        val hasInvalidTokens = '#' in trimmed || '{' in trimmed || '}' in trimmed
        return isHttp && !hasInvalidTokens && CanonicalUrlNormalizer.extractOrigin(trimmed) != null
    }

    @Suppress("ReturnCount")
    private fun isMonotonicChapterOrderSane(chapters: List<Chapter>): Boolean {
        val numbers = chapters.mapNotNull { parseChapterNumber(it.number) ?: parseChapterNumber(it.name) }
        if (numbers.size < MIN_ORDER_CHECK_COUNT) return true
        var ascending = 0
        var descending = 0
        var pairs = 0
        for (i in 0 until numbers.lastIndex) {
            val diff = numbers[i + 1] - numbers[i]
            if (diff == 0.0) continue
            pairs++
            if (diff > 0.0) ascending++ else descending++
        }
        if (pairs == 0) return true
        val dominant = maxOf(ascending, descending).toDouble() / pairs.toDouble()
        return dominant >= MIN_MONOTONIC_RATIO
    }

    private fun parseChapterNumber(raw: String): Double? = CHAPTER_NUMBER_REGEX.find(raw)?.value?.toDoubleOrNull()

    private fun emptyResultFinding(
        stage: String,
        message: String,
        traces: List<ProbeTrace>,
        config: SourceConfig,
        verb: String,
    ): HealthFinding {
        val markers = config.endpoints[verb]?.challengeMarkers.orEmpty()
        val cfTrace = traces.lastOrNull { FailureClassifier.isCloudflareChallenge(it, markers) }
        return if (cfTrace != null) {
            HealthFinding(
                stage = stage,
                code = DiagnosticCode.CF_CHALLENGE,
                message = "Cloudflare challenge blocked $verb (HTTP ${cfTrace.status})",
                url = cfTrace.url,
                status = cfTrace.status,
            )
        } else {
            HealthFinding(
                stage = stage,
                code = DiagnosticCode.PARSER_EMPTY,
                message = message,
                url = traces.lastOrNull()?.url,
                status = traces.lastOrNull()?.status,
            )
        }
    }

    @Suppress("ReturnCount")
    private fun buildHarvestedSample(
        config: SourceConfig,
        manga: Manga?,
        details: MangaDetails?,
    ): HarvestedWorkSample? {
        val ch = details?.chapters?.firstOrNull() ?: return null
        val target = manga ?: return null
        return HarvestedWorkSample(
            api = config.api,
            language = config.language,
            baseUrl = config.baseUrl,
            imageBase = config.imageBase.ifBlank { config.baseUrl },
            previousHosts = config.previousHosts,
            identityHosts = config.identityHosts,
            title = details.title.ifBlank { target.title },
            mangaUrl = details.url.ifBlank { target.url },
            coverUrl = details.coverUrl.ifBlank { target.coverUrl },
            chapterTitle = ch.name.ifBlank { ch.number },
            chapterNumber = ch.number.ifBlank { "1" },
            chapterUrl = ch.url,
        )
    }

    private fun HomeFeedItem.toManga(): Manga =
        Manga(
            api = api,
            language = language,
            title = title,
            url = url,
            coverUrl = coverUrl,
            rating = rating,
            genres = genres,
        )

    private fun FeaturedManga.toManga(): Manga =
        Manga(
            api = api,
            language = language,
            title = title,
            url = url,
            coverUrl = coverUrl,
            rating = null,
            genres = emptyList(),
        )

    private data class Stage1Output(
        val report: StageReport,
        val homeItems: List<HomeFeedItem>,
        val featuredItems: List<FeaturedManga>,
    )

    private data class Stage3Output(
        val report: StageReport,
        val primaryManga: Manga?,
        val primaryDetails: MangaDetails?,
    )

    private data class Stage5Output(
        val report: StageReport,
        val cdnHosts: Set<String>,
    )

    private class StaticActiveSourceCatalogProvider(
        private val document: SourceConfigDocument,
    ) : ActiveSourceCatalogProvider {
        override val activeDocument: StateFlow<SourceConfigDocument> = MutableStateFlow(document)

        override fun currentDocument(): SourceConfigDocument = document

        override fun originFor(api: String): ExternalSourceProvenance? = null
    }

    private object EmptyHeaderStore : HeaderStore {
        override suspend fun headersFor(api: String): Map<String, String> = emptyMap()

        override suspend fun save(
            api: String,
            headers: Map<String, String>,
        ) = Unit
    }

    companion object {
        const val STAGE_1 = "Stage 1: Home/Featured/Covers"
        const val STAGE_2 = "Stage 2: Search/Filters"
        const val STAGE_3 = "Stage 3: Details/Room v18"
        const val STAGE_4 = "Stage 4: Chapters Integrity"
        const val STAGE_5 = "Stage 5: Pages/CDN/Headers"
        private const val DILAR_ENCRYPTED_FORMAT = "dilar-ecies-v16"
        private const val HOME_COVER_SAMPLE = 5
        private const val FEATURED_COVER_SAMPLE = 2
        private const val DUPLICATE_COVER_THRESHOLD = 2
        private const val MIDDLE_CHAPTER_THRESHOLD = 10
        private const val MAX_PAGES_TO_VERIFY = 12
        private const val MAX_TRACES_PER_STAGE = 24
        private const val MAX_METRIC_LEN = 80
        private const val MIN_KEYWORD_LEN = 3
        private const val MAX_DUPLICATE_RATIO = 0.10
        private const val PERCENT_SCALE = 100.0
        private const val MIN_ORDER_CHECK_COUNT = 5
        private const val MIN_MONOTONIC_RATIO = 0.60
        private val CHAPTER_NUMBER_REGEX = Regex("\\d+(?:\\.\\d+)?")
    }
}
