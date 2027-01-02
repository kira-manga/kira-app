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
        if (trimmed.isEmpty()) return RepoUrlValidationError.INVALID_URL
        if (trimmed.startsWith("http://", ignoreCase = true)) return RepoUrlValidationError.HTTPS_REQUIRED

        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return RepoUrlValidationError.INVALID_URL
        val scheme = trimmed.substring(0, schemeSep).lowercase()
        if (scheme != "https") return RepoUrlValidationError.HTTPS_REQUIRED

        if ('#' in trimmed || '\\' in trimmed) return RepoUrlValidationError.INVALID_URL
        if (trimmed.any { it.isWhitespace() || it.code < ASCII_PRINTABLE_MIN || it.code >= ASCII_DEL }) {
            return RepoUrlValidationError.INVALID_URL
        }

        val rest = trimmed.substring(schemeSep + SCHEME_SEP_LEN)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        if (authority.isEmpty() || '@' in authority || '[' in authority || ']' in authority) {
            return RepoUrlValidationError.INVALID_URL
        }

        val colonIdx = authority.indexOf(':')
        if (colonIdx != authority.lastIndexOf(':')) return RepoUrlValidationError.INVALID_URL
        val rawHost = (if (colonIdx >= 0) authority.substring(0, colonIdx) else authority).lowercase().removeSuffix(".")
        if (!isPublicAsciiDomainHost(rawHost)) return RepoUrlValidationError.INVALID_URL

        if (colonIdx >= 0) {
            val portRaw = authority.substring(colonIdx + 1)
            if (portRaw.isEmpty() || !portRaw.all { it in '0'..'9' }) return RepoUrlValidationError.INVALID_URL
            val port = portRaw.toIntOrNull() ?: return RepoUrlValidationError.INVALID_URL
            if (port !in MIN_PORT..MAX_PORT) return RepoUrlValidationError.INVALID_URL
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun isPublicAsciiDomainHost(host: String): Boolean {
        if (host.isEmpty() || host.length > MAX_DNS_LENGTH) return false
        if (!host.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '.' }) return false
        if (isCanonicalIpv4(host)) return false
        val labels = host.split('.')
        if (labels.size < 2) return false
        if (labels.any { it.isEmpty() || it.length > MAX_LABEL_LENGTH || it.startsWith('-') || it.endsWith('-') }) {
            return false
        }
        if (labels.last().all { it in '0'..'9' }) return false
        if (host == "localhost" || FORBIDDEN_TLDS.any { host == it || host.endsWith(".$it") }) return false
        return true
    }

    private fun isCanonicalIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != IPV4_OCTETS) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= MAX_OCTET_DIGITS && part.all { it in '0'..'9' } &&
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
