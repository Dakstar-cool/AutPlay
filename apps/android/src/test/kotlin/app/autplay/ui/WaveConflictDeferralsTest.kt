package app.autplay.ui

import app.autplay.application.recommendation.WaveAnswerTarget
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveConflictDeferralsTest {
    private val first = WaveConflictKey(
        WaveAnswerTarget("00000000-0000-4000-8000-000000000001", "running"), 3,
        "00000000-0000-4000-8000-000000000002", "00000000-0000-4000-8000-000000000003",
    )
    private val second = first.copy(target = first.target.copy(theme = "rock"))

    @Test fun laterSkipsOnlyThatConflictUntilNextResume() {
        val postponed = WaveConflictDeferrals()
        postponed.defer(first)
        assertFalse(postponed.allows(first.copy()))
        assertTrue(postponed.allows(second))
        assertTrue(postponed.allows(first.copy(target = first.target.copy(
            serverRecordingId = "00000000-0000-4000-8000-000000000004",
        ))))
        postponed.defer(second)
        assertFalse(postponed.allows(first))
        assertFalse(postponed.allows(second))
        postponed.onResume()
        assertTrue(postponed.allows(first))
        assertTrue(postponed.allows(second))
    }

    @Test fun aNewRevisionOrAnotherEventAtTheSameRevisionCanBeShownImmediately() {
        val postponed = WaveConflictDeferrals()
        postponed.defer(first)
        val nextId = "00000000-0000-4000-8000-000000000005"
        assertTrue(postponed.allows(first.copy(revision = 4)))
        assertTrue(postponed.allows(first.copy(localEventId = nextId)))
        assertTrue(postponed.allows(first.copy(remoteEventId = nextId)))
        assertFalse(postponed.allows(first))
    }

    @Test fun privateIdentifiersStayOutOfDiagnosticsAndOtherQueuesRemainIndependent() {
        val postponed = WaveConflictDeferrals()
        postponed.defer(first)
        assertTrue(WaveConflictDeferrals().allows(first))
        for (value in listOf(first.target.serverRecordingId, first.target.theme,
            first.localEventId, first.remoteEventId)) {
            assertFalse(value in first.toString())
            assertFalse(value in postponed.toString())
        }
    }
}
