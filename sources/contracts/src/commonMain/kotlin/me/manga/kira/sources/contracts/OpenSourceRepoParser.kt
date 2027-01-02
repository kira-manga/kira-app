package me.manga.kira.sources.contracts

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument

/**
 * Strict, bounded parser for untrusted external `kira-source-engine` JSON repositories.
 *
 * Accepts 4 open wire formats automatically:
 * 1. `kind: "kira-source-repo"` (`formatVersion == 1`) — [OpenSourceRepositoryManifest]
 * 2. `kind: "kira-source"` (`formatVersion == 1`) — [OpenSourcePackage]
 * 3. Canonical [SourceConfigDocument] (`schemaVersion == 1`, `sources: [...]`)
 * 4. Bare canonical [SourceConfig] (`api`, `baseUrl`, `endpoints`, ...)
 *
 * Enforces `isLenient = false`, max raw size `1 MiB`, and iterative max JSON depth `32` before
 * handing bytes to `kotlinx.serialization`.
 */
object OpenSourceRepoParser {
    const val MAX_REPO_BYTES = 1 * 1024 * 1024
    const val MAX_SOURCE_BYTES = 256 * 1024
    const val MAX_JSON_DEPTH = 32
    const val MAX_SOURCES_PER_REPO = 64
    const val MAX_EXTERNAL_REPOS = 16
    const val KIND_REPO = "kira-source-repo"
    const val KIND_SOURCE = "kira-source"
    const val SUPPORTED_FORMAT_VERSION = 1
    const val SUPPORTED_DOCUMENT_SCHEMA_VERSION = 1

