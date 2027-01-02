package me.manga.kira.data.identity

import me.manga.kira.core.identity.CanonicalUrlNormalizer

/** Host-independent logical identity for a manga work within a source API. */
data class WorkKey(
    val sourceApi: String,
    val canonicalKey: String,
)

/** Host-independent logical identity for a chapter within a [WorkKey]. */
data class ChapterKey(
    val workKey: WorkKey,
    val canonicalKey: String,
)

/** Per-source origin metadata used for canonicalization and O(1) live URL resolution. */
data class SourceIdentityDescriptor(
    val api: String,
    val baseUrl: String,
    val basePath: String = "",
    val identityHosts: List<String> = emptyList(),
    val previousHosts: List<String> = emptyList(),
    val userMirrorBaseUrl: String? = null,
)

/** Supplies active per-source origin descriptors without acquiring Room write locks. */
fun interface SourceIdentityProvider {
    fun descriptorFor(api: String): SourceIdentityDescriptor?
}

/**
 * Deterministic host-independent canonical identity service.
 *
 * Strips scheme, authority, default ports, and configured `basePath` whenever a URL targets the
 * source's active `baseUrl`, `identityHosts`, `previousHosts`, or user mirror. External third-party
 * URLs are preserved verbatim under `"abs:<url>"`. Total function: never throws.
 */
object SourceCanonicalIdentity {
    @Suppress("LongParameterList")
    fun canonicalizeUrl(
        rawUrl: String,
        api: String,
        baseUrl: String = "",
        basePath: String = "",
        identityHosts: Collection<String> = emptyList(),
        previousHosts: Collection<String> = emptyList(),
        userMirrorBaseUrl: String? = null,
    ): String {
        val ignoredApi = api.trim()
        val effectiveBase = if (ignoredApi.isEmpty()) baseUrl else baseUrl
        return CanonicalUrlNormalizer.canonicalizeUrl(
            rawUrl = rawUrl,
            baseUrl = effectiveBase,
            basePath = basePath,
            identityHosts = identityHosts,
            previousHosts = previousHosts,
            userMirrorBaseUrl = userMirrorBaseUrl,
        )
    }

    fun workKey(
        api: String,
        rawUrl: String,
        descriptor: SourceIdentityDescriptor? = null,
    ): WorkKey =
        WorkKey(
            sourceApi = api,
            canonicalKey = canonicalizeForDescriptor(rawUrl, api, descriptor),
        )

    fun workKey(
        api: String,
        rawUrl: String,
        provider: SourceIdentityProvider,
    ): WorkKey = workKey(api, rawUrl, provider.descriptorFor(api))

    fun chapterKey(
        workKey: WorkKey,
        rawChapterUrl: String,
        descriptor: SourceIdentityDescriptor? = null,
    ): ChapterKey =
        ChapterKey(
            workKey = workKey,
            canonicalKey = canonicalizeForDescriptor(rawChapterUrl, workKey.sourceApi, descriptor),
        )

    fun chapterKey(
        api: String,
        rawWorkUrl: String,
        rawChapterUrl: String,
        provider: SourceIdentityProvider,
    ): ChapterKey {
        val descriptor = provider.descriptorFor(api)
        val work = workKey(api, rawWorkUrl, descriptor)
        return chapterKey(work, rawChapterUrl, descriptor)
    }

    fun canonicalKey(
        api: String,
        rawUrl: String,
        descriptor: SourceIdentityDescriptor?,
    ): String = canonicalizeForDescriptor(rawUrl, api, descriptor)

    fun canonicalKey(
        api: String,
        rawUrl: String,
        provider: SourceIdentityProvider,
    ): String = canonicalizeForDescriptor(rawUrl, api, provider.descriptorFor(api))

    private fun canonicalizeForDescriptor(
        rawUrl: String,
        api: String,
        descriptor: SourceIdentityDescriptor?,
    ): String =
        canonicalizeUrl(
            rawUrl = rawUrl,
            api = api,
            baseUrl = descriptor?.baseUrl.orEmpty(),
            basePath = descriptor?.basePath.orEmpty(),
            identityHosts = descriptor?.identityHosts.orEmpty(),
            previousHosts = descriptor?.previousHosts.orEmpty(),
            userMirrorBaseUrl = descriptor?.userMirrorBaseUrl,
        )
}

/**
 * Materializes live request URLs from host-independent canonical keys so domain moves are O(1)
 * with zero multi-table database rewrites.
 */
object SourceOriginResolver {
    fun materialize(
        canonicalKey: String,
        effectiveBaseUrl: String,
    ): String = CanonicalUrlNormalizer.materializeUrl(canonicalKey, effectiveBaseUrl)

    fun resolve(
        storedUrl: String,
        canonicalKey: String,
        descriptor: SourceIdentityDescriptor?,
    ): String {
        val effectiveBase = descriptor?.userMirrorBaseUrl?.takeIf { it.isNotBlank() } ?: descriptor?.baseUrl.orEmpty()
        return CanonicalUrlNormalizer.resolveLiveUrl(
            storedUrl = storedUrl,
            canonicalKey = canonicalKey,
            effectiveBaseUrl = effectiveBase,
            basePath = descriptor?.basePath.orEmpty(),
            identityHosts = descriptor?.identityHosts.orEmpty(),
            previousHosts = descriptor?.previousHosts.orEmpty(),
        )
    }
}
