package me.manga.kira.platform.filesystem

import co.touchlab.kermit.Logger
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import okio.FileSystem
import okio.IOException
import okio.Path
import platform.Foundation.NSError
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.numberWithBool

private val backupLog = Logger.withTag("IosAppFileSystem")

/**
 * Exclude the stable chapter-media parent and transient download staging directory, including
 * existing files and future child publications. Never exclude Documents itself: it also contains
 * user-authored Room state. No success marker is persisted, so a lost flag or a failed attempt is
 * retried on the next filesystem initialization.
 */
@OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
internal fun prepareIosMangaBackupExclusion(documentsDir: Path) {
    excludeIosDirectoryFromBackup(documentsDir / "manga", label = "manga")
    excludeIosDirectoryFromBackup(documentsDir / ".download-staging", label = "download-staging")
}

@OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
internal fun excludeIosDirectoryFromBackup(
    directory: Path,
    label: String = "manga",
) {
    try {
        FileSystem.SYSTEM.createDirectories(directory)
        val metadata = FileSystem.SYSTEM.metadata(directory)
        if (!metadata.isDirectory || metadata.symlinkTarget != null) {
            backupLog.e { "backup.$label.exclude.failed reason=not-directory retry=next-launch" }
            return
        }
    } catch (error: IOException) {
        backupLog.e {
            "backup.$label.exclude.failed reason=directory-io type=${error::class.simpleName} retry=next-launch"
        }
        return
    }

    autoreleasepool {
        memScoped {
            val nativeError = alloc<ObjCObjectVar<NSError?>>()
            nativeError.value = null
            val excluded =
                NSURL.fileURLWithPath(directory.toString(), isDirectory = true).setResourceValue(
                    value = NSNumber.numberWithBool(true),
                    forKey = NSURLIsExcludedFromBackupKey,
                    error = nativeError.ptr,
                )
            if (!excluded) {
                val error = nativeError.value
                backupLog.e {
                    "backup.$label.exclude.failed reason=resource-value domain=${error?.domain} " +
                        "code=${error?.code} retry=next-launch"
                }
            }
        }
    }
}
