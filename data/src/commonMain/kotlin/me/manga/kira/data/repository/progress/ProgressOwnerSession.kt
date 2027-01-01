package me.manga.kira.data.repository.progress

import me.manga.kira.data.identity.SourceCanonicalIdentity
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.data.local.entity.ReaderChapterStateEntity
import me.manga.kira.data.local.entity.ReaderWorkStateEntity
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.domain.model.identity.ChapterLocator
import me.manga.kira.domain.model.identity.ProgressHandle
import me.manga.kira.domain.model.identity.ProgressSnapshot
import me.manga.kira.domain.model.identity.SavedProgressOwner
import me.manga.kira.domain.model.identity.SavedWorkIdentity
import me.manga.kira.domain.model.identity.WorkLocator
import me.manga.kira.domain.model.progress.ProgressWriteResult

/** Transaction-local owner/anchor decisions using host-independent canonical keys. */
internal class ProgressOwnerSession(
    val storage: ProgressStorage,
    val identityProvider: SourceIdentityProvider,
) {
    private val saved = ProgressSavedOwners(storage.manga, storage.chapters, identityProvider)
    val anchors = ProgressAnchors(storage.progress, identityProvider)

    fun canonicalKey(
        api: String,
        rawUrl: String,
    ): String = SourceCanonicalIdentity.canonicalKey(api, rawUrl, identityProvider)

    suspend fun resolveWork(request: WorkLocator): ResolvedProgressWork {
        val anchor = anchors.work(request)
        val owner = saved.work(request)
        return ResolvedProgressWork(request, owner, anchor)
    }

    suspend fun resolveChapter(request: ChapterLocator): ResolvedProgressChapter {
        val work = resolveWork(request.work)
        val chapter = saved.chapter(work.saved, request)
        val anchor = work.anchor?.let { anchors.chapter(it, request.chapterUrl) }
        return ResolvedProgressChapter(request, work, chapter, anchor)
    }

    suspend fun beginSession(request: ChapterLocator): ProgressSnapshot {
        val resolved = resolveChapter(request)
        val current = anchors.ensure(resolved)
        val handle =
            ProgressHandle(
                resolved.destination,
                current.workGeneration,
                current.chapterGeneration,
                resolved.owner,
            )
        return ProgressSnapshot(handle, current.pageIndex)
    }

    suspend fun readPosition(request: ChapterLocator): Int? = anchors.read(resolveChapter(request))?.pageIndex

    suspend fun save(
        handle: ProgressHandle,
        pageIndex: Int,
    ): ProgressWriteResult {
        requireProgress(pageIndex >= 0, ProgressRejection.NEGATIVE_PAGE)
        val resolved = resolveChapter(handle.chapter)
        saved.validateRetained(handle, resolved.owner)
        val current = anchors.read(resolved)
        val generationMatches =
            current != null &&
                handle.workGeneration == current.workGeneration &&
                handle.chapterGeneration == current.chapterGeneration
        return if (generationMatches && storage.progress.savePosition(checkNotNull(current), pageIndex)) {
            ProgressWriteResult.WRITTEN
        } else {
            ProgressWriteResult.STALE
        }
    }

    suspend fun clearWork(request: WorkLocator) {
        val current = anchors.ensureWork(resolveWork(request))
        storage.progress.clearWork(current.api, current.workUrl, current.canonicalKey)
    }

    suspend fun clearChapter(request: ChapterLocator) {
        val resolved = resolveChapter(request)
        anchors.ensure(resolved)
        val target = resolved.destination
        val workKey = canonicalKey(target.work.api, target.work.url)
        val chapterKey = canonicalKey(target.work.api, target.chapterUrl)
        storage.progress.clearChapter(target.work.api, target.work.url, target.chapterUrl, workKey, chapterKey)
    }
}

internal data class ResolvedProgressWork(
    val requested: WorkLocator,
    val saved: SavedWorkIdentity?,
    val anchor: ReaderWorkStateEntity?,
) {
    val destination: WorkLocator
        get() = saved?.locator ?: anchor?.let { WorkLocator(it.api, it.workUrl) } ?: requested
}

internal data class ResolvedProgressChapter(
    val requested: ChapterLocator,
    val work: ResolvedProgressWork,
    val saved: SavedChapterEntity?,
    val anchor: ReaderChapterStateEntity?,
) {
    val destination: ChapterLocator
        get() = ChapterLocator(work.destination, saved?.url ?: anchor?.chapterUrl ?: requested.chapterUrl)

    val owner: SavedProgressOwner?
        get() = work.saved?.let { SavedProgressOwner(it, saved?.id) }
}
