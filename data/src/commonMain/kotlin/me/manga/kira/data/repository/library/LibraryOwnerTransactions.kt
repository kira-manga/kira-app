package me.manga.kira.data.repository.library

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import me.manga.kira.data.identity.SourceCanonicalIdentity
import me.manga.kira.data.identity.SourceIdentityDescriptor
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.data.local.MangaWriteTransaction
import me.manga.kira.data.local.dao.MangaDao

/**
 * Coordinates library writer transactions and host-independent canonical key resolution.
 * Read paths observe indexed Room queries directly without entering a writer transaction.
 */
class LibraryOwnerTransactions(
    private val transactions: MangaWriteTransaction,
    private val identityProvider: SourceIdentityProvider,
    internal val mangaDao: MangaDao,
) {
    internal suspend fun <T> write(block: suspend LibraryOwnerSession.() -> T): T =
        transactions.write {
            LibraryOwnerSession(mangaDao, identityProvider).block()
        }

    internal fun canonicalKey(
        api: String,
        rawUrl: String,
    ): String = SourceCanonicalIdentity.canonicalKey(api, rawUrl, identityProvider)

    internal fun descriptorFor(api: String): SourceIdentityDescriptor? = identityProvider.descriptorFor(api)

    internal fun invalidations(): Flow<Unit> =
        combine(
            mangaDao.getAllSavedMangaFlow(),
            mangaDao.getAllChapterMetricsFlow(),
        ) { _, _ -> Unit }
}
