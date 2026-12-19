package app.autplay.playback

import app.autplay.domain.wave.DriftAction
import app.autplay.domain.wave.WaveDriftDecision
import app.autplay.domain.wave.WaveDriftMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WaveSeekTargetTest {
    private val fast = WaveDriftDecision.Correct(DriftAction.Speed(1.02f))
    private val seek = WaveDriftDecision.Correct(DriftAction.Seek(6_000L))

    @Test fun onlyAnAlreadyOrderedSeekCanCompensateForPersistentDecoderDelay() {
        val target = WaveSeekTarget(scheduledInAdvance = true)
        val monitor = WaveDriftMonitor()
        val deltas = listOf(-168L, -134L, -97L, -162L)
        val targets = deltas.mapIndexed { index, drift ->
            val elapsed = (index + 1) * 2_000L
            val decision = monitor.sample(elapsed, 0, 60_000L, elapsed + drift, true, false)
            target.observe(decision, drift, 40_000L)
        }
        assertEquals(listOf(null, null, 6_080L, null), targets)
    }

    @Test fun lateEntryUnknownDurationAndTrackEndKeepTheRequestedPosition() {
        fun sample(early: Boolean, duration: Long): Long? {
            val target = WaveSeekTarget(early)
            repeat(2) { assertNull(target.observe(fast, -100L, duration)) }
            return target.observe(seek, -100L, duration)
        }
        assertEquals(6_000L, sample(false, 40_000L))
        assertEquals(6_000L, sample(true, -1L))
        assertEquals(6_000L, sample(true, 8_000L))
        assertEquals(6_080L, sample(true, 8_001L))
    }

    @Test fun aBreakInTheSequenceOrASeekResetsTheDelayHistory() {
        val target = WaveSeekTarget(scheduledInAdvance = true)
        for (middle in listOf(WaveDriftDecision.Wait, WaveDriftDecision.Degraded, fast)) {
            target.observe(fast, -100L, 40_000L)
            target.observe(middle, if (middle == fast) -80L else -100L, 40_000L)
            assertEquals(6_000L, target.observe(seek, -100L, 40_000L))
        }
        repeat(2) { target.observe(fast, -100L, 40_000L) }
        assertEquals(6_000L, target.observe(seek, 120L, 40_000L))
        assertEquals(6_000L, target.observe(seek, -260L, 40_000L))
    }
}
