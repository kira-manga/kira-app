package me.manga.kira.core.util

import kotlin.test.Test
import kotlin.test.assertEquals

class ByteSizeFormatTest {
    @Test
    fun nonPositiveValuesFormatAsZeroBytes() {
        assertEquals("0 B", formatBytes(0L))
        assertEquals("0 B", formatBytes(-1L))
        assertEquals("0 B", formatBytes(Long.MIN_VALUE))
    }

    @Test
    fun formatsUnitThresholdsCleanly() {
        assertEquals("1.0 B", formatBytes(1L))
        assertEquals("512.0 B", formatBytes(512L))
        assertEquals("1023.0 B", formatBytes(1023L))
        assertEquals("1.0 KB", formatBytes(1024L))
        assertEquals("1.5 KB", formatBytes(1536L))
        assertEquals("1.0 MB", formatBytes(1_048_576L))
        assertEquals("1.0 GB", formatBytes(1_073_741_824L))
        assertEquals("1.0 TB", formatBytes(1_099_511_627_776L))
    }

    @Test
    fun rollsOverRoundingBoundaryToNextUnitInsteadOf1024Point0() {
        assertEquals("1.0 MB", formatBytes(1_048_575L))
        assertEquals("1.0 GB", formatBytes(1_073_741_823L))
        assertEquals("1.0 TB", formatBytes(1_099_511_627_775L))
    }
}
