package me.manga.kira.sources.contracts

/**
 * Collision-proof API namespacing and URL canonicalization for unsigned external JSON repositories.
 *
 * - Official signed Kira sources use bare `api` keys (forbidden from containing `:` or starting
 *   with `ext:`).
 * - External repo sources are deterministically namespaced to `ext:<repoId>:<rawApi>`, where
 *   `repoId = sha256(canonicalHttpsUrl).take(16)` (64-bit lowercase hex).
 */
object OpenSourceNamespace {
    const val EXTERNAL_PREFIX = "ext:"
    const val REPO_ID_HEX_LENGTH = 16
    private val RAW_API_PATTERN = Regex("[A-Za-z0-9._-]{1,64}")
    private val REPO_ID_PATTERN = Regex("[0-9a-f]{16}")

    /** Computes the deterministic 16-hex-char repository identifier from a canonical HTTPS URL. */
    fun repoIdForUrl(canonicalHttpsUrl: String): String =
        sha256Hex(canonicalHttpsUrl.encodeToByteArray())
            .take(REPO_ID_HEX_LENGTH)

    /** Builds the canonical namespaced API key for a source inside an external repository. */
    fun namespacedApi(
        repoId: String,
        rawApi: String,
    ): String {
        require(REPO_ID_PATTERN.matches(repoId)) { "invalid external repoId" }
        require(isValidRawApi(rawApi)) { "invalid external rawApi" }
        return "$EXTERNAL_PREFIX$repoId:$rawApi"
    }

    /** Returns true when [api] belongs to the external unsigned repository keyspace. */
    fun isExternalApi(api: String): Boolean = api.startsWith(EXTERNAL_PREFIX, ignoreCase = true)

    /** Extracts the 16-hex `repoId` from `ext:<repoId>:<rawApi>`, or null if malformed. */
    fun repoIdFromApi(api: String): String? {
        if (!api.startsWith(EXTERNAL_PREFIX)) return null
        val rest = api.removePrefix(EXTERNAL_PREFIX)
        val sep = rest.indexOf(':')
        return if (sep <= 0 || sep == rest.lastIndex) {
            null
        } else {
            val repoId = rest.substring(0, sep)
            val rawApi = rest.substring(sep + 1)
            repoId.takeIf { REPO_ID_PATTERN.matches(it) && isValidRawApi(rawApi) }
        }
    }

    /** Extracts the raw source api from `ext:<repoId>:<rawApi>`, or null if malformed. */
    fun rawApiFromExternal(api: String): String? {
        val repoId = repoIdFromApi(api) ?: return null
        return api.removePrefix("$EXTERNAL_PREFIX$repoId:")
    }

    /** Returns true when [rawApi] matches `[A-Za-z0-9._-]{1,64}` (no `:`, whitespace, or control chars). */
    fun isValidRawApi(rawApi: String): Boolean = RAW_API_PATTERN.matches(rawApi)

    /** Returns true when [api] is legal in the official signed Kira catalog (no `:` or `ext:` prefix). */
    fun isOfficialApiAllowed(api: String): Boolean =
        api.isNotBlank() &&
            api == api.trim() &&
            !isExternalApi(api) &&
            ':' !in api &&
            api.none { (it != ' ' && it.isWhitespace()) || it.code < ASCII_PRINTABLE_MIN || it.code == ASCII_DEL }

