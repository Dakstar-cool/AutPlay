package app.autplay.playback

import app.autplay.domain.wave.DriftAction
import app.autplay.domain.wave.WaveDriftDecision

/** One instance per playback command. Does not issue a seek or change correction timing. */
internal class WaveSeekTarget(private val scheduledInAdvance: Boolean) {
    private var consecutiveLateSamples = 0

    /** Call once per monitor sample, with the same measured position and monotonic time. */
    fun observe(decision: WaveDriftDecision, driftMs: Long, durationMs: Long): Long? {
        val action = (decision as? WaveDriftDecision.Correct)?.action
        consecutiveLateSamples = if (action != null && driftMs < -80L) {
            (consecutiveLateSamples + 1).coerceAtMost(3)
        } else {
            0
        }
        if (action !is DriftAction.Seek) return null
        val target = action.positionMs
        val compensate = scheduledInAdvance && consecutiveLateSamples == 3 &&
            target >= 0L && durationMs > target && durationMs - target > 2_000L
        consecutiveLateSamples = 0
        return if (compensate) target + 80L else target
    }
}