    private val strictJson =
        Json {
            isLenient = false
            ignoreUnknownKeys = true
        }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    fun parse(
        raw: String,
        sourceUrl: String = "",
    ): AppResult<ParsedExternalRepo> {
        val byteLen = utf8ByteLength(raw)
        if (byteLen > MAX_REPO_BYTES) {
            return AppResult.Failure(AppError.SourcePolicy.PayloadTooLarge(MAX_REPO_BYTES.toLong()))
        }
        if (exceedsMaxJsonDepth(raw, MAX_JSON_DEPTH)) {
            return AppResult.Failure(
                AppError.SourcePolicy.UnsupportedSchema("JSON nesting depth exceeds $MAX_JSON_DEPTH"),
            )
        }
        val root =
            try {
                strictJson.parseToJsonElement(raw) as? JsonObject
            } catch (t: Throwable) {
                return AppResult.Failure(AppError.Network.Serialization(t))
            } ?: return AppResult.Failure(
                AppError.SourcePolicy.UnsupportedSchema("External repository root must be a JSON object"),
            )

        val kind = (root["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        return when {
            kind == KIND_REPO -> parseOpenRepoManifest(raw, sourceUrl)
            kind == KIND_SOURCE -> parseOpenSourcePackage(raw, sourceUrl)
            kind != null ->
                AppResult.Failure(AppError.SourcePolicy.UnsupportedSchema("Unsupported repository kind '$kind'"))
            "sources" in root -> parseSourceConfigDocument(raw, sourceUrl)
            "api" in root && "baseUrl" in root -> parseBareSourceConfig(raw, sourceUrl)
            else ->
                AppResult.Failure(
                    AppError.SourcePolicy.UnsupportedSchema("Unrecognized source repository JSON structure"),
                )
        }
    }

    /** Strictly parses a linked single-source JSON file fetched from `OpenSourceEntry.configUrl`. */
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    fun parseLinkedSourceConfig(raw: String): AppResult<SourceConfig> {
        if (utf8ByteLength(raw) > MAX_SOURCE_BYTES) {
            return AppResult.Failure(AppError.SourcePolicy.PayloadTooLarge(MAX_SOURCE_BYTES.toLong()))
        }
        if (exceedsMaxJsonDepth(raw, MAX_JSON_DEPTH)) {
            return AppResult.Failure(
                AppError.SourcePolicy.UnsupportedSchema("Source JSON nesting depth exceeds $MAX_JSON_DEPTH"),
            )
        }
        return try {
            AppResult.Success(strictJson.decodeFromString(SourceConfig.serializer(), raw))
        } catch (t: Throwable) {
            AppResult.Failure(AppError.Network.Serialization(t))
        }
    }

    /** Encodes a validated external repository snapshot with all sources inline for offline restore. */
    fun encodeInlineManifest(
        metadata: OpenSourceRepoMetadata,
        rawSources: List<SourceConfig>,
    ): String {
        val manifest =
            OpenSourceRepositoryManifest(
                formatVersion = SUPPORTED_FORMAT_VERSION,
                kind = KIND_REPO,
                repo =
                    OpenRepositoryMeta(
                        name = metadata.name,
                        description = metadata.description,
                        homepageUrl = metadata.homepageUrl,
                        maintainer = metadata.authorName?.let { SourceAuthorMeta(name = it) },
                        revision = metadata.revision,
                    ),
                sources = rawSources.map { src -> OpenSourceEntry(id = src.api, config = src) },
            )
        return strictJson.encodeToString(OpenSourceRepositoryManifest.serializer(), manifest)
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun parseOpenRepoManifest(
        raw: String,
        sourceUrl: String,
    ): AppResult<ParsedExternalRepo> {
        val manifest =
            try {
                strictJson.decodeFromString(OpenSourceRepositoryManifest.serializer(), raw)
            } catch (t: Throwable) {
                return AppResult.Failure(AppError.Network.Serialization(t))
            }
        if (manifest.formatVersion != SUPPORTED_FORMAT_VERSION) {
            return AppResult.Failure(
                AppError.SourcePolicy.UnsupportedSchema("Unsupported formatVersion ${manifest.formatVersion}"),
            )
        }
        if (manifest.sources.isEmpty()) {
            return AppResult.Failure(AppError.SourcePolicy.EmptyRepository(sourceUrl))
        }
        if (manifest.sources.size > MAX_SOURCES_PER_REPO) {
            return AppResult.Failure(
                AppError.SourcePolicy.UnsupportedSchema("Repository exceeds $MAX_SOURCES_PER_REPO sources"),
            )
        }
        val inline = mutableListOf<SourceConfig>()
        val linked = mutableListOf<OpenSourceEntry>()
        for (entry in manifest.sources) {
            when {
                entry.config != null -> inline += entry.config
                !entry.configUrl.isNullOrBlank() -> linked += entry
                else ->
                    return AppResult.Failure(
                        AppError.SourcePolicy.UnsupportedSchema(
                            "Entry '${entry.id}' must declare either inline config or configUrl",
                        ),
                    )
            }
        }
        val fallbackName = deriveFallbackName(sourceUrl)
        val meta =
            OpenSourceRepoMetadata(
                name =
                    manifest.repo.name
                        .trim()
                        .ifBlank { fallbackName },
                description =
                    manifest.repo.description
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() },
                homepageUrl =
                    manifest.repo.homepageUrl
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() },
                authorName =
                    manifest.repo.maintainer
                        ?.name
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() },
                revision = manifest.repo.revision.coerceAtLeast(1L),
            )
        return AppResult.Success(ParsedExternalRepo(metadata = meta, sources = inline, linkedEntries = linked))
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun parseOpenSourcePackage(
        raw: String,
        sourceUrl: String,
    ): AppResult<ParsedExternalRepo> {
        val pkg =
            try {
                strictJson.decodeFromString(OpenSourcePackage.serializer(), raw)
            } catch (t: Throwable) {
                return AppResult.Failure(AppError.Network.Serialization(t))
            }
        if (pkg.formatVersion != SUPPORTED_FORMAT_VERSION) {
            return AppResult.Failure(
                AppError.SourcePolicy.UnsupportedSchema("Unsupported formatVersion ${pkg.formatVersion}"),
            )
        }
        val entry = pkg.source
        val inline = listOfNotNull(entry.config)
        val linked = if (entry.config == null && !entry.configUrl.isNullOrBlank()) listOf(entry) else emptyList()
        if (inline.isEmpty() && linked.isEmpty()) {
            return AppResult.Failure(
                AppError.SourcePolicy.UnsupportedSchema("Single-source package must declare config or configUrl"),
            )
        }
        val derivedName =
            entry.config
                ?.displayName
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: entry.id.trim().takeIf { it.isNotEmpty() }
                ?: deriveFallbackName(sourceUrl)
        val meta =
            OpenSourceRepoMetadata(
                name = derivedName,
                authorName =
                    entry.author
                        ?.name
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() },
            )
        return AppResult.Success(ParsedExternalRepo(metadata = meta, sources = inline, linkedEntries = linked))
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun parseSourceConfigDocument(
        raw: String,
        sourceUrl: String,
    ): AppResult<ParsedExternalRepo> {
        val doc =
            try {
                strictJson.decodeFromString(SourceConfigDocument.serializer(), raw)
            } catch (t: Throwable) {
                return AppResult.Failure(AppError.Network.Serialization(t))
            }
        if (doc.schemaVersion != SUPPORTED_DOCUMENT_SCHEMA_VERSION) {
            return AppResult.Failure(
                AppError.SourcePolicy.UnsupportedSchema("Unsupported document schemaVersion ${doc.schemaVersion}"),
            )
        }
        if (doc.sources.isEmpty()) {
            return AppResult.Failure(AppError.SourcePolicy.EmptyRepository(sourceUrl))
        }
        if (doc.sources.size > MAX_SOURCES_PER_REPO) {
            return AppResult.Failure(
                AppError.SourcePolicy.UnsupportedSchema("Repository exceeds $MAX_SOURCES_PER_REPO sources"),
            )
        }
        val meta =
            OpenSourceRepoMetadata(
                name = deriveFallbackName(sourceUrl),
                revision = doc.revision.coerceAtLeast(1L),
            )
        return AppResult.Success(ParsedExternalRepo(metadata = meta, sources = doc.sources))
    }

