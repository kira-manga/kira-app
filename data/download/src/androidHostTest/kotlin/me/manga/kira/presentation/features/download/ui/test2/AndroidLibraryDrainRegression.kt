package me.manga.kira.presentation.features.download.ui.test2

import me.manga.kira.core.dispatchers.DefaultDispatcherProvider
import me.manga.kira.data.identity.SourceIdentityDescriptor
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.data.local.MangaWriteTransaction
import me.manga.kira.data.local.RoomMangaWriteTransaction
import me.manga.kira.data.repository.LibraryRepositoryImpl
import me.manga.kira.data.repository.library.LibraryChapterWriter
import me.manga.kira.data.repository.library.LibraryMetadataWriter
import me.manga.kira.data.repository.library.LibraryOwnerTransactions
import me.manga.kira.data.repository.library.LibraryRemovalGuard
import me.manga.kira.data.repository.library.LibraryRemovalStorage
import me.manga.kira.data.repository.library.LibraryRemovalWriter
import me.manga.kira.data.repository.library.LibraryWriteDependencies
import me.manga.kira.data.repository.progress.ProgressStorage
import me.manga.kira.domain.model.identity.SavedWorkIdentity
import me.manga.kira.domain.model.identity.WorkLocator
import me.manga.kira.domain.service.FileService

/**
 * Lower-path regression composition only, NOT a production LibraryRemovalGuard or selection root.
 * The fixture explicitly owns one independently started real worker and a finite test identity descriptor.
 * It requests actual Android cancellation, joins that original worker, and only then acquires the
 * shared gate.
 */
internal class AndroidLibraryDrainRegression(fixture: DownloadWorkerCancellationFixture) {
    private val db = fixture.rows.db
    val owner = SavedWorkIdentity(
        fixture.rows.manga.id, WorkLocator(fixture.rows.manga.api, fixture.rows.manga.url),
    )
    private val writer = AndroidRemovalObservedWriter(RoomMangaWriteTransaction(db))
    private val identities = AndroidRemovalIdentityProvider()
    private val owners = LibraryOwnerTransactions(writer, identities, db.mangaDao())
    private val guard = AndroidRemovalOriginalWorkerGuard(fixture, owner, writer)
    private val progress = ProgressStorage(
        db.readerProgressDao(), db.mangaDao(), db.chapterDao(), db.backupDao(),
    )
    private val writes = LibraryWriteDependencies(
        owners = owners,
        libraryDao = db.libraryDeo(),
        metadata = LibraryMetadataWriter(db.mangaDao(), db.libraryDeo()),
        chapters = LibraryChapterWriter(db.libraryDeo()),
        removal = LibraryRemovalWriter(
            owners,
            LibraryRemovalStorage(db.libraryDeo(), progress, db.chapterDownloadingDao()),
            guard,
            FileService(fixture.storage.fileSystem),
            fixture.rows.artifacts.ownership,
        ),
    )
    val repository = LibraryRepositoryImpl(db.mangaDao(), writes, DefaultDispatcherProvider())
    val guardChecks: Int get() = guard.checks
    val snapshotReads: Int get() = identities.reads
    val exclusiveHeld: Boolean get() = guard.held
}

/** Observes entry into the real Room writer; it never supplies a replacement transaction result. */
private class AndroidRemovalObservedWriter(private val actual: MangaWriteTransaction) : MangaWriteTransaction {
    var insideWriter = false
        private set

    override suspend fun <T> write(block: suspend () -> T): T = actual.write {
        check(!insideWriter)
        insideWriter = true
        try { block() } finally { insideWriter = false }
    }
}

private class AndroidRemovalIdentityProvider : SourceIdentityProvider {
    private val descriptor = SourceIdentityDescriptor(FIXTURE_API, "https://example.test")
    var reads = 0
        private set

    override fun descriptorFor(api: String): SourceIdentityDescriptor? {
        reads++
        return descriptor.takeIf { it.api == api }
    }
}

/** Not an engine-free grant: every successful invocation waits for both original physical Jobs. */
private class AndroidRemovalOriginalWorkerGuard(
    private val fixture: DownloadWorkerCancellationFixture,
    private val owner: SavedWorkIdentity,
    private val writer: AndroidRemovalObservedWriter,
) : LibraryRemovalGuard {
    var held = false
        private set
    var checks = 0
        private set

    override suspend fun <T> withQuiescentWorks(owners: List<SavedWorkIdentity>, block: suspend () -> T): T {
        check(owners == listOf(owner) && !held && !writer.insideWriter)
        checkNotNull(fixture.worker.job) { "The original fixture worker must already be captured" }
        checkNotNull(fixture.producer.job) { "The original fixture producer must already be captured" }
        fixture.androidRepository().cancelAllDownloads()
        fixture.joinSuccessfulWorker()
        return fixture.rows.operations.withExclusive {
            check(!held)
            held = true
            try { block() } finally { held = false }
        }
    }

    override suspend fun checkInTransaction(owners: List<SavedWorkIdentity>) {
        check(writer.insideWriter && held && owners == listOf(owner))
        check(checkNotNull(fixture.worker.job).isCompleted && checkNotNull(fixture.producer.job).isCompleted)
        val current = checkNotNull(fixture.rows.db.mangaDao().getMangaById(owner.id))
        check(SavedWorkIdentity(current.id, WorkLocator(current.api, current.url)) == owner)
        check(fixture.rows.realDao.getActiveDownloadChapterIdsForManga(owner.id).isEmpty())
        checks++
    }
}
