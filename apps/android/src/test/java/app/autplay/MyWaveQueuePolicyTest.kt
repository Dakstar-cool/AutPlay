package app.autplay

import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.playback.OrdinaryQueueReplacementGuard
import app.autplay.ui.core.SingleFlightActionGate
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MyWaveQueuePolicyTest {
    @Test fun aRepeatCannotReplaceTheNewQueueEvenBeforeTheScreenObservesIt() {
        for (type in listOf("USER", "LIBRARY", "SEARCH", "PLAYLIST")) {
            val displayed = ActiveQueueContext.Loaded("old", "track", type)
            val old = OrdinaryQueueReplacementGuard("old", type, null)
            val new = OrdinaryQueueReplacementGuard("new", "USER", null)
            val gate = SingleFlightActionGate()
            assertTrue(gate.begin("play:my-wave"))
            assertFalse(gate.begin("play:my-wave"))
            assertTrue(old.matchesWaveSource(displayed))
            gate.complete("play:my-wave")
            assertFalse(new.matchesWaveSource(displayed))
            assertFalse(new.matchesWaveSource(ActiveQueueContext.Absent))
            assertFalse(old.matchesWaveSource(ActiveQueueContext.Loading))
            assertFalse(old.matchesWaveSource(ActiveQueueContext.Unavailable))
            assertFalse(old.copy(queueType = "WAVE").matchesWaveSource(displayed))
        }
        assertTrue(OrdinaryQueueReplacementGuard(null, null, null).matchesWaveSource(ActiveQueueContext.Absent))
    }

    @Test fun startingAnotherQueueOrJoiningARoomInvalidatesAPendingReturn() {
        val selection = AtomicLong()
        var allowed = true
        val first = beginWaveSelection(selection) { allowed }
        assertTrue(first())
        val later = beginWaveSelection(selection) { allowed }
        assertFalse(first())
        assertTrue(later())
        allowed = false
        assertFalse(later())
    }

    @Test fun onlyAbsentOrKnownOrdinaryQueuesAllowPersonalPlayback() {
        assertTrue(canStartMyWave(ActiveQueueContext.Absent, false))
        for (type in listOf("USER", "LIBRARY", "SEARCH", "PLAYLIST")) {
            assertTrue(canStartMyWave(ActiveQueueContext.Loaded("queue", "entry", type), false))
        }
        for (type in listOf("WAVE", "GUEST_WAVE", "FUTURE")) {
            assertFalse(canStartMyWave(ActiveQueueContext.Loaded("queue", "entry", type), false))
        }
        assertFalse(canStartMyWave(ActiveQueueContext.Loading, false))
        assertFalse(canStartMyWave(ActiveQueueContext.Unavailable, false))
    }

    @Test fun joinedRoomBlocksPersonalPlaybackEvenBeforeItsQueueIsPrepared() {
        assertFalse(canStartMyWave(ActiveQueueContext.Absent, true))
        assertFalse(canStartMyWave(ActiveQueueContext.Loaded("queue", "entry", "USER"), true))
    }
}
