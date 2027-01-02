package me.manga.kira.presentation.sourceaccess

/** Client-side validation error for an external JSON repository URL before network fetch. */
enum class RepoUrlValidationError {
    HTTPS_REQUIRED,
    INVALID_URL,
}

/**
 * Pure-Kotlin HTTPS repository URL validator for `:presentation` (mirrors
 * `OpenSourceNamespace.normalizeRepoUrl` without depending on `:sources:contracts`).
 */
internal object RepoUrlValidator {
    @Suppress("ReturnCount")
    fun validate(rawUrl: String): RepoUrlValidationError? {
        val trimmed = rawUrl.trim()
        val schemeError = validateScheme(trimmed)
        if (schemeError != null) return schemeError
        if (hasForbiddenUrlChars(trimmed)) return RepoUrlValidationError.INVALID_URL

        val schemeSep = trimmed.indexOf("://")
        val authority = extractAuthority(trimmed, schemeSep)
        return if (isValidAuthority(authority)) null else RepoUrlValidationError.INVALID_URL
    }

    @Suppress("ReturnCount")
    private fun validateScheme(trimmed: String): RepoUrlValidationError? {
        if (trimmed.isEmpty()) return RepoUrlValidationError.INVALID_URL
        if (trimmed.startsWith("http://", ignoreCase = true)) return RepoUrlValidationError.HTTPS_REQUIRED
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return RepoUrlValidationError.INVALID_URL
        val scheme = trimmed.substring(0, schemeSep).lowercase()
        return if (scheme == "https") null else RepoUrlValidationError.HTTPS_REQUIRED
    }

    private fun hasForbiddenUrlChars(trimmed: String): Boolean {
        val hasSlashOrFragment = '#' in trimmed || '\\' in trimmed
        val hasControlOrSpace =
            trimmed.any { it.isWhitespace() || it.code < ASCII_PRINTABLE_MIN || it.code >= ASCII_DEL }
        return hasSlashOrFragment || hasControlOrSpace
    }

    private fun extractAuthority(
        trimmed: String,
        schemeSep: Int,
    ): String {
        val rest = trimmed.substring(schemeSep + SCHEME_SEP_LEN)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        return rest.substring(0, authorityEnd)
    }

    @Suppress("ReturnCount")
    private fun isValidAuthority(authority: String): Boolean {
        if (authority.isEmpty() || authority.any { it in FORBIDDEN_AUTHORITY_CHARS }) return false
        val colonIdx = authority.indexOf(':')
        if (colonIdx != authority.lastIndexOf(':')) return false
        val rawHost = (if (colonIdx >= 0) authority.substring(0, colonIdx) else authority).lowercase().removeSuffix(".")
        if (!isPublicAsciiDomainHost(rawHost)) return false
        return colonIdx < 0 || isValidPort(authority.substring(colonIdx + 1))
    }

    private fun isValidPort(portRaw: String): Boolean {
        val digitsOnly = portRaw.isNotEmpty() && portRaw.all { it in '0'..'9' }
        val port = if (digitsOnly) portRaw.toIntOrNull() else null
        return port != null && port in MIN_PORT..MAX_PORT
    }

    @Suppress("ReturnCount")
    private fun isPublicAsciiDomainHost(host: String): Boolean {
        if (host.isEmpty() || host.length > MAX_DNS_LENGTH) return false
        if (!host.all(::isAllowedHostChar) || isCanonicalIpv4(host)) return false
        val labels = host.split('.')
        if (labels.size < 2 || !labels.all(::isValidDnsLabel)) return false
        if (labels.last().all { it in '0'..'9' }) return false
        return host != "localhost" && FORBIDDEN_TLDS.none { host == it || host.endsWith(".$it") }
    }

    private fun isAllowedHostChar(ch: Char): Boolean {
        val isAlphanumeric = ch in 'a'..'z' || ch in '0'..'9'
        return isAlphanumeric || ch == '-' || ch == '.'
    }

    private fun isValidDnsLabel(label: String): Boolean {
        val validLength = label.length in 1..MAX_LABEL_LENGTH
        return validLength && !label.startsWith('-') && !label.endsWith('-')
    }

    private fun isCanonicalIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != IPV4_OCTETS) return false
        return parts.all { part ->
            part.isNotEmpty() &&
                part.length <= MAX_OCTET_DIGITS &&
                part.all { it in '0'..'9' } &&
                (part.toIntOrNull() in 0..MAX_OCTET_VALUE)
        }
    }

    private const val SCHEME_SEP_LEN = 3
    private const val MIN_PORT = 1
    private const val MAX_PORT = 65_535
    private const val MAX_DNS_LENGTH = 253
    private const val MAX_LABEL_LENGTH = 63
    private const val ASCII_PRINTABLE_MIN = 0x20
    private const val ASCII_DEL = 0x7F
    private const val IPV4_OCTETS = 4
    private const val MAX_OCTET_DIGITS = 3
    private const val MAX_OCTET_VALUE = 255
    private val FORBIDDEN_AUTHORITY_CHARS = setOf('@', '[', ']')

    private val FORBIDDEN_TLDS =
        setOf(
            "localhost",
            "local",
            "internal",
            "arpa",
            "localdomain",
            "lan",
            "home",
            "corp",
            "intranet",
        )
}
