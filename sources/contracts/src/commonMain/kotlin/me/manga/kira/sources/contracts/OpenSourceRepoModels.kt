package me.manga.kira.sources.contracts

import kotlinx.serialization.Serializable
import me.manga.kira.sources.contracts.model.SourceConfig

/**
 * Open multi-source repository manifest (`kind: "kira-source-repo"`, `formatVersion: 1`).
 * Wire-identical to the canonical `kira-source-engine` open repository schema.
 */
@Serializable
data class OpenSourceRepositoryManifest(
    val formatVersion: Int,
    val kind: String,
    val repo: OpenRepositoryMeta,
    val sources: List<OpenSourceEntry> = emptyList(),
)

/**
 * Open single-source package (`kind: "kira-source"`, `formatVersion: 1`).
 */
@Serializable
data class OpenSourcePackage(
    val formatVersion: Int,
    val kind: String,
    val source: OpenSourceEntry,
)

/** Metadata block for an open external source repository. */
@Serializable
data class OpenRepositoryMeta(
    val id: String = "",
    val name: String,
    val description: String? = null,
    val homepageUrl: String? = null,
    val maintainer: SourceAuthorMeta? = null,
    val revision: Long = 1L,
    val minEngineVersion: String? = null,
)

/** Author/maintainer provenance for an external source or repository. */
@Serializable
data class SourceAuthorMeta(
    val name: String,
    val url: String? = null,
)

/**
 * One entry in an [OpenSourceRepositoryManifest] or [OpenSourcePackage].
 * Carries either an inline [config] or a same-origin HTTPS [configUrl] paired with a 64-hex [sha256].
 */
@Serializable
data class OpenSourceEntry(
    val id: String = "",
    val version: String? = null,
    val author: SourceAuthorMeta? = null,
    val nsfw: Boolean = false,
    val config: SourceConfig? = null,
    val configUrl: String? = null,
    val sha256: String? = null,
)

/** Normalized metadata extracted from any accepted external repository JSON wire format. */
data class OpenSourceRepoMetadata(
    val name: String,
    val description: String? = null,
    val homepageUrl: String? = null,
    val authorName: String? = null,
    val revision: Long = 1L,
)

/** Result of parsing an external repository payload before per-source untrusted validation. */
data class ParsedExternalRepo(
    val metadata: OpenSourceRepoMetadata,
    val sources: List<SourceConfig>,
    val linkedEntries: List<OpenSourceEntry> = emptyList(),
)
