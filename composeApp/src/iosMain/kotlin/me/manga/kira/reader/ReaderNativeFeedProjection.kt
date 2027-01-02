package me.manga.kira.reader

import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.network.SourceRequestHeaderSanitizer
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.presentation.reader.ReaderFeedItem
import me.manga.kira.presentation.reader.ReaderState
import me.manga.kira.presentation.reader.buildReaderFeed
import me.manga.kira.sources.runtime.mergeHeadersCaseInsensitive

/** Session-local memoization; an empty append changes boundaries without changing any page list. */
internal class ReaderNativeFeedProjection {
    private var pages: List<Page>? = null
    private var pageChapters: List<String>? = null
    private var chapters: List<Chapter>? = null
    private var anchor: Chapter? = null
    private var skipped: Set<String>? = null
    private var lastApi: String? = null
    private var lastHostTrust: SourceHostTrust? = null
    private var lastExtraHeaders: Map<String, String>? = null
    private var lastHeaderRefreshKey: Int = 0
    private var value = NativeReaderFeed(emptyList(), emptyList(), 0)

    fun project(
        state: ReaderState,
        api: String = state.manga?.api.orEmpty(),
        hostTrust: SourceHostTrust = UNTRUSTED_HOST_TRUST,
        extraHeaders: Map<String, String> = emptyMap(),
        headerRefreshKey: Int = 0,
    ): NativeReaderFeed {
        val sameLists = pages === state.pages && pageChapters === state.pageChapters && chapters === state.chapters
        val sameHeadersContext =
            lastApi == api &&
                lastHostTrust === hostTrust &&
                lastExtraHeaders == extraHeaders &&
                lastHeaderRefreshKey == headerRefreshKey
        val sameContext =
            anchor == state.chapter &&
                skipped == state.skippedChapterUrls &&
                sameHeadersContext
        if (sameLists && sameContext) {
            return value
        }
        val feed =
            buildReaderFeed(
                state.pages,
                state.pageChapters,
                state.chapters,
                state.chapter,
                state.skippedChapterUrls,
            )
        val samePages = pages === state.pages && sameHeadersContext
        value =
            NativeReaderFeed(
                pages =
                    if (samePages) {
                        value.pages
                    } else {
                        state.pages.map { page ->
                            IosReaderPage(
                                url = page.url,
                                headers = sanitizePageHeaders(api, page.url, page.headers, extraHeaders, hostTrust),
                            )
                        }
                    },
                rows = feed.items.map { it.toNativeRow(api, extraHeaders, hostTrust) },
                revision = value.revision + 1,
            )
        pages = state.pages
        pageChapters = state.pageChapters
        chapters = state.chapters
        anchor = state.chapter
        skipped = state.skippedChapterUrls
        lastApi = api
        lastHostTrust = hostTrust
        lastExtraHeaders = extraHeaders
        lastHeaderRefreshKey = headerRefreshKey
        return value
    }

    private companion object {
        val UNTRUSTED_HOST_TRUST = SourceHostTrust { _, _ -> false }
    }
}

internal data class NativeReaderFeed(
    val pages: List<IosReaderPage>,
    val rows: List<IosReaderFeedRow>,
    val revision: Int,
)

private fun sanitizePageHeaders(
    api: String,
    url: String,
    pageHeaders: Map<String, String>,
    extraHeaders: Map<String, String>,
    hostTrust: SourceHostTrust,
): Map<String, String> {
    val merged = mergeHeadersCaseInsensitive(pageHeaders, extraHeaders)
    return SourceRequestHeaderSanitizer.sanitizeForApi(
        api = api.takeIf { it.isNotBlank() },
        url = url,
        headers = merged,
        hostTrust = hostTrust,
    )
}

private fun ReaderFeedItem.toNativeRow(
    api: String,
    extraHeaders: Map<String, String>,
    hostTrust: SourceHostTrust,
): IosReaderFeedRow =
    when (this) {
        is ReaderFeedItem.Image ->
            IosReaderFeedRow(
                isBoundary = false,
                url = page.url,
                headers = sanitizePageHeaders(api, page.url, page.headers, extraHeaders, hostTrust),
                pageIndex = pageIndex,
                finishedLabel = "",
                nextLabel = null,
            )
        is ReaderFeedItem.Boundary ->
            IosReaderFeedRow(
                isBoundary = true,
                url = "",
                headers = emptyMap(),
                pageIndex = -1,
                finishedLabel = finishedChapter?.let { it.name.ifBlank { it.number } }.orEmpty(),
                nextLabel = nextChapter?.let { it.name.ifBlank { it.number } },
            )
    }
