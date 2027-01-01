package me.manga.kira.sources.engine

import me.manga.kira.sources.contracts.SourceConfigValidator
import me.manga.kira.sources.contracts.StrategyRegistry
import me.manga.kira.sources.contracts.ValidationResult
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
        if (document.schemaVersion != SUPPORTED_SCHEMA_VERSION || document.sources.size > MAX_SOURCES) {
            return ValidationResult.failed(errors)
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
        validateStaticHeaders(source, tag, errors)
        if (source.engine != "generic") return
        validateRegexTransforms(source, tag, errors)
        validateAppFilterHardening(source.filters, tag, errors)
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

    private fun isValidDomainOrIpv4Host(host: String): Boolean {
        val trimmed = host.removeSuffix(".")
        val usableRegName =
            host.isNotEmpty() &&
                host.all { it.code >= NON_ASCII_THRESHOLD || isAllowedAsciiHostChar(it) } &&
                trimmed.split('.').all { label ->
                    label.isNotEmpty() && label.length <= MAX_DNS_LABEL_LENGTH
                } &&
                trimmed.length <= MAX_DNS_NAME_LENGTH
        val lastLabel = trimmed.substringAfterLast('.')
        val numericLooking =
            lastLabel.isNotEmpty() &&
                (
                    lastLabel.all { it in '0'..'9' } ||
                        (lastLabel.startsWith("0x") && lastLabel.drop(2).all(::isAsciiHexChar))
                )
        return usableRegName && (!numericLooking || isCanonicalIpv4Host(host))
    }

    private fun isAllowedAsciiHostChar(ch: Char): Boolean =
        ch in 'a'..'z' ||
            ch in 'A'..'Z' ||
            ch in '0'..'9' ||
            ch in "-._~!$&'()*+,;="

    private fun isAsciiHexChar(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    private fun isCanonicalIpv4Host(host: String): Boolean {
        val octets = if (!host.startsWith('.') && !host.endsWith('.')) host.split('.') else emptyList()
        if (octets.size != IPV4_OCTET_COUNT) return false
        return octets.all { octet ->
            octet.length in 1..IPV4_MAX_OCTET_DIGITS &&
                octet.all { it in '0'..'9' } &&
                (octet.length == 1 || octet.first() != '0') &&
                (octet.toIntOrNull() ?: (IPV4_MAX_OCTET + 1)) <= IPV4_MAX_OCTET
        }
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
        private const val NON_ASCII_THRESHOLD = 0xA0
        private const val MAX_DNS_LABEL_LENGTH = 63
        private const val MAX_DNS_NAME_LENGTH = 253
        private const val IPV4_OCTET_COUNT = 4
        private const val IPV4_MAX_OCTET_DIGITS = 3
        private const val IPV4_MAX_OCTET = 255
        private const val MIN_PRINTABLE_ASCII = 0x20
        private const val MAX_PRINTABLE_ASCII = 0x7E
        private val PRINTABLE_ASCII = MIN_PRINTABLE_ASCII..MAX_PRINTABLE_ASCII
        private const val HTTP_TOKEN_PUNCTUATION = "!#\$%&'*+-.^_`|~"
    }
}
