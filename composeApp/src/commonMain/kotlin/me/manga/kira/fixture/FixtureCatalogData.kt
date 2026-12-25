@file:Suppress("LongMethod", "MagicNumber", "TooManyFunctions")

package me.manga.kira.fixture

import kotlinx.datetime.LocalDate
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.filters.FilterControlType
import me.manga.kira.domain.model.filters.FilterOption
import me.manga.kira.domain.model.filters.SourceFilter
import me.manga.kira.domain.model.home.FeaturedManga
import me.manga.kira.domain.model.home.HomeChapterRef
import me.manga.kira.domain.model.home.HomeFeedItem
import me.manga.kira.sources.contracts.model.FilterDefinition
import me.manga.kira.sources.contracts.model.FilterOptionSpec
import me.manga.kira.sources.contracts.model.FilterRequestSpec
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument

/**
 * Deterministic offline fixture catalog: 3 sources (EN working, AR working, EN maintenance),
 * 6 library manga (including EN, AR, and an Adult-tagged title), 12 chapters, and an offline
 * error-probe URL so every screen, sheet, dialog, empty state, and error dialog is reachable.
 */
internal object FixtureCatalogData {
    const val API_EN = "fixture_en"
    const val API_AR = "fixture_ar"
    const val API_MAINT = "fixture_maint"

    const val BASE_URL_EN = "https://fixture-en.kira.invalid"
    const val BASE_URL_AR = "https://fixture-ar.kira.invalid"
    const val BASE_URL_MAINT = "https://fixture-maint.kira.invalid"

    const val ERROR_PROBE_URL = "$BASE_URL_EN/manga/error-probe"
    const val PRIMARY_EN_MANGA_URL = "$BASE_URL_EN/manga/crimson-blade"
    const val PRIMARY_AR_MANGA_URL = "$BASE_URL_AR/manga/crimson-dawn"
    const val ADULT_MANGA_URL = "$BASE_URL_EN/manga/shadow-covenant"

    val enFilters: List<SourceFilter> =
        listOf(
            SourceFilter(
                id = "genres",
                label = "Genres",
                type = FilterControlType.MULTISELECT,
                options =
                    listOf(
                        FilterOption("action", "Action"),
                        FilterOption("fantasy", "Fantasy"),
                        FilterOption("scifi", "Sci-Fi"),
                        FilterOption("mystery", "Mystery"),
                        FilterOption("slice", "Slice of Life"),
                    ),
            ),
            SourceFilter(
                id = "status",
                label = "Status",
                type = FilterControlType.SELECT,
                options =
                    listOf(
                        FilterOption("all", "All"),
                        FilterOption("ongoing", "Ongoing"),
                        FilterOption("completed", "Completed"),
                    ),
                defaultValues = listOf("all"),
            ),
            SourceFilter(
                id = "sort",
                label = "Sort",
                type = FilterControlType.SELECT,
                options =
                    listOf(
                        FilterOption("latest", "Latest"),
                        FilterOption("popular", "Popular"),
                        FilterOption("rating", "Top Rated"),
                        FilterOption("alpha", "A–Z"),
                    ),
                defaultValues = listOf("latest"),
            ),
            SourceFilter(
                id = "author",
                label = "Author",
                type = FilterControlType.TEXT,
            ),
        )

    val arFilters: List<SourceFilter> =
        listOf(
            SourceFilter(
                id = "genres",
                label = "التصنيفات",
                type = FilterControlType.MULTISELECT,
                options =
                    listOf(
                        FilterOption("action", "أكشن"),
                        FilterOption("fantasy", "فانتازيا"),
                        FilterOption("scifi", "خيال علمي"),
                        FilterOption("adventure", "مغامرة"),
                    ),
            ),
            SourceFilter(
                id = "status",
                label = "الحالة",
                type = FilterControlType.SELECT,
                options =
                    listOf(
                        FilterOption("all", "الكل"),
                        FilterOption("ongoing", "مستمرة"),
                        FilterOption("completed", "مكتملة"),
                    ),
                defaultValues = listOf("all"),
            ),
            SourceFilter(
                id = "sort",
                label = "الترتيب",
                type = FilterControlType.SELECT,
                options =
                    listOf(
                        FilterOption("latest", "الأحدث"),
                        FilterOption("popular", "الأكثر شعبية"),
                    ),
                defaultValues = listOf("latest"),
            ),
        )

