package me.manga.kira.data.local.entity

import kotlin.random.Random

internal fun defaultCanonicalKey(rawUrl: String): String = rawUrl.trim()

internal fun generateStorageUuid(): String {
    val high =
        Random
            .nextLong()
            .toULong()
            .toString(HEX_RADIX)
            .padStart(LONG_HEX_LEN, '0')
    val low =
        Random
            .nextLong()
            .toULong()
            .toString(HEX_RADIX)
            .padStart(LONG_HEX_LEN, '0')
    return "${high.substring(0, SEG1)}-${high.substring(SEG1, SEG2)}-${high.substring(SEG2, LONG_HEX_LEN)}-" +
        "${low.substring(0, SEG4)}-${low.substring(SEG4, LONG_HEX_LEN)}"
}

private const val HEX_RADIX = 16
private const val LONG_HEX_LEN = 16
private const val SEG1 = 8
private const val SEG2 = 12
private const val SEG4 = 4
