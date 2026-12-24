package me.manga.kira.reader

import me.manga.kira.core.network.SourceRequestHeaderSanitizer
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.presentation.reader.ReaderFeedItem
import me.manga.kira.presentation.reader.ReaderState
import me.manga.kira.presentation.reader.buildReaderFeed

/** Session-local memoization; an empty append changes boundaries without changing any page list. */
internal class ReaderNativeFeedProjection {
    private var pages: List<Page>? = null
    private var pageChapters: List<String>? = null
    private var chapters: List<Chapter>? = null
    private var anchor: Chapter? = null
    private var skipped: Set<String>? = null
    private var trustedHosts: Set<String>? = null
    private var value = NativeReaderFeed(emptyList(), emptyList(), 0)

    fun project(
        state: ReaderState,
        trustedHosts: Set<String> = emptySet(),
    ): NativeReaderFeed {
        val sameLists = pages === state.pages && pageChapters === state.pageChapters && chapters === state.chapters
        val sameContext =
            anchor == state.chapter &&
                skipped == state.skippedChapterUrls &&
                this.trustedHosts == trustedHosts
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
        val samePages = pages === state.pages && this.trustedHosts == trustedHosts
        value =
            NativeReaderFeed(
                pages =
                    if (samePages) {
                        value.pages
                    } else {
                        state.pages.map { page ->
                            IosReaderPage(page.url, sanitizeHeaders(page.url, page.headers, trustedHosts))
                        }
                    },
                rows = feed.items.map { it.toNativeRow(trustedHosts) },
                revision = value.revision + 1,
            )
        pages = state.pages
        pageChapters = state.pageChapters
        chapters = state.chapters
        anchor = state.chapter
        skipped = state.skippedChapterUrls
        this.trustedHosts = trustedHosts
        return value
    }
}

internal data class NativeReaderFeed(
    val pages: List<IosReaderPage>,
    val rows: List<IosReaderFeedRow>,
    val revision: Int,
)

private fun sanitizeHeaders(
    url: String,
    headers: Map<String, String>,
    trustedHosts: Set<String>,
): Map<String, String> =
    SourceRequestHeaderSanitizer.sanitize(url, headers) { host ->
        SourceRequestHeaderSanitizer.isHostOwned(host, trustedHosts)
    }

private fun ReaderFeedItem.toNativeRow(trustedHosts: Set<String>): IosReaderFeedRow =
    when (this) {
        is ReaderFeedItem.Image ->
            IosReaderFeedRow(
                isBoundary = false,
                url = page.url,
                headers = sanitizeHeaders(page.url, page.headers, trustedHosts),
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