    fun descriptors(): List<RuntimeSourceDescriptor> =
        listOf(
            RuntimeSourceDescriptor(
                api = API_EN,
                displayName = "Kira Fixture EN",
                language = "(EN)",
                engine = RuntimeSourceDescriptor.ENGINE_GENERIC,
                baseUrl = BASE_URL_EN,
                priority = 1,
                enabledByDefault = true,
                siteState = "WORKING",
                lifecycle = "active",
                iconResourceKey = null,
                iconRemoteUrl = null,
                blacklistGenres = listOf("Adult", "Mature"),
                headers = emptyMap(),
                filters = enFilters,
                usesCapturedHeaders = false,
            ),
            RuntimeSourceDescriptor(
                api = API_AR,
                displayName = "كيرا العربي",
                language = "(AR)",
                engine = RuntimeSourceDescriptor.ENGINE_GENERIC,
                baseUrl = BASE_URL_AR,
                priority = 2,
                enabledByDefault = true,
                siteState = "WORKING",
                lifecycle = "active",
                iconResourceKey = null,
                iconRemoteUrl = null,
                blacklistGenres = listOf("Adult", "للبالغين"),
                headers = emptyMap(),
                filters = arFilters,
                usesCapturedHeaders = false,
            ),
            RuntimeSourceDescriptor(
                api = API_MAINT,
                displayName = "Fixture Maintenance",
                language = "(EN)",
                engine = RuntimeSourceDescriptor.ENGINE_GENERIC,
                baseUrl = BASE_URL_MAINT,
                priority = 3,
                enabledByDefault = true,
                siteState = "UNDER_MAINTENANCE",
                lifecycle = "active",
                iconResourceKey = null,
                iconRemoteUrl = null,
                blacklistGenres = emptyList(),
                headers = emptyMap(),
                filters = emptyList(),
                usesCapturedHeaders = false,
            ),
        )

    fun configDocument(): SourceConfigDocument =
        SourceConfigDocument(
            schemaVersion = 1,
            generatedAt = "2026-12-25T00:00:00Z",
            revision = 20_261_225L,
            sources =
                listOf(
                    SourceConfig(
                        api = API_EN,
                        language = "(EN)",
                        displayName = "Kira Fixture EN",
                        baseUrl = BASE_URL_EN,
                        enabled = true,
                        priority = 1,
                        engine = RuntimeSourceDescriptor.ENGINE_GENERIC,
                        siteState = "WORKING",
                        lifecycle = "active",
                        blacklistGenres = listOf("Adult", "Mature"),
                        filters = toFilterDefinitions(enFilters),
                        usesCapturedHeaders = false,
                    ),
                    SourceConfig(
                        api = API_AR,
                        language = "(AR)",
                        displayName = "كيرا العربي",
                        baseUrl = BASE_URL_AR,
                        enabled = true,
                        priority = 2,
                        engine = RuntimeSourceDescriptor.ENGINE_GENERIC,
                        siteState = "WORKING",
                        lifecycle = "active",
                        blacklistGenres = listOf("Adult", "للبالغين"),
                        filters = toFilterDefinitions(arFilters),
                        usesCapturedHeaders = false,
                    ),
                    SourceConfig(
                        api = API_MAINT,
                        language = "(EN)",
                        displayName = "Fixture Maintenance",
                        baseUrl = BASE_URL_MAINT,
                        enabled = true,
                        priority = 3,
                        engine = RuntimeSourceDescriptor.ENGINE_GENERIC,
                        siteState = "UNDER_MAINTENANCE",
                        lifecycle = "active",
                        usesCapturedHeaders = false,
                    ),
                ),
        )

    private fun toFilterDefinitions(filters: List<SourceFilter>): List<FilterDefinition> =
        filters.map { filter ->
            FilterDefinition(
                id = filter.id,
                label = filter.label,
                type =
                    when (filter.type) {
                        FilterControlType.MULTISELECT -> "multiselect"
                        FilterControlType.TOGGLE -> "toggle"
                        FilterControlType.TEXT -> "text"
                        FilterControlType.NUMBER -> "number"
                        FilterControlType.SELECT -> "select"
                    },
                options = filter.options.map { FilterOptionSpec(value = it.value, label = it.label) },
                default = filter.defaultValues.firstOrNull().orEmpty(),
                request = FilterRequestSpec(target = "query", param = filter.id),
            )
        }

