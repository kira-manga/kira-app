package me.manga.kira.ui.complaint

import kotlin.test.Test
import kotlin.test.assertEquals

class ClosureReasonParseTest {
    @Test
    fun parsesAnchoredColonPrefixes() {
        assertEquals(
            ParsedClosureReason(ClosureReasonType.DONE, "Fixed in v2.1"),
            ClosureReasonType.parse("done: Fixed in v2.1"),
        )
        assertEquals(
            ParsedClosureReason(ClosureReasonType.DONE_WAIT_UPDATE, "Wait for next release"),
            ClosureReasonType.parse("done_and_wait_update: Wait for next release"),
        )
        assertEquals(
            ParsedClosureReason(ClosureReasonType.DONE_WAIT_UPDATE, "Ships in 3.0"),
            ClosureReasonType.parse("Done and wait update : Ships in 3.0"),
        )
        assertEquals(
            ParsedClosureReason(ClosureReasonType.PINNED, "See FAQ entry"),
            ClosureReasonType.parse("  PINNED : See FAQ entry "),
        )
        assertEquals(
            ParsedClosureReason(ClosureReasonType.OTHER, "Duplicate report"),
            ClosureReasonType.parse("other: Duplicate report"),
        )
    }

    @Test
    fun parsesDashSeparatorsAndExactSingleTokens() {
        assertEquals(
            ParsedClosureReason(ClosureReasonType.DONE, "Patched upstream"),
            ClosureReasonType.parse("done - Patched upstream"),
        )
        assertEquals(
            ParsedClosureReason(ClosureReasonType.DONE_WAIT_UPDATE, "Queued for release"),
            ClosureReasonType.parse("done_and_wait_update - Queued for release"),
        )
        assertEquals(
            ParsedClosureReason(ClosureReasonType.PINNED, ""),
            ClosureReasonType.parse("pinned"),
        )
        assertEquals(
            ParsedClosureReason(ClosureReasonType.DONE, ""),
            ClosureReasonType.parse("DONE"),
        )
        assertEquals(
            ParsedClosureReason(ClosureReasonType.DONE_WAIT_UPDATE, ""),
            ClosureReasonType.parse("done and wait update"),
        )
    }

    @Test
    fun doesNotMisclassifyFreeFormBodyContainingKeywords() {
        val samples =
            listOf(
                "Still not done yet",
                "We will wait for an update once done",
                "The pinned announcement does not match",
                "Note: not done because source is offline",
                "done-ish workaround",
            )
        samples.forEach { text ->
            assertEquals(
                ParsedClosureReason(ClosureReasonType.OTHER, text),
                ClosureReasonType.parse(text),
                "Free-form reason must resolve to OTHER: $text",
            )
            assertEquals(ClosureReasonType.OTHER, ClosureReasonType.fromString(text))
        }
    }

    @Test
    fun handlesNullAndBlankReasons() {
        assertEquals(ParsedClosureReason(ClosureReasonType.OTHER, ""), ClosureReasonType.parse(null))
        assertEquals(ParsedClosureReason(ClosureReasonType.OTHER, ""), ClosureReasonType.parse("   "))
        assertEquals(ClosureReasonType.OTHER, ClosureReasonType.fromString(null))
    }
}
