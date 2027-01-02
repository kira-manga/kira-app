package me.manga.kira.domain.model.complaint

import me.manga.kira.core.error.AppError
import me.manga.kira.domain.model.feedback.ComplaintEditApplication
import me.manga.kira.domain.model.feedback.ComplaintReportApplication
import me.manga.kira.domain.model.feedback.ComplaintReportFailure
import me.manga.kira.domain.model.feedback.ComplaintReportRecovery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.time.Instant

class ComplaintModelEqualityTest {
    private val now = Instant.fromEpochSeconds(1_700_000_000L)

    private fun sampleFields(platform: ComplaintHistoryPlatform = ComplaintHistoryPlatform.DESKTOP) =
        ComplaintOwnerFields(
            id = "id-1",
            body = "secret body text",
            status = ComplaintHistoryStatus.Known(ComplaintStatus.OPEN),
            createdAt = now,
            updatedAt = now,
            version = 1L,
            actionTag = "\"complaint-id-1-v1\"",
            appVersion = "1.0.7",
            platform = platform,
            osVersion = "Linux",
            manufacturer = "Acme",
            deviceModel = "Workstation",
            closureReason = null,
        )

    @Test
    fun complaintModelsSupportStructuralEqualityWhileKeepingRedactedToString() {
        val statusA = ComplaintHistoryStatus.Known(ComplaintStatus.OPEN)
        val statusB = ComplaintHistoryStatus.Known(ComplaintStatus.OPEN)
        assertEquals(statusA, statusB)
        assertEquals(statusA.hashCode(), statusB.hashCode())
        assertEquals("ComplaintHistoryStatus.Known", statusA.toString())

        val fieldsA = sampleFields()
        val fieldsB = sampleFields()
        assertEquals(fieldsA, fieldsB)
        assertEquals(fieldsA.hashCode(), fieldsB.hashCode())
        assertFalse("secret body text" in fieldsA.toString())

        val reportA =
            ComplaintOwnerRow.Report(fieldsA, ComplaintHistoryType.Known(ComplaintType.TECHNICAL), "Secret Subject")
        val reportB =
            ComplaintOwnerRow.Report(fieldsB, ComplaintHistoryType.Known(ComplaintType.TECHNICAL), "Secret Subject")
        assertEquals(reportA, reportB)
        assertFalse("Secret Subject" in reportA.toString())

        val detailA = ComplaintDetail.Owned(reportA)
        val detailB = ComplaintDetail.Owned(reportB)
        assertEquals(detailA, detailB)
        assertFalse("Secret Subject" in detailA.toString())

        val historyA = ComplaintHistory.Backend(emptyList(), listOf(reportA))
        val historyB = ComplaintHistory.Backend(emptyList(), listOf(reportB))
        assertEquals(historyA, historyB)
        assertEquals(historyA.hashCode(), historyB.hashCode())
        assertEquals("ComplaintHistory.Backend(redacted)", historyA.toString())

        val editA = ComplaintEditApplication.Applied("id-1", 2L)
        val editB = ComplaintEditApplication.Applied("id-1", 2L)
        assertEquals(editA, editB)
        assertFalse("id-1" in editA.toString())

        val failureA = ComplaintReportFailure(AppError.Network.Timeout())
        val failureB = ComplaintReportFailure(AppError.Network.Timeout())
        assertEquals(failureA, failureB)
        assertEquals(ComplaintReportApplication.Applied("id-1", 1L), ComplaintReportApplication.Applied("id-1", 1L))
        assertEquals(ComplaintReportRecovery(emptyList(), failureA), ComplaintReportRecovery(emptyList(), failureB))
        assertNotEquals(
            ComplaintReportRecovery(emptyList(), failureA),
            ComplaintReportRecovery(emptyList(), null),
        )
    }

    @Test
    fun platformSupportsDesktopAndGracefulUnknownTokens() {
        assertEquals(ComplaintHistoryPlatform.ANDROID, ComplaintHistoryPlatform.fromWireToken("ANDROID"))
        assertEquals(ComplaintHistoryPlatform.IOS, ComplaintHistoryPlatform.fromWireToken("ios"))
        assertEquals(ComplaintHistoryPlatform.DESKTOP, ComplaintHistoryPlatform.fromWireToken("DESKTOP"))
        assertEquals(ComplaintHistoryPlatform.UNKNOWN, ComplaintHistoryPlatform.fromWireToken("WEB_NEXT"))
    }
}
