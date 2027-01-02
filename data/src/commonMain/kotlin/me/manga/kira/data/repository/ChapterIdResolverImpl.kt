package me.manga.kira.data.repository

import me.manga.kira.data.identity.SourceCanonicalIdentity
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.data.local.dao.ChapterDao
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.repository.ChapterIdResolver

/**
 * [ChapterIdResolver] strangler-fig delegate straight over the Room [ChapterDao]
 * `getChapterIdByUrl` query (over the `saved_chapters` table).
 *
 * Phase 7.x.details.downloadall. Single-line pass-through — the same `url` → `id` resolution
 * `ChapterBookmarkRepositoryImpl` (Phase 6.4.x.bookmark) and `MarkChapterReadRepositoryImpl`
 * (RS-3) perform. A `saved_chapters` row exists only once the chapter's manga is in the
 * library, so a `null` result means "not in-library" — the enqueue-all use case treats that as
 * "skip", preserving legacy "download all" semantics (only library-known chapters were
 * enqueued).
 *
 * Threading: Room suspend queries are main-safe (Room dispatches to its own executor), so — like
 * [ChapterBookmarkRepositoryImpl] / [MarkChapterReadRepositoryImpl] — no explicit dispatcher
 * pinning is needed here. The enqueue-all use case still pins its whole resolve+enqueue loop to a
 * background dispatcher per its own KDoc.
 */
class ChapterIdResolverImpl(
    private val chapterDao: ChapterDao,
    private val identityProvider: SourceIdentityProvider = SourceIdentityProvider { null },
) : ChapterIdResolver {
    override suspend fun resolveChapterId(
        manga: Manga,
        chapterUrl: String,
    ): Long? {
        val mangaKey = SourceCanonicalIdentity.canonicalKey(manga.api, manga.url, identityProvider)
        val chapterKey = SourceCanonicalIdentity.canonicalKey(manga.api, chapterUrl, identityProvider)
        return chapterDao.getChapterIdByCanonicalKey(manga.api, mangaKey, chapterKey)
            ?: chapterDao.getChapterIdByUrl(manga.url, chapterUrl)
    }

    override suspend fun resolveChapterIds(
        manga: Manga,
        chapterUrls: List<String>,
    ): Map<String, Long> {
        if (chapterUrls.isEmpty()) return emptyMap()
        val descriptor = identityProvider.descriptorFor(manga.api)
        val mangaKey = SourceCanonicalIdentity.canonicalKey(manga.api, manga.url, descriptor)
        val urlToKey =
            chapterUrls.associateWith { url ->
                SourceCanonicalIdentity.canonicalKey(manga.api, url, descriptor)
            }
        val byCanonicalKey =
            chapterDao.getChapterIdMapByCanonicalKeys(
                api = manga.api,
                mangaCanonicalKey = mangaKey,
                canonicalKeys = urlToKey.values.toList(),
            )
        val resolved = LinkedHashMap<String, Long>(chapterUrls.size)
        val unresolved = mutableListOf<String>()
        for (url in chapterUrls) {
            val id = byCanonicalKey[urlToKey.getValue(url)]
            if (id != null) {
                resolved[url] = id
            } else {
                unresolved += url
            }
        }
        if (unresolved.isNotEmpty()) {
            val byUrl = chapterDao.getChapterIdMapByUrls(manga.url, unresolved)
            for (url in unresolved) {
                byUrl[url]?.let { resolved[url] = it }
            }
        }
        return resolved
    }
}
