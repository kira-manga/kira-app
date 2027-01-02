package me.manga.kira.data.download.artifacts

import me.manga.kira.platform.filesystem.AppFileSystem
import okio.Path
import okio.Path.Companion.toPath

/**
 * Unified resolver for persisted chapter offline paths supporting BOTH:
 * 1. DB v18+ relative paths (`manga/<mangaId>/chapter_<chapterId>/<name>`) strictly confined
 *    under [AppFileSystem.filesDir] (rejecting `.`, `..`, backslashes, and NUL characters), and
 * 2. Legacy absolute paths persisted prior to v18.
 */
object OfflinePathResolver {
    @Suppress("ReturnCount")
    fun resolve(
        files: AppFileSystem,
        raw: String,
    ): Path? {
        if (raw.isBlank() || '\u0000' in raw || '\\' in raw) return null
        val path = raw.toPath()
        if (path.name.isBlank() || path.segments.any { it == ".." || it == "." }) return null
        if (path.isAbsolute) return path
        val normalized = raw.trimStart('/')
        if (normalized.isEmpty()) return null
        val resolved = files.filesDir / normalized
        val rel = runCatching { resolved.relativeTo(files.filesDir) }.getOrNull() ?: return null
        if (rel.segments.isEmpty() || rel.segments.any { it == ".." || it == "." }) return null
        return resolved
    }

    fun isRelative(raw: String): Boolean {
        if (raw.isBlank() || '\u0000' in raw || '\\' in raw) return false
        val path = raw.toPath()
        return !path.isAbsolute && path.name.isNotBlank() && path.segments.none { it == ".." || it == "." }
    }
}
