package me.manga.kira.sources.contracts

/**
 * Returns the normalized host of an absolute HTTP(S) source URL, or `null` when [value] is not a
 * usable network origin.
 *
 * Source base URLs also live in a user-editable Room projection. Keep this check independent of
 * the signed-config validator so a corrupt or stale persisted value such as `about:about` cannot
 * override a valid immutable descriptor or be mistaken for a user-configured mirror.
 */
fun sourceBaseUrlHost(value: String): String? {
    if (SourceBaseUrlParser.hasUnsafeUrlChars(value)) return null
    val schemeEnd = value.indexOf("://")
    val hasScheme = schemeEnd > 0
    val scheme = if (hasScheme) value.substring(0, schemeEnd).lowercase() else ""
    val authority =
        if (hasScheme) {
            value
                .substring(schemeEnd + SCHEME_SEPARATOR_LENGTH)
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
        } else {
            ""
        }
    val host =
        when {
            !hasScheme || (scheme != "http" && scheme != "https") -> null
            authority.isEmpty() || '@' in authority || '%' in authority -> null
            authority.startsWith('[') -> SourceBaseUrlParser.bracketedHost(authority)
            else -> SourceBaseUrlParser.domainHost(authority)
        }
    return host?.lowercase()?.takeIf { it.isNotBlank() }
}

fun isValidSourceBaseUrl(value: String): Boolean = sourceBaseUrlHost(value) != null

/**
 * Validates a bare domain name or canonical IPv4 host (rejecting malformed dots, punctuation, or
 * non-canonical IPv4 literals).
 */
fun isValidDomainOrIpv4Host(host: String): Boolean {
    val trimmed = host.removeSuffix(".")
    val usableRegName =
        host.isNotEmpty() &&
            !host.startsWith('.') &&
            host.all { it.code >= NON_ASCII_THRESHOLD || SourceBaseUrlParser.isAllowedAsciiHostChar(it) } &&
            trimmed.isNotEmpty() &&
            trimmed.split('.').all { label ->
                label.isNotEmpty() && label.length <= MAX_DNS_LABEL_LENGTH
            } &&
            trimmed.length <= MAX_DNS_NAME_LENGTH
    val lastLabel = trimmed.substringAfterLast('.')
    val numericLooking =
        lastLabel.isNotEmpty() &&
            (
                lastLabel.all { it in '0'..'9' } ||
                    (
                        lastLabel.startsWith("0x", ignoreCase = true) &&
                            lastLabel.drop(2).all { SourceBaseUrlParser.isAsciiHex(it) }
                    )
            )
    return usableRegName && (!numericLooking || isCanonicalIpv4(host))
}

fun isCanonicalIpv4(host: String): Boolean {
    val dotCountValid =
        !host.startsWith('.') &&
            !host.endsWith('.') &&
            host.count { it == '.' } == IPV4_DOT_COUNT
    val octets = if (dotCountValid) host.split('.') else emptyList()
    if (octets.size != IPV4_OCTET_COUNT) return false
    return octets.all { octet ->
        octet.length in 1..IPV4_MAX_OCTET_DIGITS &&
            octet.all { it in '0'..'9' } &&
            (octet.length == 1 || octet.first() != '0') &&
            (octet.toIntOrNull() ?: (IPV4_MAX_OCTET + 1)) <= IPV4_MAX_OCTET
    }
}

private object SourceBaseUrlParser {
    fun hasUnsafeUrlChars(value: String): Boolean =
        value.isEmpty() ||
            value.any {
                it.isWhitespace() ||
                    it.code <= ASCII_SPACE ||
                    it.code in ASCII_DEL..C1_CONTROL_MAX ||
                    it == '\\'
            }

    fun bracketedHost(authority: String): String? {
        val closingBracket = authority.indexOf(']')
        val suffix = if (closingBracket > 1) authority.substring(closingBracket + 1) else ""
        val validSuffix = suffix.isEmpty() || isValidPortSuffix(suffix)
        return if (closingBracket > 1 && validSuffix) {
            authority.substring(1, closingBracket).takeIf(::isIpv6Literal)
        } else {
            null
        }
    }

    fun domainHost(authority: String): String? {
        val hasBrackets = '[' in authority || ']' in authority
        val separator = authority.lastIndexOf(':')
        val host = authority.substringBefore(':')
        val hasSingleSeparator = separator == authority.indexOf(':')
        val hasValidPort = separator < 0 || isValidPortSuffix(authority.substring(separator))
        return host.takeIf {
            !hasBrackets &&
                it.isNotEmpty() &&
                hasSingleSeparator &&
                hasValidPort &&
                isValidDomainOrIpv4Host(it)
        }
    }

    fun isAllowedAsciiHostChar(ch: Char): Boolean =
        ch in 'a'..'z' ||
            ch in 'A'..'Z' ||
            ch in '0'..'9' ||
            ch in "-._"

    fun isValidPortSuffix(suffix: String): Boolean {
        val digits = suffix.removePrefix(":")
        val validFormat = suffix.startsWith(':') && digits.isNotEmpty() && digits.all { it in '0'..'9' }
        return validFormat && digits.toIntOrNull()?.let { it in MIN_PORT..MAX_PORT } == true
    }

    fun isIpv6Literal(literal: String): Boolean {
        if (':' !in literal) return false
        val compression = literal.indexOf("::")
        val hasDoubleCompression = compression >= 0 && literal.indexOf("::", startIndex = compression + 2) >= 0
        val groups =
            if (hasDoubleCompression) {
                null
            } else if (compression >= 0) {
                val before = literal.substring(0, compression)
                val after = literal.substring(compression + 2)
                (if (before.isEmpty()) emptyList() else before.split(':')) +
                    (if (after.isEmpty()) emptyList() else after.split(':'))
            } else {
                literal.split(':')
            }
        return groups != null && isValidIpv6Groups(literal, groups, compressed = compression >= 0)
    }

    fun isValidIpv6Groups(
        literal: String,
        groups: List<String>,
        compressed: Boolean,
    ): Boolean {
        var width = 0
        val allValid =
            groups.withIndex().all { (index, group) ->
                if ('.' in group) {
                    val ok = index == groups.lastIndex && literal.endsWith(group) && isCanonicalIpv4(group)
                    if (ok) width += 2
                    ok
                } else {
                    val ok = group.length in 1..IPV6_MAX_GROUP_LENGTH && group.all(::isAsciiHex)
                    if (ok) width++
                    ok
                }
            }
        return allValid && if (compressed) width < IPV6_MAX_GROUPS else width == IPV6_MAX_GROUPS
    }

    fun isAsciiHex(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
}

private const val SCHEME_SEPARATOR_LENGTH = 3
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private const val C1_CONTROL_MAX = 0x9F
private const val NON_ASCII_THRESHOLD = 0xA0
private const val MAX_DNS_LABEL_LENGTH = 63
private const val MAX_DNS_NAME_LENGTH = 253
private const val MIN_PORT = 1
private const val MAX_PORT = 65_535
private const val IPV4_DOT_COUNT = 3
private const val IPV4_OCTET_COUNT = 4
private const val IPV4_MAX_OCTET_DIGITS = 3
private const val IPV4_MAX_OCTET = 255
private const val IPV6_MAX_GROUP_LENGTH = 4
private const val IPV6_MAX_GROUPS = 8