    /**
     * Normalizes an external repository URL for deduplication and deterministic `repoId` hashing.
     * Requires strict `https://`, ASCII public multi-label host (no IP literals, no local/private
     * TLDs, no credentials, no fragments). Returns null when rejected.
     */
    @Suppress("ReturnCount")
    fun normalizeRepoUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (!isCleanRepoUrlString(trimmed)) return null
        val rest = extractHttpsRest(trimmed) ?: return null
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        val (rawHost, port) = parsePublicHttpsAuthority(authority) ?: return null
        val portSuffix = if (port == DEFAULT_HTTPS_PORT) "" else ":$port"
        val rawPathAndQuery = rest.substring(authorityEnd)
        val pathAndQuery =
            when {
                rawPathAndQuery.isEmpty() -> "/"
                rawPathAndQuery.startsWith('?') -> "/$rawPathAndQuery"
                else -> rawPathAndQuery
            }
        return "https://$rawHost$portSuffix$pathAndQuery"
    }

    /**
     * Checks that [host] is a public multi-label ASCII DNS host (no IP literals, no localhost,
     * `.local`, `.internal`, `.arpa`, `.home.arpa`, single-label names, or non-ASCII characters).
     */
    @Suppress("ReturnCount")
    fun isPublicAsciiDomainHost(host: String): Boolean {
        val normalized = host.lowercase().removeSuffix(".")
        if (normalized.isEmpty() || normalized.length > MAX_DNS_LENGTH) return false
        if (!normalized.all(::isAsciiDnsChar) || isCanonicalIpv4(normalized)) return false
        val labels = normalized.split('.')
        if (labels.size < 2 || !labels.all(::isValidDnsLabel)) return false
        if (labels.last().all { it in '0'..'9' }) return false
        return !isForbiddenPublicHost(normalized)
    }

    /** Pure-Kotlin FIPS 180-4 SHA-256 hex digest (deterministic across Android, iOS, Desktop JVM). */
    fun sha256Hex(bytes: ByteArray): String {
        val digest = computeSha256Bytes(bytes)
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and BYTE_MASK
            out[i * 2] = HEX_CHARS[v ushr NIBBLE_SHIFT]
            out[i * 2 + 1] = HEX_CHARS[v and NIBBLE_MASK]
        }
        return out.concatToString()
    }

    private const val DEFAULT_HTTPS_PORT = 443
    private const val MAX_DNS_LENGTH = 253
    private const val ASCII_PRINTABLE_MIN = 0x20
    private const val ASCII_DEL = 0x7F
    private const val BYTE_MASK = 0xFF
    private const val NIBBLE_SHIFT = 4
    private const val NIBBLE_MASK = 0x0F
    private const val HEX_CHARS = "0123456789abcdef"
}

private const val REPO_SCHEME_SEP_LEN = 3
private const val REPO_DEFAULT_HTTPS_PORT = 443
private const val REPO_MIN_PORT = 1
private const val REPO_MAX_PORT = 65_535
private const val REPO_MAX_LABEL_LENGTH = 63
private const val REPO_ASCII_PRINTABLE_MIN = 0x20
private const val REPO_ASCII_DEL = 0x7F
private const val DISALLOWED_AUTHORITY_CHARS = "@[]"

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

private fun isCleanRepoUrlString(trimmed: String): Boolean =
    trimmed.isNotEmpty() &&
        '#' !in trimmed &&
        '\\' !in trimmed &&
        trimmed.none { it.isWhitespace() || it.code < REPO_ASCII_PRINTABLE_MIN || it.code >= REPO_ASCII_DEL }

private fun extractHttpsRest(trimmed: String): String? {
    val schemeSep = trimmed.indexOf("://")
    if (schemeSep <= 0) return null
    val scheme = trimmed.substring(0, schemeSep).lowercase()
    return if (scheme == "https") trimmed.substring(schemeSep + REPO_SCHEME_SEP_LEN) else null
}

@Suppress("ReturnCount")
private fun parsePublicHttpsAuthority(authority: String): Pair<String, Int>? {
    if (authority.isEmpty() || authority.any { it in DISALLOWED_AUTHORITY_CHARS }) return null
    val colonIdx = authority.indexOf(':')
    if (colonIdx != authority.lastIndexOf(':')) return null
    val rawHost = (if (colonIdx >= 0) authority.substring(0, colonIdx) else authority).lowercase().removeSuffix(".")
    if (!OpenSourceNamespace.isPublicAsciiDomainHost(rawHost)) return null
    val port =
        if (colonIdx >= 0) {
            val portRaw = authority.substring(colonIdx + 1)
            portRaw
                .takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }
                ?.toIntOrNull()
                ?.takeIf { it in REPO_MIN_PORT..REPO_MAX_PORT }
                ?: return null
        } else {
            REPO_DEFAULT_HTTPS_PORT
        }
    return rawHost to port
}

private fun isAsciiDnsChar(ch: Char): Boolean = ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.'

private fun isValidDnsLabel(label: String): Boolean =
    label.isNotEmpty() && label.length <= REPO_MAX_LABEL_LENGTH && !label.startsWith('-') && !label.endsWith('-')

private fun isForbiddenPublicHost(normalized: String): Boolean =
    normalized == "localhost" || FORBIDDEN_TLDS.any { normalized == it || normalized.endsWith(".$it") }

