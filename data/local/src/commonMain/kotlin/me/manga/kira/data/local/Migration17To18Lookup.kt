package me.manga.kira.data.local

import me.manga.kira.core.identity.CanonicalUrlNormalizer

/**
 * Compiled static lookup of shipped sources for deterministic v17 -> v18 canonicalization.
 * Falls back to `sources.baseUrl` from the database for any unknown API.
 */
internal data class ShippedSourceMigrationSpec(
    val baseUrls: List<String>,
    val basePaths: List<String> = emptyList(),
    val previousHosts: List<String> = emptyList(),
    val identityHosts: List<String> = emptyList(),
)

internal object Migration17To18Lookup {
    private val specs: Map<String, ShippedSourceMigrationSpec> =
        mapOf(
            "Azora" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://api.azorafly.com", "https://azoramoon.com", "https://azoranov.com"),
                    previousHosts =
                        listOf("azoramoon.co", "azoramoon.com", "azoranov.com", "azoracomic.com", "azoramanga.com"),
                ),
            "Mangamello" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://plus.mangamello.com"),
                    previousHosts = listOf("mangamello.com", "api.mangamello.com"),
                ),
            "Mangamello Plus" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://plus.mangamello.com"),
                    previousHosts = listOf("mangamello.com", "api.mangamello.com"),
                ),
            "SwatManga" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://appswat.com/v2/api/v1"),
                    basePaths = listOf("/v2/api/v1"),
                    previousHosts =
                        listOf(
                            "appswat.com",
                            "swatmanga.com",
                            "swatmanga.net",
                            "swatmanga.me",
                            "swatmanga.co",
                            "goldragon.me",
                            "swatmanhua.com",
                        ),
                ),
            "Lekmanga" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://mangaleknet.com"),
                    previousHosts =
                        listOf(
                            "lek-manga.net",
                            "mangalik.net",
                            "lekmanga.net",
                            "mangalek.com",
                            "mangalek.net",
                            "mangaleknet.com",
                        ),
                ),
            "Team X" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://fareeqx.com"),
                    previousHosts =
                        listOf(
                            "olympustaff.com",
                            "fareeqx.com",
                            "teamxnovel.com",
                            "teamx.fun",
                            "team1x1.fun",
                            "team1x1.com",
                            "olympusv2.gg",
                        ),
                ),
            "3asq" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://3asq.online"),
                    previousHosts = listOf("3asq.org", "3asq.online", "3asq.com"),
                ),
            "DilarV2" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://dilar.tube"),
                    previousHosts = listOf("dilar.tube", "golden-manga.com", "gmanga.me", "gmanga.org"),
                ),
            "Demonicscans" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://demonicscans.org"),
                    previousHosts = listOf("demonicscans.org", "demonicscans.com"),
                ),
            "Mangabuddy" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://mangak.io"),
                    identityHosts = listOf("api.mangak.io"),
                    previousHosts = listOf("mangabuddy.com", "mangak.io"),
                ),
            "Zazamanga" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://www.zazamanga.com"),
                    previousHosts = listOf("zazamanga.com", "www.zazamanga.com"),
                ),
            "Tapas" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://tapas.io"),
                    identityHosts = listOf("story-api.tapas.io", "m.tapas.io"),
                    previousHosts = listOf("tapas.io"),
                ),
            "Lavatoons" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://lavatoons.com"),
                    previousHosts = listOf("lavatoons.com", "lavascans.com"),
                ),
            "Mangatuk" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://mangatuk.com"),
                    previousHosts = listOf("mangatuk.com", "mangatuk.net"),
                ),
            "Manhwatop" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://manhwatop.com"),
                    previousHosts = listOf("manhwatop.com"),
                ),
            "Manhwaweb" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://manhwaweb.com"),
                    previousHosts = listOf("manhwaweb.com"),
                ),
            "Mangahub" to
                ShippedSourceMigrationSpec(
                    baseUrls = listOf("https://mangahub.io"),
                    identityHosts = listOf("api.mghcdn.com", "api.mghubcdn.com"),
                    previousHosts = listOf("mangahub.io"),
                ),
        )

    fun canonicalize(
        rawUrl: String,
        api: String,
        dbBaseUrls: Map<String, String>,
    ): String {
        val spec = specs[api]
        val dbBase = dbBaseUrls[api].orEmpty()
        val primaryBase =
            spec
                ?.baseUrls
                ?.firstOrNull()
                .orEmpty()
                .ifBlank { dbBase }
        val basePath = spec?.basePaths?.firstOrNull().orEmpty()
        val extraHosts =
            buildList {
                spec?.previousHosts?.let(::addAll)
                spec?.baseUrls?.mapNotNull(CanonicalUrlNormalizer::normalizeBareHost)?.let(::addAll)
            }
        return CanonicalUrlNormalizer.canonicalizeUrl(
            rawUrl = rawUrl,
            baseUrl = primaryBase,
            basePath = basePath,
            identityHosts = spec?.identityHosts.orEmpty(),
            previousHosts = extraHosts,
            userMirrorBaseUrl = dbBase.takeIf { it.isNotBlank() && it != primaryBase },
        )
    }

    fun isCurrentHost(
        rawUrl: String,
        api: String,
        dbBaseUrls: Map<String, String>,
    ): Boolean {
        val currentBase =
            specs[api]
                ?.baseUrls
                ?.firstOrNull()
                .orEmpty()
                .ifBlank { dbBaseUrls[api].orEmpty() }
        val expectedHost = CanonicalUrlNormalizer.normalizeBareHost(currentBase)
        val actualHost = CanonicalUrlNormalizer.normalizeBareHost(rawUrl)
        return expectedHost != null && actualHost == expectedHost
    }

    /** Strips platform filesDir container prefixes from legacy offline paths with zero file copies. */
    fun normalizeRelativeOfflinePath(rawPath: String): String {
        val normalized = rawPath.replace('\\', '/')
        val filesMarker = "/files/"
        val docsMarker = "/Documents/"
        return when {
            MANGA_SUBPATH_REGEX.containsMatchIn(normalized) ->
                MANGA_SUBPATH_REGEX.find(normalized)?.groupValues?.get(1) ?: normalized
            DOWNLOADS_SUBPATH_REGEX.containsMatchIn(normalized) ->
                DOWNLOADS_SUBPATH_REGEX.find(normalized)?.groupValues?.get(1) ?: normalized
            filesMarker in normalized -> normalized.substringAfterLast(filesMarker).trimStart('/')
            docsMarker in normalized -> normalized.substringAfterLast(docsMarker).trimStart('/')
            else -> normalized
        }
    }

    /** Deterministic unique UUID-shaped identifier for migrated `saved_manga` rows. */
    fun deterministicStorageUuid(
        id: Long,
        api: String,
        canonicalKey: String,
    ): String {
        val h1 = fnv1a64("kira-v18-a:$id:$api:$canonicalKey").toString(HEX_RADIX).padStart(HEX_64_LEN, '0')
        val h2 = fnv1a64("kira-v18-b:$canonicalKey:$api:$id").toString(HEX_RADIX).padStart(HEX_64_LEN, '0')
        return "${h1.substring(0, UUID_SEG1)}-${h1.substring(UUID_SEG1, UUID_SEG2)}-" +
            "${h1.substring(UUID_SEG2, HEX_64_LEN)}-" +
            "${h2.substring(0, UUID_SEG4)}-${h2.substring(UUID_SEG4, HEX_64_LEN)}"
    }

    private fun fnv1a64(input: String): ULong {
        var hash = FNV_OFFSET_BASIS
        for (byte in input.encodeToByteArray()) {
            hash = hash xor (byte.toUInt() and BYTE_MASK).toULong()
            hash *= FNV_PRIME
        }
        return hash
    }

    private val MANGA_SUBPATH_REGEX = Regex("""/(manga/\d+/chapter_\d+/.*)$""")
    private val DOWNLOADS_SUBPATH_REGEX = Regex("""/(downloads/.+)$""")
    private const val HEX_RADIX = 16
    private const val HEX_64_LEN = 16
    private const val UUID_SEG1 = 8
    private const val UUID_SEG2 = 12
    private const val UUID_SEG4 = 4
    private const val BYTE_MASK = 0xFFu
    private const val FNV_OFFSET_BASIS = 0xcbf29ce484222325uL
    private const val FNV_PRIME = 0x100000001b3uL
}
