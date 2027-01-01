package me.manga.kira.data.repository.progress

import me.manga.kira.data.identity.SourceCanonicalIdentity
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.data.local.dao.ReaderProgressDao
import me.manga.kira.data.local.dao.ReaderProgressSnapshot
import me.manga.kira.data.local.entity.ReaderChapterStateEntity
import me.manga.kira.data.local.entity.ReaderWorkStateEntity
import me.manga.kira.domain.model.identity.WorkLocator

/** Host-independent progress anchors keyed by `(api, canonicalKey)` and `(workId, canonicalKey)`. */
internal class ProgressAnchors(
    private val dao: ReaderProgressDao,
    private val identityProvider: SourceIdentityProvider,
) {
    suspend fun work(request: WorkLocator): ReaderWorkStateEntity? {
        if (request.api.isBlank() || request.url.isBlank()) return null
        val key = SourceCanonicalIdentity.canonicalKey(request.api, request.url, identityProvider)
        return dao.findWorkByCanonicalKey(request.api, key)
    }

    suspend fun chapter(
        work: ReaderWorkStateEntity,
        url: String,
    ): ReaderChapterStateEntity? {
        if (url.isBlank()) return null
        val key = SourceCanonicalIdentity.canonicalKey(work.api, url, identityProvider)
        return dao.findChapterByCanonicalKey(work.workId, key)
    }

    fun read(resolved: ResolvedProgressChapter): ReaderProgressSnapshot? {
        val work = resolved.work.anchor ?: return null
        val chapter = resolved.anchor ?: return null
        return ReaderProgressSnapshot(
            work.workId,
            chapter.chapterId,
            work.workGeneration,
            chapter.chapterGeneration,
            chapter.pageIndex,
        )
    }

    suspend fun ensureWork(resolved: ResolvedProgressWork): ReaderWorkStateEntity {
        val destination = resolved.destination
        val key = SourceCanonicalIdentity.canonicalKey(destination.api, destination.url, identityProvider)
        return dao.ensureWork(destination.api, destination.url, key)
    }

    suspend fun ensure(resolved: ResolvedProgressChapter): ReaderProgressSnapshot {
        val work = ensureWork(resolved.work)
        val destination = resolved.destination
        val chapterKey = SourceCanonicalIdentity.canonicalKey(work.api, destination.chapterUrl, identityProvider)
        return dao.ensureSnapshot(
            api = work.api,
            workUrl = work.workUrl,
            chapterUrl = destination.chapterUrl,
            workCanonicalKey = work.canonicalKey,
            chapterCanonicalKey = chapterKey,
        )
    }
}
