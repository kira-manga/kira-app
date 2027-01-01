package me.manga.kira.presentation.common.componants.images

import coil3.ImageLoader
import me.manga.kira.core.cache.ImageCacheClearer
import me.manga.kira.core.util.runCatchingCancellable
import me.manga.kira.data.storage.OrphanStorageGc
import me.manga.kira.platform.filesystem.AppFileSystem
import kotlin.concurrent.Volatile

/**
 * Explicit API-level image cache clearer replacing the legacy `clearFilesLargerThan1MB()` walk.
 *
 * Clears Coil's live disk + memory caches via Coil's own APIs, then removes ephemeral
 * `cacheDir/cbz_extract/`, legacy `cacheDir/okhttp_cache/`, and `externalCacheDir` if present.
 */
class CoilImageCacheClearer(
    private val appFileSystem: AppFileSystem,
) : ImageCacheClearer {
    @Volatile
    private var loader: ImageLoader? = null

    fun attach(imageLoader: ImageLoader) {
        loader = imageLoader
    }

    override suspend fun clear() {
        val currentLoader = loader
        currentLoader?.memoryCache?.clear()
        currentLoader?.diskCache?.clear()
        val fs = appFileSystem.fileSystem()
        runCatchingCancellable {
            fs.deleteRecursively(appFileSystem.cacheDir / OrphanStorageGc.CBZ_EXTRACT_DIR, mustExist = false)
        }
        runCatchingCancellable {
            fs.deleteRecursively(appFileSystem.cacheDir / OrphanStorageGc.LEGACY_OKHTTP_CACHE_DIR, mustExist = false)
        }
        runCatchingCancellable {
            fs.deleteRecursively(appFileSystem.cacheDir / IOS_NATIVE_READER_IMAGE_CACHE_DIR, mustExist = false)
        }
        runCatchingCancellable {
            clearPlatformNativeImageCaches()
        }
        appFileSystem.externalCacheDir?.let { external ->
            runCatchingCancellable {
                fs.deleteRecursively(external / OrphanStorageGc.LEGACY_OKHTTP_CACHE_DIR, mustExist = false)
            }
        }
    }

    private companion object {
        const val IOS_NATIVE_READER_IMAGE_CACHE_DIR = "kira_reader_images"
    }
}

internal expect fun clearPlatformNativeImageCaches()
