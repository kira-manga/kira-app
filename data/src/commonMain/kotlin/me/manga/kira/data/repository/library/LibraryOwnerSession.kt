package me.manga.kira.data.repository.library

import me.manga.kira.data.identity.SourceCanonicalIdentity
import me.manga.kira.data.identity.SourceIdentityDescriptor
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.data.local.dao.MangaDao
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.data.repository.progress.ProgressOwnerSession
import me.manga.kira.data.repository.progress.ProgressStorage
import me.manga.kira.domain.model.identity.SavedWorkIdentity
import me.manga.kira.domain.model.identity.WorkLocator
import me.manga.kira.domain.model.library.FetchedWorkDetails

/** Valid only within [LibraryOwnerTransactions.write]; resolves works by `(api, canonicalKey)`. */
internal class LibraryOwnerSession(
    private val mangaDao: MangaDao,
    rawIdentityProvider: SourceIdentityProvider,
) {
    private val descriptorCache = mutableMapOf<String, SourceIdentityDescriptor?>()

    val identityProvider: SourceIdentityProvider =
        SourceIdentityProvider { api ->
            if (api in descriptorCache) {
                descriptorCache[api]
            } else {
                rawIdentityProvider.descriptorFor(api).also { descriptorCache[api] = it }
            }
        }

    fun canonicalKey(
        api: String,
        rawUrl: String,
    ): String = SourceCanonicalIdentity.canonicalKey(api, rawUrl, identityProvider)

    suspend fun resolve(work: WorkLocator): SavedMangaEntity? {
        if (work.api.isBlank() || work.url.isBlank()) return null
        val key = canonicalKey(work.api, work.url)
        return mangaDao.getMangaByCanonicalKey(work.api, key)
    }

    suspend fun retain(owner: SavedWorkIdentity): SavedMangaEntity {
        val expectedKey = canonicalKey(owner.locator.api, owner.locator.url)
        val current = mangaDao.getMangaByCanonicalKey(owner.locator.api, expectedKey)
        requireLibraryWrite(
            current != null && current.id == owner.id,
            LibraryWriteRejection.OWNER_CONFLICT,
        )
        return checkNotNull(current)
    }

    /** Reuses this writer so generation clear and deletion commit atomically. */
    suspend fun clearWorkProgress(
        storage: ProgressStorage,
        work: WorkLocator,
    ) {
        ProgressOwnerSession(storage, identityProvider).clearWork(work)
    }

    suspend fun requireWorkProgressOwner(
        storage: ProgressStorage,
        work: WorkLocator,
    ) {
        ProgressOwnerSession(storage, identityProvider).resolveWork(work)
    }

    suspend fun acceptFetched(
        owner: SavedWorkIdentity,
        fetched: FetchedWorkDetails,
    ): SavedMangaEntity {
        val current = retain(owner)
        requireSameWork(fetched.requested, fetched.details.locator())
        requireOwner(current, resolve(fetched.requested))
        requireOwner(current, resolve(fetched.details.locator()))
        return current
    }

    suspend fun prepareAdd(fetched: FetchedWorkDetails): SavedMangaEntity? {
        requireSameWork(fetched.requested, fetched.details.locator())
        val requested = resolve(fetched.requested)
        val returned = resolve(fetched.details.locator())
        requireLibraryWrite(requested?.id == returned?.id, LibraryWriteRejection.FETCHED_WORK_CHANGED)
        return requested
    }

    fun sameWork(
        first: WorkLocator,
        second: WorkLocator,
    ): Boolean =
        first.api == second.api &&
            canonicalKey(first.api, first.url) == canonicalKey(second.api, second.url)

    fun requireSameWork(
        first: WorkLocator,
        second: WorkLocator,
    ) {
        requireLibraryWrite(sameWork(first, second), LibraryWriteRejection.FETCHED_WORK_CHANGED)
    }

    fun requireOwner(
        expected: SavedMangaEntity,
        actual: SavedMangaEntity?,
    ) {
        requireLibraryWrite(expected.id == actual?.id, LibraryWriteRejection.FETCHED_WORK_CHANGED)
    }
}

private fun me.manga.kira.domain.model.MangaDetails.locator() = WorkLocator(api, url)
