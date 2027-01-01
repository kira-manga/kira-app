package me.manga.kira.sources.runtime

import me.manga.kira.core.result.AppResult
import me.manga.kira.data.download.selection.DownloadCatalogAdmission
import me.manga.kira.platform.download.DownloadOperationExclusion
import me.manga.kira.sources.config.SourceSelectionBootstrap

/**
 * Lightweight download admission backed by [SourceSelectionBootstrap] and
 * [DownloadOperationExclusion]. Domain moves no longer block or conflict with active downloads.
 */
class RoomDownloadCatalogAdmission(
    private val bootstrap: SourceSelectionBootstrap,
    private val operations: DownloadOperationExclusion,
) : DownloadCatalogAdmission {
    override suspend fun prepareLocal(): AppResult<Unit> = bootstrap.prepareLocal()

    override suspend fun <T> withAdmittedOperation(block: suspend (DownloadOperationExclusion.Operation) -> T): T =
        operations.withOperation(block)
}