    fun fixtureWorks(covers: List<String>): List<FixtureWork> =
        listOf(
            FixtureWork(
                api = API_EN,
                language = "en",
                title = "Crimson Blade Chronicles",
                url = PRIMARY_EN_MANGA_URL,
                coverUrl = covers[0],
                description =
                    "A wandering swordsmith uncovers an ancient lunar forge beneath the capital " +
                        "and joins an unlikely guild to restore balance across the nine realms.",
                author = "Haruki Takahashi",
                status = "Ongoing",
                rating = 9,
                genres = listOf("Action", "Fantasy", "Adventure"),
                isLiked = true,
                isWatchingNow = true,
                chapters =
                    listOf(
                        FixtureChapter(
                            number = "4",
                            name = "Echoes of the Forge",
                            url = "$PRIMARY_EN_MANGA_URL/ch-4",
                            date = LocalDate(2026, 12, 24),
                            isRead = false,
                            isNew = true,
                        ),
                        FixtureChapter(
                            number = "3",
                            name = "Lanterns Over Mist",
                            url = "$PRIMARY_EN_MANGA_URL/ch-3",
                            date = LocalDate(2026, 12, 21),
                            isRead = false,
                            isLooseDownload = true,
                        ),
                        FixtureChapter(
                            number = "2",
                            name = "The Obsidian Vow",
                            url = "$PRIMARY_EN_MANGA_URL/ch-2",
                            date = LocalDate(2026, 12, 18),
                            isRead = true,
                            isBookmarked = true,
                            isCbzDownload = true,
                        ),
                        FixtureChapter(
                            number = "1",
                            name = "Embers at Dawn",
                            url = "$PRIMARY_EN_MANGA_URL/ch-1",
                            date = LocalDate(2026, 12, 12),
                            isRead = true,
                        ),
                    ),
            ),
            FixtureWork(
                api = API_EN,
                language = "en",
                title = "Starlight Observatory",
                url = "$BASE_URL_EN/manga/starlight-observatory",
                coverUrl = covers[1],
                description =
                    "High in the alpine clouds, two young astronomers decode radio constellations " +
                        "that predict forgotten cities before sunrise.",
                author = "Mina Solberg",
                status = "Ongoing",
                rating = 8,
                genres = listOf("Sci-Fi", "Mystery"),
                isLiked = false,
                isWatchingNow = true,
                chapters =
                    listOf(
                        FixtureChapter(
                            number = "2",
                            name = "Signal 04: Borealis",
                            url = "$BASE_URL_EN/manga/starlight-observatory/ch-2",
                            date = LocalDate(2026, 12, 23),
                            isRead = false,
                            isNew = true,
                        ),
                        FixtureChapter(
                            number = "1",
                            name = "Glass Dome at Dusk",
                            url = "$BASE_URL_EN/manga/starlight-observatory/ch-1",
                            date = LocalDate(2026, 12, 15),
                            isRead = true,
                        ),
                    ),
            ),
            FixtureWork(
                api = API_EN,
                language = "en",
                title = "Midnight Ramen Club",
                url = "$BASE_URL_EN/manga/midnight-ramen-club",
                coverUrl = covers[2],
                description =
                    "After the last commuter train departs, a tiny cedar-wood noodle counter opens " +
                        "its curtains for illustrators, night-shift nurses, and weary travelers.",
                author = "Kenji Sato",
                status = "Completed",
                rating = 9,
                genres = listOf("Slice of Life", "Comedy"),
                isLiked = true,
                isWatchingNow = false,
                chapters =
                    listOf(
                        FixtureChapter(
                            number = "2",
                            name = "Yuzu Broth & Rain",
                            url = "$BASE_URL_EN/manga/midnight-ramen-club/ch-2",
                            date = LocalDate(2026, 12, 10),
                            isRead = true,
                        ),
                        FixtureChapter(
                            number = "1",
                            name = "First Bowl at 11 PM",
                            url = "$BASE_URL_EN/manga/midnight-ramen-club/ch-1",
                            date = LocalDate(2026, 12, 4),
                            isRead = true,
                        ),
                    ),
            ),
            FixtureWork(
                api = API_AR,
                language = "ar",
                title = "أسطورة الفجر القرمزي",
                url = PRIMARY_AR_MANGA_URL,
                coverUrl = covers[3],
                description =
                    "في مدينة تطفو فوق الغيوم الذهبية، ينطلق حدّاد شاب في رحلة لاستعادة نصل الفجر " +
                        "الأسطوري وحماية الأقاليم السبعة من عاصفة الظل.",
                author = "طارق المنصور",
                status = "مستمرة",
                rating = 9,
                genres = listOf("أكشن", "فانتازيا", "مغامرة"),
                isLiked = true,
                isWatchingNow = true,
                chapters =
                    listOf(
                        FixtureChapter(
                            number = "2",
                            name = "بوابة النور",
                            url = "$PRIMARY_AR_MANGA_URL/ch-2",
                            date = LocalDate(2026, 12, 24),
                            isRead = false,
                            isNew = true,
                        ),
                        FixtureChapter(
                            number = "1",
                            name = "شرارة البداية",
                            url = "$PRIMARY_AR_MANGA_URL/ch-1",
                            date = LocalDate(2026, 12, 19),
                            isRead = true,
                            isBookmarked = true,
                        ),
                    ),
            ),
            FixtureWork(
                api = API_AR,
                language = "ar",
                title = "حراس النجوم",
                url = "$BASE_URL_AR/manga/star-guardians",
                coverUrl = covers[4],
                description =
                    "فريق من المستكشفين يجوب المدارات البعيدة بحثاً عن خرائط سماوية قديمة تقودهم " +
                        "إلى مكتبة المجرة المفقودة.",
                author = "سلمى الحسن",
                status = "مكتملة",
                rating = 8,
                genres = listOf("خيال علمي", "مغامرة"),
                isLiked = false,
                isWatchingNow = false,
                chapters =
                    listOf(
                        FixtureChapter(
                            number = "1",
                            name = "المدار الأول",
                            url = "$BASE_URL_AR/manga/star-guardians/ch-1",
                            date = LocalDate(2026, 12, 16),
                            isRead = false,
                        ),
                    ),
            ),
            FixtureWork(
                api = API_EN,
                language = "en",
                title = "Shadow Covenant (18+)",
                url = ADULT_MANGA_URL,
                coverUrl = covers[5],
                description = "Fixture adult-tagged entry used strictly to exercise the content-block dialog.",
                author = "Fixture Author",
                status = "Ongoing",
                rating = 7,
                genres = listOf("Action", "Adult"),
                isLiked = false,
                isWatchingNow = false,
                chapters =
                    listOf(
                        FixtureChapter(
                            number = "1",
                            name = "Prologue",
                            url = "$ADULT_MANGA_URL/ch-1",
                            date = LocalDate(2026, 12, 20),
                            isRead = false,
                        ),
                    ),
            ),
        )

