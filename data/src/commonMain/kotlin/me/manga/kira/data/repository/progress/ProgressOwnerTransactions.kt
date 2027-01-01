package me.manga.kira.data.repository.progress

import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.data.local.MangaWriteTransaction

/** Coordinates writer transactions for host-independent reader progress and backup merges. */
class ProgressOwnerTransactions(
    private val transactions: MangaWriteTransaction,
    internal val identityProvider: SourceIdentityProvider,
    private val storage: ProgressStorage,
) {
    internal suspend fun <T> write(block: suspend ProgressOwnerSession.() -> T): T =
        transactions.write {
            ProgressOwnerSession(storage, identityProvider).block()
        }
}
