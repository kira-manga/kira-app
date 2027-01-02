package me.manga.kira.sources.engine

import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.SourceConfigValidator
import me.manga.kira.sources.contracts.StrategyRegistry
import me.manga.kira.sources.contracts.ValidationResult
import me.manga.kira.sources.contracts.isValidDomainOrIpv4Host
import me.manga.kira.sources.contracts.model.FilterDefinition
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import me.manga.kira.sources.contracts.model.TransformSpec
import me.manga.kira.sources.contracts.sourceBaseUrlHost
import me.manga.kira.source.contracts.StrategyRegistry as SharedStrategyRegistry
import me.manga.kira.source.engine.DefaultSourceConfigValidator as SharedSourceConfigValidator

/**
 * Thin app adapter delegating schema, capability, filter, and `dilar-ecies-v16` validation to
 * `me.manga.kira.source:source-engine`'s [SharedSourceConfigValidator], plus app-specific URL,
 * static-header, regex, and conditional-path hardening checks.
 */
class DefaultSourceConfigValidator(
    private val strategies: StrategyRegistry,
) : SourceConfigValidator {
    private val sharedValidator =
        SharedSourceConfigValidator(
            object : SharedStrategyRegistry {
                override fun hasTransform(name: String): Boolean = strategies.hasTransform(name)

                override fun hasImageStrategy(name: String): Boolean = strategies.hasImageStrategy(name)

                override fun hasDateStrategy(name: String): Boolean = strategies.hasDateStrategy(name)

                override fun hasPagination(name: String): Boolean = strategies.hasPagination(name)
            },
        )

    override fun validate(document: SourceConfigDocument): ValidationResult {
        val sharedResult = sharedValidator.validate(document.toSharedDocument())
        val errors = sharedResult.errors.toMutableList()
        if (document.sources.size > MAX_SOURCES) {
            if (errors.none { "$MAX_SOURCES" in it || "maximum" in it.lowercase() }) {
                errors += "document exceeds maximum source count ($MAX_SOURCES)"
            }
            return ValidationResult.failed(errors.distinct())
        }
        if (document.schemaVersion != SUPPORTED_SCHEMA_VERSION) {
            if (errors.isEmpty()) {
                errors += "unsupported schemaVersion ${document.schemaVersion}"
            }
            return ValidationResult.failed(errors.distinct())
        }
        for (source in document.sources) {
            validateAppHardening(source, errors)
        }
        val deduplicated = errors.distinct()
        return if (deduplicated.isEmpty()) ValidationResult.OK else ValidationResult.failed(deduplicated)
    }

    override fun validateSingleSource(source: SourceConfig): ValidationResult =
        validate(
            SourceConfigDocument(
                schemaVersion = SUPPORTED_SCHEMA_VERSION,
                revision = 1,
                sources = listOf(source),
            ),
        )

    private fun validateAppHardening(
        source: SourceConfig,
        errors: MutableList<String>,
    ) {
        val tag = "source '${source.api}':"
        if (!OpenSourceNamespace.isOfficialApiAllowed(source.api)) {
            errors += "$tag api must not contain ':' or use the reserved 'ext:' namespace"
        }
        if (!isValidAbsoluteHttpUrl(source.baseUrl)) {
            errors += "$tag baseUrl must be an absolute http(s) URL"
        }
        if (source.imageBase.isNotEmpty() && !isValidAbsoluteHttpUrl(source.imageBase)) {
            errors += "$tag imageBase must be an absolute http(s) URL"
        }
        val remoteIcon = source.icon?.remoteUrl.orEmpty()
        if (remoteIcon.isNotEmpty() && !isValidAbsoluteHttpUrl(remoteIcon, requireHttps = true)) {
            errors += "$tag icon remoteUrl must be an absolute https URL (no cleartext icons)"
        }
        validatePhase1Fields(source, tag, errors)
        validateStaticHeaders(source, tag, errors)
        if (source.engine != "generic") return
        validateRegexTransforms(source, tag, errors)
        validateAppFilterHardening(source.filters, tag, errors)
    }

    private fun validatePhase1Fields(
        source: SourceConfig,
        tag: String,
        errors: MutableList<String>,
    ) {
        if (source.defaultHeadersPolicy !in ALLOWED_DEFAULT_HEADERS_POLICIES) {
            errors += "$tag defaultHeadersPolicy must be one of $ALLOWED_DEFAULT_HEADERS_POLICIES"
        }
        for (suffix in source.trustedDomainSuffixes) {
            if (!isAllowedTrustedDomainSuffix(suffix)) {
                errors += "$tag trustedDomainSuffix '$suffix' must be a multi-label non-public, non-shared domain"
            }
        }
        for (host in source.identityHosts) {
            if (!isValidBareHost(host)) {
                errors += "$tag identityHost '$host' must be a valid bare host"
            }
        }
        for ((verb, spec) in source.endpoints) {
            if (spec.pageStart !in MIN_PAGE_START..MAX_PAGE_START) {
                errors += "$tag endpoint '$verb' pageStart must be in $MIN_PAGE_START..$MAX_PAGE_START"
            }
        }
    }

    private fun validateStaticHeaders(
        source: SourceConfig,
        tag: String,
        errors: MutableList<String>,
    ) {
        validateHeaderMap(source.headers, "$tag headers:", errors)
        validateHeaderMap(source.imageHeaders, "$tag imageHeaders:", errors)
        source.endpoints.forEach { (verb, spec) ->
            validateHeaderMap(spec.headers, "$tag endpoint '$verb' headers:", errors)
        }
    }

    private fun validateHeaderMap(
        headers: Map<String, String>,
        prefix: String,
        errors: MutableList<String>,
    ) {
        for ((name, value) in headers) {
            if (!isHttpFieldName(name)) {
                errors += "$prefix header name must be a non-empty ASCII HTTP token without whitespace"
            }
            if (!isValidHeaderValue(value)) {
                errors += "$prefix header value contains invalid control or non-ASCII characters"
            }
        }
    }

    private fun validateRegexTransforms(
        source: SourceConfig,
        tag: String,
        errors: MutableList<String>,
    ) {
        for ((key, spec) in source.fields) {
            validateFieldRegexTransforms(key, spec.transform, tag, errors)
        }
    }

    private fun validateFieldRegexTransforms(
        key: String,
        transforms: List<TransformSpec>,
        tag: String,
        errors: MutableList<String>,
    ) {
        for (transform in transforms) {
            if (transform.fn != "regex-replace" && transform.fn != "regex-extract") continue
            val pattern = transform.args["pattern"].orEmpty()
            if (pattern.isNotEmpty() && !isValidRegexPattern(pattern)) {
                errors += "$tag field '$key' transform '${transform.fn}' has an invalid regex pattern"
            }
        }
    }

    private fun validateAppFilterHardening(
        filters: List<FilterDefinition>,
        tag: String,
        errors: MutableList<String>,
    ) {
        for (filter in filters) {
            val ftag = "$tag filters: filter '${filter.id}':"
            if (filter.required && !hasUsableDefault(filter)) {
                errors += "$ftag required: a required filter needs a usable default " +
                    "(the runtime must always satisfy it)"
            }
            if (filter.request.target == "path") {
                if (!hasUsableDefault(filter)) {
                    errors += "$ftag request.target: a path-target filter must declare a non-empty default " +
                        "(a URL placeholder cannot be omitted)"
                }
                if (filter.visibleWhen.isNotEmpty()) {
                    errors += "$ftag visibleWhen: not allowed on a path-target filter " +
                        "(a URL placeholder cannot be conditionally omitted)"
                }
            }
        }
    }

    private fun hasUsableDefault(filter: FilterDefinition): Boolean =
        when (filter.type) {
            "multiselect" -> filter.defaults.isNotEmpty()
            "toggle" -> {
                val defaultWire =
                    when (filter.default) {
                        "true" -> filter.request.trueValue
                        "false" -> filter.request.falseValue
                        else -> ""
                    }
                defaultWire.isNotEmpty()
            }
            else -> filter.default.isNotBlank()
        }

    private fun isValidAbsoluteHttpUrl(
        url: String,
        requireHttps: Boolean = false,
    ): Boolean {
        val host = if ('#' in url) null else sourceBaseUrlHost(url)
        val scheme = url.substringBefore("://").lowercase()
        val schemeAllowed = !requireHttps || scheme == "https"
        val hostAllowed = host != null && (':' in host || isValidDomainOrIpv4Host(host))
        return schemeAllowed && hostAllowed
    }

    private fun isValidBareHost(raw: String): Boolean {
        val host = raw.trim()
        val hasDisallowedSyntax = "://" in host || host.any { it in BARE_HOST_DISALLOWED_CHARS }
        return host.isNotEmpty() && host == raw && !hasDisallowedSyntax && isValidDomainOrIpv4Host(host)
    }

    private fun isHttpFieldName(name: String): Boolean =
        name.isNotEmpty() &&
            name.all { char ->
                char in 'a'..'z' ||
                    char in 'A'..'Z' ||
                    char in '0'..'9' ||
                    char in HTTP_TOKEN_PUNCTUATION
            }

    private fun isValidHeaderValue(value: String): Boolean = value.all { it.code in PRINTABLE_ASCII }

    @Suppress("TooGenericExceptionCaught")
    private fun isValidRegexPattern(pattern: String): Boolean =
        try {
            Regex(pattern)
            true
        } catch (_: Exception) {
            false
        }

    companion object {
        const val SUPPORTED_SCHEMA_VERSION = 1
        internal const val MAX_SOURCES = 512
        internal const val MAX_FILTERS = 128
        private const val MIN_PAGE_START = 0
        private const val MAX_PAGE_START = 1000
        private const val MIN_PRINTABLE_ASCII = 0x20
        private const val MAX_PRINTABLE_ASCII = 0x7E
        private val PRINTABLE_ASCII = MIN_PRINTABLE_ASCII..MAX_PRINTABLE_ASCII
        private const val HTTP_TOKEN_PUNCTUATION = "!#\$%&'*+-.^_`|~"
        private const val BARE_HOST_DISALLOWED_CHARS = "/:?#@"
        private const val TRUSTED_SUFFIX_DISALLOWED_CHARS = "*:/@"
        private const val MULTI_PART_TLD_MIN_LABELS = 3
        private val ALLOWED_DEFAULT_HEADERS_POLICIES = setOf("none", "browser")

        internal val PUBLIC_SUFFIX_DENYLIST =
            setOf(
                "co.uk", "org.uk", "gov.uk", "ac.uk", "me.uk", "net.uk",
                "com.au", "net.au", "org.au", "edu.au", "gov.au",
                "co.jp", "or.jp", "ne.jp", "ac.jp", "go.jp",
                "com.br", "net.br", "org.br", "gov.br",
                "com.cn", "net.cn", "org.cn", "gov.cn",
                "co.kr", "or.kr", "ne.kr", "go.kr",
                "co.nz", "net.nz", "org.nz",
                "co.in", "net.in", "org.in", "gen.in",
                "com.mx", "org.mx", "com.tw", "org.tw",
                "com.tr", "org.tr", "com.sg", "com.hk",
                "co.za", "co.id", "or.id", "web.id",
                "com.ar", "com.sa", "com.eg", "com.my",
                "com.ph", "com.vn", "com.ua", "com.pl",
                "com.es", "com.pe", "com.co", "com.ve",
            )

        internal val SHARED_HOSTING_DENYLIST =
            setOf(
                "github.io",
                "githubusercontent.com",
                "raw.githubusercontent.com",
                "gitlab.io",
                "bitbucket.io",
                "pages.dev",
                "workers.dev",
                "r2.dev",
                "trycloudflare.com",
                "cloudfront.net",
                "amazonaws.com",
                "s3.amazonaws.com",
                "netlify.app",
                "vercel.app",
                "b-cdn.net",
                "firebaseapp.com",
                "web.app",
                "appspot.com",
                "herokuapp.com",
                "fly.dev",
                "onrender.com",
                "azurewebsites.net",
                "blogspot.com",
                "wordpress.com",
                "tumblr.com",
                "wixsite.com",
                "fastly.net",
                "akamaized.net",
                "jsdelivr.net",
                "unpkg.com",
                "surge.sh",
                "ngrok.io",
                "ngrok-free.app",
            )

        /**
         * Validates that [suffix] is a bare, multi-label ASCII domain suffix that is neither a
         * public suffix (e.g. `co.uk`), a shared hosting/CDN domain (e.g. `github.io`), nor an IP.
         */
        internal fun isAllowedTrustedDomainSuffix(suffix: String): Boolean {
            val trimmed = suffix.trim()
            val invalidShape =
                trimmed.isEmpty() ||
                    trimmed != suffix ||
                    trimmed.startsWith('.') ||
                    trimmed.endsWith('.') ||
                    trimmed.any { it in TRUSTED_SUFFIX_DISALLOWED_CHARS }
            if (invalidShape) return false
            val normalized = trimmed.lowercase()
            return OpenSourceNamespace.isPublicAsciiDomainHost(normalized) &&
                normalized !in PUBLIC_SUFFIX_DENYLIST &&
                SHARED_HOSTING_DENYLIST.none { shared ->
                    normalized == shared || normalized.endsWith(".$shared")
                }
        }

        /** Computes the registrable domain (eTLD+1) using [PUBLIC_SUFFIX_DENYLIST]. */
        internal fun registrableDomain(host: String): String? {
            val normalized = host.lowercase().removeSuffix(".")
            val labels = normalized.split('.')
            if (labels.size < 2) return null
            val lastTwo = "${labels[labels.size - 2]}.${labels[labels.size - 1]}"
            return if (lastTwo in PUBLIC_SUFFIX_DENYLIST) {
                if (labels.size >= MULTI_PART_TLD_MIN_LABELS) {
                    "${labels[labels.size - MULTI_PART_TLD_MIN_LABELS]}.$lastTwo"
                } else {
                    null
                }
            } else {
                lastTwo
            }
        }
    }
}
