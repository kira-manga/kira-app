package me.manga.kira.data.local.entity

import me.manga.kira.core.identity.CanonicalUrlNormalizer

internal fun defaultCanonicalKey(rawUrl: String): String = CanonicalUrlNormalizer.canonicalizeUrl(rawUrl, "")

internal fun defaultStorageUuid(
    api: String,
    canonicalKey: String,
): String {
    val h1 = fnv1a64("kira-uuid-a:$api:$canonicalKey").toString(HEX_RADIX).padStart(LONG_HEX_LEN, '0')
    val h2 = fnv1a64("kira-uuid-b:$canonicalKey:$api").toString(HEX_RADIX).padStart(LONG_HEX_LEN, '0')
    return "${h1.substring(0, SEG1)}-${h1.substring(SEG1, SEG2)}-${h1.substring(SEG2, LONG_HEX_LEN)}-" +
        "${h2.substring(0, SEG4)}-${h2.substring(SEG4, LONG_HEX_LEN)}"
}

private fun fnv1a64(input: String): ULong {
    var hash = FNV_OFFSET_BASIS
    for (byte in input.encodeToByteArray()) {
        hash = hash xor (byte.toUInt() and BYTE_MASK).toULong()
        hash *= FNV_PRIME
    }
    return hash
}

private const val HEX_RADIX = 16
private const val LONG_HEX_LEN = 16
private const val SEG1 = 8
private const val SEG2 = 12
private const val SEG4 = 4
private const val BYTE_MASK = 0xFFu
private const val FNV_OFFSET_BASIS = 0xcbf29ce484222325uL
private const val FNV_PRIME = 0x100000001b3uL
