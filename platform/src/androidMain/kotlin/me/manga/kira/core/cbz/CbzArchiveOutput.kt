package me.manga.kira.core.cbz

import android.graphics.Bitmap
import android.os.Build
import android.system.Os
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.manga.kira.platform.media.PageBytePolicy
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Small I/O decorator boundary for host faults; ordinary callers use these real implementations. */
open class CbzArchiveOutput {
    open fun open(temporary: File): OutputStream = FileOutputStream(temporary)

    /**
     * Owned sibling file, same filesystem. No delete/copy fallback if atomic rename fails.
     * A decorator must not add fallible work after the rename's commit point.
     */
    open fun publish(
        temporary: File,
        destination: File,
    ) {
        Os.rename(temporary.absolutePath, destination.absolutePath)
    }
}

/**
 * [ByteArrayOutputStream] exposing its backing buffer and written byte count directly so encoded
 * CBZ bands can be checksummed and written into a [ZipOutputStream] without a second heap copy.
 */
internal class DirectByteArrayOutputStream(
    initialCapacity: Int = CBZ_BUFFER_SIZE,
) : ByteArrayOutputStream(initialCapacity) {
    fun buffer(): ByteArray = buf

    fun length(): Int = count
}

/**
 * Write an already-encoded page payload using [ZipEntry.STORED] so already-compressed image
 * formats skip redundant DEFLATE work and support zero-extraction streaming reads.
 */
internal fun writeStoredZipEntry(
    zip: ZipOutputStream,
    name: String,
    bytes: ByteArray,
    length: Int = bytes.size,
) {
    val crc32 = CRC32().apply { update(bytes, 0, length) }.value
    val entry =
        ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = length.toLong()
            compressedSize = length.toLong()
            crc = crc32
        }
    zip.putNextEntry(entry)
    zip.write(bytes, 0, length)
    zip.closeEntry()
}

/**
 * Stream an owned bounded snapshot file into [zip] as [ZipEntry.STORED] with two fixed-buffer
 * passes (pass 1 computes CRC-32 + size, pass 2 streams bytes) to avoid loading large verbatim
 * pages into heap.
 */
internal suspend fun writeStoredZipEntryFromFile(
    zip: ZipOutputStream,
    name: String,
    source: File,
    policy: PageBytePolicy,
) {
    val buffer = ByteArray(CBZ_BUFFER_SIZE)
    val crc32 = CRC32()
    var total = 0L
    source.inputStream().use { input ->
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            total = policy.checkedTotal(total, count)
            crc32.update(buffer, 0, count)
        }
    }
    policy.checkFileSize(total)
    val entry =
        ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = total
            compressedSize = total
            crc = crc32.value
        }
    zip.putNextEntry(entry)
    val copied = copyCbzPage(source, zip, policy)
    if (copied != total) throw IOException("CBZ snapshot size changed during STORE copy")
    currentCoroutineContext().ensureActive()
    zip.closeEntry()
}

internal fun cbzWebpFormat(): Bitmap.CompressFormat =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Bitmap.CompressFormat.WEBP_LOSSY
    } else {
        @Suppress("DEPRECATION")
        Bitmap.CompressFormat.WEBP
    }

internal fun cbzEntryName(index: Int): String = String.format(Locale.ROOT, "page_%04d.webp", index)

/** No fallible callback/suspension after publication may report a loose-path fallback. */
@Suppress("TooGenericExceptionCaught", "SwallowedException")
internal fun deleteCbzSourcesAfterCommit(paths: List<String>) {
    try {
        paths.forEach { File(it).deleteCbzOwnedFileQuietly() }
    } catch (_: Throwable) {
        // Even allocation during best-effort cleanup must not turn a committed CBZ into OOM fallback.
    }
}

/** Cleanup must neither roll back a published archive nor mask CE/OOM with a secondary failure. */
@Suppress("TooGenericExceptionCaught", "SwallowedException")
internal fun File.deleteCbzOwnedFileQuietly() {
    try {
        delete()
    } catch (_: Throwable) {
        // Owned temp, or loose input after commit; never use this for final-archive rollback.
    }
}

internal const val CBZ_BUFFER_SIZE = 64 * 1024
