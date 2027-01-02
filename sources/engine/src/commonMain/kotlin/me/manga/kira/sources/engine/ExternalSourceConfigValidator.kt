package me.manga.kira.sources.engine

import me.manga.kira.sources.contracts.ExternalSourceValidationResult
import me.manga.kira.sources.contracts.ExternalSourceValidator
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.OpenSourceRepoParser
import me.manga.kira.sources.contracts.StrategyRegistry
import me.manga.kira.sources.contracts.model.EndpointSpec
import me.manga.kira.sources.contracts.model.FieldSpec
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.TransformSpec
import me.manga.kira.sources.contracts.sourceBaseUrlHost

/**
 * Hardened validator for `UNTRUSTED_EXTERNAL` third-party `kira-source-engine` JSON sources.
 *
 * Enforces:
 * - Strict HTTPS-only public ASCII multi-label origins (`baseUrl`, `imageBase`, `icon.remoteUrl`,
 *   literal `endpoint.url`), rejecting IP literals, loopback, RFC1918, link-local, ULA, `localhost`,
 *   `.local`, `.internal`, `.arpa`, single-label, and Unicode hosts.
 * - Forbids privileged/migration features: `dilar-ecies-v16`, `previousHosts`,
 *   `previousImageHosts`, `icon.resourceKey`.
 * - Static ReDoS-safe portable regex checks (rejects nested quantifiers, backreferences,
 *   lookarounds, atomic groups, possessive quantifiers) and rejects Ksoup `:matches*` / `[attr~=]`
 *   CSS regex selectors.
 * - Bounded budgets: selector length <= 256, `trustedHosts <= 4`, `trustedDomainSuffixes <= 2`
 *   (PSL + shared-host checked and same registrable domain as `baseUrl` or `imageBase`),
 *   `MAX_SOURCES_PER_REPO = 64`, `MAX_EXTERNAL_REPOS = 16`.
 * - Deterministic namespacing: rewrites `api` to `ext:<repoId>:<rawApi>` and forces
 *   `enabled = false`.
 */
