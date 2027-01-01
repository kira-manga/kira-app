package me.manga.kira.presentation.common.componants.images

import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import me.manga.kira.platform.cbz.BoundedFileHandleSliceSource
import me.manga.kira.platform.cbz.CbzPageRef
import me.manga.kira.platform.filesystem.AppFileSystem
import okio.Path.Companion.toPath
import okio.buffer

/**
 * Direct STORE CBZ Coil [Fetcher] that streams an exact `[offset, offset + size)` entry slice from
 * the `.cbz` archive straight into Coil without extracting pages to `cacheDir/cbz_extract/`.
 */
internal class CbzPageFetcher(
    private val ref: CbzPageRef,
    private val appFileSystem: AppFileSystem,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val fs = appFileSystem.fileSystem()
        val handle = fs.openReadOnly(ref.cbzPath.toPath())
        val sliceSource = BoundedFileHandleSliceSource(handle, ref.offset, ref.size)
        return SourceFetchResult(
            source = ImageSource(source = sliceSource.buffer(), fileSystem = fs),
            mimeType = ref.mimeType,
            dataSource = DataSource.DISK,
        )
    }

    class UriFactory(
        private val appFileSystem: AppFileSystem,
    ) : Fetcher.Factory<Uri> {
        override fun create(
            data: Uri,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher? {
            val ref = CbzPageRef.parseUri(data.toString()) ?: return null
            return CbzPageFetcher(ref, appFileSystem)
        }
    }

    class RefFactory(
        private val appFileSystem: AppFileSystem,
    ) : Fetcher.Factory<CbzPageRef> {
        override fun create(
            data: CbzPageRef,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher = CbzPageFetcher(data, appFileSystem)
    }
}