    @Suppress("TooGenericExceptionCaught")
    private fun parseBareSourceConfig(
        raw: String,
        sourceUrl: String,
    ): AppResult<ParsedExternalRepo> {
        val config =
            try {
                strictJson.decodeFromString(SourceConfig.serializer(), raw)
            } catch (t: Throwable) {
                return AppResult.Failure(AppError.Network.Serialization(t))
            }
        val resolvedName =
            config.displayName.trim().ifBlank {
                config.api.trim().ifBlank { deriveFallbackName(sourceUrl) }
            }
        val meta = OpenSourceRepoMetadata(name = resolvedName)
        return AppResult.Success(ParsedExternalRepo(metadata = meta, sources = listOf(config)))
    }

    private fun deriveFallbackName(sourceUrl: String): String =
        sourceBaseUrlHost(sourceUrl)?.takeIf { it.isNotBlank() } ?: "Custom Repository"

    /** Iterative O(n) JSON nesting depth check (never recurses on untrusted input). */
    fun exceedsMaxJsonDepth(
        raw: String,
        maxDepth: Int,
    ): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in raw) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{', '[' -> {
                    depth++
                    if (depth > maxDepth) return true
                }
                '}', ']' -> if (depth > 0) depth--
            }
        }
        return false
    }

    /** Zero-allocation UTF-8 byte-length calculation for bounded payload admission. */
    fun utf8ByteLength(text: String): Int {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch.code <= UTF8_1BYTE_MAX -> {
                    bytes += 1
                    i += 1
                }
                ch.code <= UTF8_2BYTE_MAX -> {
                    bytes += 2
                    i += 1
                }
                ch.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> {
                    bytes += UTF8_4BYTE_LEN
                    i += 2
                }
                else -> {
                    bytes += UTF8_3BYTE_LEN
                    i += 1
                }
            }
        }
        return bytes
    }

    private const val UTF8_1BYTE_MAX = 0x7F
    private const val UTF8_2BYTE_MAX = 0x7FF
    private const val UTF8_3BYTE_LEN = 3
    private const val UTF8_4BYTE_LEN = 4
}
