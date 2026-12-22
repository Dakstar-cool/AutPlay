package app.autplay.playback

import app.autplay.data.settings.StreamQuality

/** The user's choice is durable. A network fallback belongs to one queue occurrence only. */
internal class StreamQualityPolicy {
    var preferred = StreamQuality.ORIGINAL
        private set
    private var owner: PlaybackRecoveryOwner? = null
    private var override: StreamQuality? = null
    private var stalledSince: Long? = null
    private var lastPosition = -1L

    fun reset(preference: StreamQuality = preferred) {
        preferred = preference
        owner = null
        override = null
        clearDelay()
    }

    fun clearDelay() {
        stalledSince = null
        lastPosition = -1L
    }

    fun economy(current: PlaybackRecoveryOwner?): Boolean =
        (if (current != null && owner == current) override ?: preferred else preferred) == StreamQuality.ECONOMY

    fun select(current: PlaybackRecoveryOwner?) {
        if (owner == current) return
        reset()
        owner = current
    }

    fun delayed(
        current: PlaybackRecoveryOwner?, now: Long, positionMs: Long, buffering: Boolean,
    ): Boolean {
        select(current)
        if (!buffering || current == null || override != null || preferred != StreamQuality.ORIGINAL) {
            clearDelay()
            return false
        }
        if (lastPosition != positionMs || stalledSince == null) stalledSince = now
        lastPosition = positionMs
        if (now - requireNotNull(stalledSince) < STALL_MS) return false
        return failure(current, transient = true, unsupported = false)
    }

    fun failure(current: PlaybackRecoveryOwner?, transient: Boolean, unsupported: Boolean): Boolean {
        select(current)
        if (current == null || override == StreamQuality.ORIGINAL) return false
        override = when {
            unsupported && economy(current) -> StreamQuality.ORIGINAL
            transient && !economy(current) -> StreamQuality.ECONOMY
            else -> return false
        }
        clearDelay()
        return true
    }

    private companion object {
        const val STALL_MS = 3_000L
    }
}