@Suppress("TooManyFunctions")
class ExternalSourceConfigValidator(
    strategies: StrategyRegistry,
) : ExternalSourceValidator {
    private val baseValidator = DefaultSourceConfigValidator(strategies)

    override fun validateAndNamespace(
        repoId: String,
        source: SourceConfig,
    ): ExternalSourceValidationResult {
        val errors = mutableListOf<String>()
        val tag = "external source '${source.api}':"

        if (!OpenSourceNamespace.isValidRawApi(source.api)) {
            errors += "$tag raw api must match [A-Za-z0-9._-]{1,64}"
        }
        if (source.engine != "generic") {
            errors += "$tag engine must be 'generic'"
        }
        if (source.lifecycle != "active") {
            errors += "$tag lifecycle must be 'active'"
        }

        val baseHost = validateStrictHttpsUrl(source.baseUrl, "$tag baseUrl", rejectQuery = true, errors = errors)
        val imageHost =
            if (source.imageBase.isNotEmpty()) {
                validateStrictHttpsUrl(source.imageBase, "$tag imageBase", rejectQuery = true, errors = errors)
            } else {
                null
            }
        validateIcon(source, tag, errors)
        validateForbiddenFields(source, tag, errors)
        val allowedHosts = validateHostBudgets(source, baseHost, imageHost, tag, errors)
        validateEndpoints(source.endpoints, allowedHosts, tag, errors)
        validateFieldsAndSelectors(source.fields, tag, errors)

        val baseValidation = baseValidator.validateSingleSource(source)
        if (!baseValidation.isValid) {
            errors += baseValidation.errors
        }

        val deduplicated = errors.distinct()
        return if (deduplicated.isEmpty()) {
            val namespaced =
                source.copy(
                    api = OpenSourceNamespace.namespacedApi(repoId, source.api),
                    enabled = false,
                )
            ExternalSourceValidationResult.Valid(namespaced)
        } else {
            ExternalSourceValidationResult.Invalid(deduplicated)
        }
    }

    private fun validateIcon(
        source: SourceConfig,
        tag: String,
        errors: MutableList<String>,
    ) {
        val icon = source.icon ?: return
        if (icon.resourceKey.isNotBlank()) {
            errors += "$tag icon.resourceKey is forbidden for external sources"
        }
        if (icon.remoteUrl.isNotBlank()) {
            validateStrictHttpsUrl(icon.remoteUrl, "$tag icon.remoteUrl", rejectQuery = false, errors = errors)
        }
    }

    private fun validateForbiddenFields(
        source: SourceConfig,
        tag: String,
        errors: MutableList<String>,
    ) {
        if (source.previousHosts.isNotEmpty()) {
            errors += "$tag previousHosts is forbidden for external sources"
        }
        if (source.previousImageHosts.isNotEmpty()) {
            errors += "$tag previousImageHosts is forbidden for external sources"
        }
    }

    private fun validateHostBudgets(
        source: SourceConfig,
        baseHost: String?,
        imageHost: String?,
        tag: String,
        errors: MutableList<String>,
    ): Set<String> {
        if (source.trustedHosts.size > MAX_TRUSTED_HOSTS) {
            errors += "$tag trustedHosts exceeds maximum ($MAX_TRUSTED_HOSTS)"
        }
        val normalizedTrusted = mutableSetOf<String>()
        for (host in source.trustedHosts) {
            val normalized = host.trim().lowercase()
            if (host != normalized || !OpenSourceNamespace.isPublicAsciiDomainHost(normalized)) {
                errors += "$tag trustedHost '$host' must be a public multi-label ASCII domain"
            } else {
                normalizedTrusted += normalized
            }
        }
        if (source.identityHosts.size > MAX_IDENTITY_HOSTS) {
            errors += "$tag identityHosts exceeds maximum ($MAX_IDENTITY_HOSTS)"
        }
        for (host in source.identityHosts) {
            val normalized = host.trim().lowercase()
            if (host != normalized || !OpenSourceNamespace.isPublicAsciiDomainHost(normalized)) {
                errors += "$tag identityHost '$host' must be a public multi-label ASCII domain"
            }
        }
        if (source.trustedDomainSuffixes.size > MAX_TRUSTED_SUFFIXES) {
            errors += "$tag trustedDomainSuffixes exceeds maximum ($MAX_TRUSTED_SUFFIXES)"
        }
        val allowedRegistrable =
            setOfNotNull(
                baseHost?.let(DefaultSourceConfigValidator::registrableDomain),
                imageHost?.let(DefaultSourceConfigValidator::registrableDomain),
            )
        for (suffix in source.trustedDomainSuffixes) {
            val suffixRegistrable = DefaultSourceConfigValidator.registrableDomain(suffix)
            if (!DefaultSourceConfigValidator.isAllowedTrustedDomainSuffix(suffix)) {
                errors += "$tag trustedDomainSuffix '$suffix' is not an allowed non-public, non-shared domain"
            } else if (suffixRegistrable == null || suffixRegistrable !in allowedRegistrable) {
                errors += "$tag trustedDomainSuffix '$suffix' must share the registrable domain of baseUrl or imageBase"
            }
        }
        return buildSet {
            baseHost?.let(::add)
            imageHost?.let(::add)
            addAll(normalizedTrusted)
        }
    }

    private fun validateEndpoints(
        endpoints: Map<String, EndpointSpec>,
        allowedHosts: Set<String>,
        tag: String,
        errors: MutableList<String>,
    ) {
        for ((verb, spec) in endpoints) {
            if (spec.format.equals(FORBIDDEN_DILAR_FORMAT, ignoreCase = true)) {
                errors += "$tag endpoint '$verb' format '$FORBIDDEN_DILAR_FORMAT' is forbidden for external sources"
            }
            validateEndpointUrl(verb, spec.url, allowedHosts, tag, errors)
            validateCssSelector(spec.listSelector, "$tag endpoint '$verb' listSelector", errors)
            validateCssSelector(spec.lastPageLocator, "$tag endpoint '$verb' lastPageLocator", errors)
        }
    }

    private fun validateEndpointUrl(
        verb: String,
        rawUrl: String,
        allowedHosts: Set<String>,
        tag: String,
        errors: MutableList<String>,
    ) {
        val trimmed = rawUrl.trim()
        if (ALLOWED_URL_TEMPLATE_PREFIXES.any { trimmed.startsWith(it) }) {
            return
        }
        val sanitizedTemplate = trimmed.replace(TEMPLATE_VAR_REGEX, "x")
        val host =
            validateStrictHttpsUrl(
                url = sanitizedTemplate,
                fieldLabel = "$tag endpoint '$verb' url",
                rejectQuery = false,
                errors = errors,
            )
        if (host != null && host !in allowedHosts) {
            errors += "$tag endpoint '$verb' url host '$host' is not declared in baseUrl, imageBase, or trustedHosts"
        }
    }

    private fun validateFieldsAndSelectors(
        fields: Map<String, FieldSpec>,
        tag: String,
        errors: MutableList<String>,
    ) {
        for ((fieldKey, spec) in fields) {
            validateCssSelector(spec.selector, "$tag field '$fieldKey' selector", errors)
            validateCssSelector(spec.listSelector, "$tag field '$fieldKey' listSelector", errors)
            spec.fallbackSelectors.forEachIndexed { idx, sel ->
                validateCssSelector(sel, "$tag field '$fieldKey' fallbackSelectors[$idx]", errors)
            }
            validateTransforms(spec.transform, "$tag field '$fieldKey'", errors)
        }
    }

    private fun validateCssSelector(
        selector: String,
        label: String,
        errors: MutableList<String>,
    ) {
        if (selector.isEmpty()) return
        if (selector.length > MAX_SELECTOR_LENGTH) {
            errors += "$label exceeds maximum length ($MAX_SELECTOR_LENGTH)"
        }
        if (FORBIDDEN_CSS_REGEX_PATTERN.containsMatchIn(selector)) {
            errors += "$label contains forbidden regex CSS selector (:matches* or ~=)"
        }
    }

    private fun validateTransforms(
        transforms: List<TransformSpec>,
        label: String,
        errors: MutableList<String>,
    ) {
        for (transform in transforms) {
            if (transform.fn != "regex-replace" && transform.fn != "regex-extract") continue
            val pattern = transform.args["pattern"].orEmpty()
            if (pattern.length > MAX_REGEX_LENGTH) {
                errors += "$label transform '${transform.fn}' regex exceeds maximum length ($MAX_REGEX_LENGTH)"
            } else if (pattern.isNotEmpty() && !isSafePortableRegex(pattern)) {
                errors += "$label transform '${transform.fn}' contains unsafe or non-portable regex syntax"
            }
        }
    }

    @Suppress("ReturnCount")
    private fun validateStrictHttpsUrl(
        url: String,
        fieldLabel: String,
        rejectQuery: Boolean,
        errors: MutableList<String>,
    ): String? {
        if (url.isBlank() || '#' in url || '\\' in url || (rejectQuery && '?' in url)) {
            errors += "$fieldLabel must be a clean https URL"
            return null
        }
        val normalized = OpenSourceNamespace.normalizeRepoUrl(url)
        if (normalized == null) {
            errors += "$fieldLabel must be an https URL targeting a public multi-label ASCII domain"
            return null
        }
        return sourceBaseUrlHost(normalized)
    }

    companion object {
        const val MAX_SOURCES_PER_REPO = OpenSourceRepoParser.MAX_SOURCES_PER_REPO
        const val MAX_EXTERNAL_REPOS = OpenSourceRepoParser.MAX_EXTERNAL_REPOS
        const val MAX_SELECTOR_LENGTH = 256
        const val MAX_REGEX_LENGTH = 256
        const val MAX_TRUSTED_HOSTS = 4
        const val MAX_IDENTITY_HOSTS = 4
        const val MAX_TRUSTED_SUFFIXES = 2
        private const val FORBIDDEN_DILAR_FORMAT = "dilar-ecies-v16"

        private val ALLOWED_URL_TEMPLATE_PREFIXES =
            listOf("{baseUrl}", "{imageBase}", "{itemUrl}", "{chapterUrl}")
        private val TEMPLATE_VAR_REGEX = Regex("\\{[A-Za-z0-9_:-]+}")
        private val FORBIDDEN_CSS_REGEX_PATTERN =
            Regex("(?i):matches(?:own|wholetext|wholeowntext)?\\s*\\(|\\[[^\\]]*~=")
        private val UNSAFE_REGEX_FEATURE =
            Regex("""\(\?[=!<]|(?<!\\)\(\?>|(?<!\\)\\[1-9]|(?<!\\)\\k<|[+*?}]\+""")

        /**
         * Static portable ReDoS-safety check: rejects lookarounds, atomic groups, backreferences,
         * possessive quantifiers, and nested quantifiers (e.g. `(a+)+`, `(a|b*)+`).
         */
        @Suppress("ReturnCount", "TooGenericExceptionCaught")
        fun isSafePortableRegex(pattern: String): Boolean {
            if (pattern.length > MAX_REGEX_LENGTH) return false
            if (UNSAFE_REGEX_FEATURE.containsMatchIn(pattern)) return false
            if (hasNestedQuantifier(pattern)) return false
            return try {
                Regex(pattern)
                true
            } catch (_: Exception) {
                false
            }
        }

        @Suppress("CyclomaticComplexMethod", "NestedBlockDepth")
        private fun hasNestedQuantifier(pattern: String): Boolean {
            val groupHasQuantifier = ArrayDeque<Boolean>()
            var escaped = false
            var inCharClass = false
            var i = 0
            while (i < pattern.length) {
                val ch = pattern[i]
                if (escaped) {
                    escaped = false
                    i++
                    continue
                }
                if (ch == '\\') {
                    escaped = true
                    i++
                    continue
                }
                if (inCharClass) {
                    if (ch == ']') inCharClass = false
                    i++
                    continue
                }
                when (ch) {
                    '[' -> inCharClass = true
                    '(' -> groupHasQuantifier.addLast(false)
                    ')' -> {
                        val innerQuantified =
                            if (groupHasQuantifier.isNotEmpty()) groupHasQuantifier.removeLast() else false
                        val nextIdx = i + 1
                        val followedByQuantifier = nextIdx < pattern.length && isQuantifierStart(pattern, nextIdx)
                        if (innerQuantified && followedByQuantifier) {
                            return true
                        }
                        if ((innerQuantified || followedByQuantifier) && groupHasQuantifier.isNotEmpty()) {
                            groupHasQuantifier.removeLast()
                            groupHasQuantifier.addLast(true)
                        }
                    }
                    '*', '+', '{' -> {
                        val isQuant = ch != '{' || isBraceQuantifier(pattern, i)
                        if (isQuant) {
                            val nextIdx = if (ch == '{') pattern.indexOf('}', i) + 1 else i + 1
                            if (nextIdx in 1 until pattern.length && pattern[nextIdx] in "*+{") {
                                return true
                            }
                            if (groupHasQuantifier.isNotEmpty()) {
                                groupHasQuantifier.removeLast()
                                groupHasQuantifier.addLast(true)
                            }
                        }
                    }
                }
                i++
            }
            return false
        }

        private fun isQuantifierStart(
            pattern: String,
            index: Int,
        ): Boolean =
            when (pattern[index]) {
                '*', '+' -> true
                '{' -> isBraceQuantifier(pattern, index)
                else -> false
            }

        private fun isBraceQuantifier(
            pattern: String,
            start: Int,
        ): Boolean {
            val close = pattern.indexOf('}', start + 1)
            if (close <= start + 1) return false
            val inside = pattern.substring(start + 1, close)
            val parts = inside.split(',')
            return parts.size in 1..2 &&
                parts[0].isNotEmpty() &&
                parts[0].all { it in '0'..'9' } &&
                (parts.size == 1 || parts[1].isEmpty() || parts[1].all { it in '0'..'9' })
        }
    }
}