    fun toHomeFeedItem(work: FixtureWork): HomeFeedItem =
        HomeFeedItem(
            api = work.api,
            language = work.language,
            title = work.title,
            url = work.url,
            coverUrl = work.coverUrl,
            rating = work.rating,
            genres = work.genres,
            recentChapters =
                work.chapters.take(2).map { ch ->
                    HomeChapterRef(
                        number = ch.number,
                        url = ch.url,
                        isDownloaded = ch.isCbzDownload || ch.isLooseDownload,
                    )
                },
        )

    fun toFeaturedManga(work: FixtureWork): FeaturedManga =
        FeaturedManga(
            api = work.api,
            language = work.language,
            title = work.title,
            url = work.url,
            coverUrl = work.coverUrl,
        )

    fun toDetails(work: FixtureWork): MangaDetails =
        MangaDetails(
            api = work.api,
            language = work.language,
            title = work.title,
            url = work.url,
            coverUrl = work.coverUrl,
            description = work.description,
            author = work.author,
            rating = "${work.rating}.4 / 10",
            status = work.status,
            genres = work.genres,
            chapters =
                work.chapters.map { ch ->
                    Chapter(
                        number = ch.number,
                        name = ch.name,
                        url = ch.url,
                        date = ch.date,
                        isDownloaded = ch.isCbzDownload || ch.isLooseDownload,
                        isBookmarked = ch.isBookmarked,
                        isRead = ch.isRead,
                        isNew = ch.isNew,
                    )
                },
        )

    fun primaryWorkForLocale(
        locale: String,
        covers: List<String>,
    ): FixtureWork {
        val works = fixtureWorks(covers)
        return if (locale == UiFixtureConfig.LOCALE_AR) {
            works.first { it.url == PRIMARY_AR_MANGA_URL }
        } else {
            works.first { it.url == PRIMARY_EN_MANGA_URL }
        }
    }

    fun adultWork(covers: List<String>): FixtureWork =
        fixtureWorks(covers).first { it.url == ADULT_MANGA_URL }

    fun errorProbeManga(covers: List<String>): Manga =
        Manga(
            api = API_EN,
            language = "en",
            title = "Offline Error Probe",
            url = ERROR_PROBE_URL,
            coverUrl = covers.firstOrNull().orEmpty(),
            rating = null,
            genres = listOf("Action"),
        )

    data class FixtureWork(
        val api: String,
        val language: String,
        val title: String,
        val url: String,
        val coverUrl: String,
        val description: String,
        val author: String,
        val status: String,
        val rating: Int,
        val genres: List<String>,
        val isLiked: Boolean,
        val isWatchingNow: Boolean,
        val chapters: List<FixtureChapter>,
    )

    data class FixtureChapter(
        val number: String,
        val name: String,
        val url: String,
        val date: LocalDate,
        val isRead: Boolean = false,
        val isBookmarked: Boolean = false,
        val isNew: Boolean = false,
        val isCbzDownload: Boolean = false,
        val isLooseDownload: Boolean = false,
    )
}
