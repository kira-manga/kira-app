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
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer

/**
 * Direct STORE CBZ Coil [Fetcher] that streams an exact `[offset, offset + size)` entry slice from
 * the `.cbz` archive straight into Coil without extracting pages to `cacheDir/cbz_extract/`.
 *
 * Fail-closed path confinement ensures `cbz://` URIs can NEVER read arbitrary local files outside
 * `appFileSystem.filesDir`, rejects `..` traversal and external symlinks, bounds encoded page size
 * to [MAX_ENCODED_PAGE_BYTES], and closes the `FileHandle` if slice validation/creation fails.
 */
internal class CbzPageFetcher(
    private val ref: CbzPageRef,
    private val appFileSystem: AppFileSystem,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        require(ref.offset >= 0L && ref.size > 0L && ref.size <= MAX_ENCODED_PAGE_BYTES) {
            "CBZ page slice bounds out of allowed range"
        }
        val canonicalTarget = resolveConfinedCbzPath(ref.cbzPath)
        val fs = appFileSystem.fileSystem()
        val handle = fs.openReadOnly(canonicalTarget)
        val sliceSource =
            @Suppress("TooGenericExceptionCaught")
            try {
                val fileSize = handle.size()
                require(ref.offset <= fileSize - ref.size) {
                    "CBZ page slice exceeds archive size"
                }
                BoundedFileHandleSliceSource(handle, ref.offset, ref.size)
            } catch (t: Throwable) {
                runCatching { handle.close() }
                throw t
            }
        return SourceFetchResult(
            source = ImageSource(source = sliceSource.buffer(), fileSystem = fs),
            mimeType = ref.mimeType,
            dataSource = DataSource.DISK,
        )
    }

    private fun resolveConfinedCbzPath(rawPath: String): Path {
        require(rawPath.isNotBlank()) { "CBZ path must not be blank" }
        val normalizedSeparators = rawPath.replace('\\', '/')
        require(normalizedSeparators.split('/').none { it == ".." }) {
            "CBZ path must not contain traversal segments"
        }
        val fs = appFileSystem.fileSystem()
        val root = fs.canonicalize(appFileSystem.filesDir)
        val candidate = rawPath.toPath(normalize = false)
        val canonicalTarget = fs.canonicalize(candidate)
        val rootPrefix = root.toString().trimEnd('/', '\\') + Path.DIRECTORY_SEPARATOR
        val targetStr = canonicalTarget.toString()
        require(targetStr != root.toString() && targetStr.startsWith(rootPrefix)) {
            "CBZ path escapes app files directory"
        }
        return canonicalTarget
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

    internal companion object {
        const val MAX_ENCODED_PAGE_BYTES: Long = 50L * 1024L * 1024L
    }
}
