package me.manga.kira.presentation.features.download.ui.test2

import me.manga.kira.core.cbz.OptimizedCbzManager
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.util.heap.DeviceTier
import me.manga.kira.domain.service.FileService
import me.manga.kira.platform.device.DeviceTierProbe
import me.manga.kira.platform.media.AndroidPageMediaInspector
import me.manga.kira.presentation.features.download.domain.ChapterDownloadArchive
import me.manga.kira.presentation.features.download.domain.ChapterDownloadPersistence
import me.manga.kira.presentation.features.download.domain.ChapterDownloadService
import me.manga.kira.presentation.features.download.domain.clean.PageDownloadTransfer
import me.manga.kira.presentation.features.library.domain.LibraryRepository

/** Keeps the existing five-argument App75 call and its default Android manager unchanged. */
internal fun fixtureDownloadService(
    storage: CancellationFixtureStorage,
    rows: DownloadWorkerCancellationRows,
    dao: DownloadWorkerCancellationDao,
    transport: CancellationPageTransport,
    sender: CompleteSendDispatcher,
): ChapterDownloadService {
    val inputs = CancellationFixtureServiceInputs(storage, rows, dao, transport, sender)
    return fixtureDownloadService(inputs)
}

internal fun fixtureDownloadService(
    inputs: CancellationFixtureServiceInputs,
    manager: OptimizedCbzManager = OptimizedCbzManager(inputs.storage.context, fixtureDeviceTier),
): ChapterDownloadService {
    val files = FileService(inputs.storage.fileSystem)
    val library =
        LibraryRepository(
            mangaDao = inputs.rows.db.mangaDao(),
            chapterDao = inputs.rows.db.chapterDao(),
            libraryDeo = inputs.rows.db.libraryDeo(),
            metadata = DownloadFixtureUnusedCoverMetadata,
            fileService = files,
        )
    return ChapterDownloadService(
        context = inputs.storage.context,
        persistence = ChapterDownloadPersistence(library, inputs.dao.notifications, inputs.dao, files),
        pageTransfer =
            PageDownloadTransfer(
                httpClient = inputs.transport.client,
                mediaInspector = AndroidPageMediaInspector(),
                hostTrust = SourceHostTrust { api, host -> api == FIXTURE_API && host == "example.test" },
            ),
        archive = ChapterDownloadArchive(manager, inputs.storage.settings),
        artifacts = inputs.rows.artifacts,
        downloadDispatcher = inputs.sender,
        pageConcurrency = 1,
    )
}

private val fixtureDeviceTier =
    object : DeviceTierProbe {
        override fun detect(): DeviceTier = DeviceTier.LOW
    }