@Suppress("MagicNumber", "LongMethod")
private fun computeSha256Bytes(message: ByteArray): ByteArray {
    val bitLen = message.size.toLong() * 8L
    val paddedLen = ((message.size + 9 + 63) / 64) * 64
    val padded = ByteArray(paddedLen)
    message.copyInto(padded)
    padded[message.size] = 0x80.toByte()
    for (i in 0 until 8) {
        padded[paddedLen - 1 - i] = ((bitLen ushr (i * 8)) and 0xFFL).toByte()
    }

    var h0 = 0x6a09e667
    var h1 = -0x4498517b // 0xbb67ae85
    var h2 = 0x3c6ef372
    var h3 = -0x5ab00ac6 // 0xa54ff53a
    var h4 = 0x510e527f
    var h5 = -0x64fa9774 // 0x9b05688c
    var h6 = 0x1f83d9ab
    var h7 = 0x5be0cd19

    val w = IntArray(64)
    var offset = 0
    while (offset < paddedLen) {
        for (i in 0 until 16) {
            val base = offset + i * 4
            w[i] =
                ((padded[base].toInt() and 0xFF) shl 24) or
                ((padded[base + 1].toInt() and 0xFF) shl 16) or
                ((padded[base + 2].toInt() and 0xFF) shl 8) or
                (padded[base + 3].toInt() and 0xFF)
        }
        for (i in 16 until 64) {
            val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
            val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }

        var a = h0
        var b = h1
        var c = h2
        var d = h3
        var e = h4
        var f = h5
        var g = h6
        var h = h7

        for (i in 0 until 64) {
            val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val ch = (e and f) xor (e.inv() and g)
            val temp1 = h + s1 + ch + SHA256_K[i] + w[i]
            val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val temp2 = s0 + maj

            h = g
            g = f
            f = e
            e = d + temp1
            d = c
            c = b
            b = a
            a = temp1 + temp2
        }

        h0 += a
        h1 += b
        h2 += c
        h3 += d
        h4 += e
        h5 += f
        h6 += g
        h7 += h
        offset += 64
    }

    val result = ByteArray(32)
    val state = intArrayOf(h0, h1, h2, h3, h4, h5, h6, h7)
    for (i in state.indices) {
        val v = state[i]
        result[i * 4] = (v ushr 24).toByte()
        result[i * 4 + 1] = (v ushr 16).toByte()
        result[i * 4 + 2] = (v ushr 8).toByte()
        result[i * 4 + 3] = v.toByte()
    }
    return result
}

@Suppress("MagicNumber")
private val SHA256_K =
    intArrayOf(
        0x428a2f98,
        0x71374491,
        -0x4a3f0431,
        -0x164a245b,
        0x3956c25b,
        0x59f111f1,
        -0x6dc07d5c,
        -0x54e3a12b,
        -0x27f85568,
        0x12835b01,
        0x243185be,
        0x550c7dc3,
        0x72be5d74,
        -0x7f214e02,
        -0x6423f959,
        -0x3e640e8c,
        -0x1b64963f,
        -0x1041b87a,
        0x0fc19dc6,
        0x240ca1cc,
        0x2de92c6f,
        0x4a7484aa,
        0x5cb0a9dc,
        0x76f988da,
        -0x67c1aeae,
        -0x57ce3993,
        -0x4ffcd838,
        -0x40a68039,
        -0x391ff40d,
        -0x2a586eb9,
        0x06ca6351,
        0x14292967,
        0x27b70a85,
        0x2e1b2138,
        0x4d2c6dfc,
        0x53380d13,
        0x650a7354,
        0x766a0abb,
        -0x7e3d36d2,
        -0x6d8dd37b,
        -0x5d40175f,
        -0x57e599b5,
        -0x3db47490,
        -0x3893ae5d,
        -0x2e6d17e7,
        -0x2966f9dc,
        -0x0bf1ca7b,
        0x106aa070,
        0x19a4c116,
        0x1e376c08,
        0x2748774c,
        0x34b0bcb5,
        0x391c0cb3,
        0x4ed8aa4a,
        0x5b9cca4f,
        0x682e6ff3,
        0x748f82ee,
        0x78a5636f,
        -0x7b3787ec,
        -0x7338fdf8,
        -0x6f410006,
        -0x5baf9315,
        -0x41065c09,
        -0x398e870e,
    )
