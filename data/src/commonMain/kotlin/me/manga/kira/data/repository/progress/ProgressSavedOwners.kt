package me.manga.kira.data.repository.progress

import me.manga.kira.data.identity.SourceCanonicalIdentity
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.data.local.dao.ChapterDao
import me.manga.kira.data.local.dao.MangaDao
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.data.mapper.savedIdentity
import me.manga.kira.domain.model.identity.ChapterLocator
import me.manga.kira.domain.model.identity.ProgressHandle
import me.manga.kira.domain.model.identity.SavedProgressOwner
import me.manga.kira.domain.model.identity.SavedWorkIdentity
import me.manga.kira.domain.model.identity.WorkLocator

internal class ProgressSavedOwners(
    private val manga: MangaDao,
    private val chapters: ChapterDao,
    private val identityProvider: SourceIdentityProvider,
) {
    suspend fun work(request: WorkLocator): SavedWorkIdentity? {
        if (request.api.isBlank() || request.url.isBlank()) return null
        val key = SourceCanonicalIdentity.canonicalKey(request.api, request.url, identityProvider)
        return manga.getMangaByCanonicalKey(request.api, key)?.savedIdentity()
    }

    suspend fun chapter(
        owner: SavedWorkIdentity?,
        request: ChapterLocator,
    ): SavedChapterEntity? {
        if (owner == null || request.chapterUrl.isBlank()) return null
        val key = SourceCanonicalIdentity.canonicalKey(owner.locator.api, request.chapterUrl, identityProvider)
        return chapters.getChapterByMangaAndCanonicalKey(owner.id, key)
    }

    fun validateRetained(
        handle: ProgressHandle,
        current: SavedProgressOwner?,
    ) {
        val retained = handle.retainedOwner ?: return
        if (current == null || retained.work.id != current.work.id) throw StaleProgressHandle()
        val retainedKey =
            SourceCanonicalIdentity.canonicalKey(retained.work.locator.api, retained.work.locator.url, identityProvider)
        val handleKey =
            SourceCanonicalIdentity.canonicalKey(handle.chapter.work.api, handle.chapter.work.url, identityProvider)
        val currentKey =
            SourceCanonicalIdentity.canonicalKey(current.work.locator.api, current.work.locator.url, identityProvider)
        if (retained.work.locator.api != handle.chapter.work.api || retainedKey != handleKey) {
            throw StaleProgressHandle()
        }
        if (retained.work.locator.api != current.work.locator.api || retainedKey != currentKey) {
            throw StaleProgressHandle()
        }
        if (retained.chapterId != null && retained.chapterId != current.chapterId) {
            throw StaleProgressHandle()
        }
    }
}
