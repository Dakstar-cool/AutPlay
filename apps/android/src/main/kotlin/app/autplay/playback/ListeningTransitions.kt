package app.autplay.playback

import androidx.media3.common.Player

internal enum class ListeningEnd { MANUAL_NEXT, AUTO, SLEEP_TIMER, ERROR, EXIT }

/** Accessed on the player looper, before the service queues any Room work. */
internal class ListeningTransitions {
    private var next: Pair<String, String>? = null
    private var interruption: Pair<String, ListeningEnd>? = null

    /**
     * ExoPlayer reports the seek discontinuity synchronously. Restrict the intent to this
     * call so a no-op, blocked seek or queue replacement cannot turn a later seek into a skip.
     */
    fun manualNext(from: String?, target: String?, playing: Boolean, move: () -> Unit) {
        next = if (playing && from != null && target != null && from != target) from to target else null
        try {
            move()
        } finally {
            next = null
        }
    }

    /** Timer pause and recoverable errors preserve the checkpoint until playback resumes or exits. */
    fun interrupted(entry: String?, cause: ListeningEnd) {
        require(cause == ListeningEnd.SLEEP_TIMER || cause == ListeningEnd.ERROR)
        if (entry != null) interruption = entry to cause
    }

    fun resumed(entry: String?) {
        if (interruption?.first == entry) interruption = null
    }

    fun departure(from: String, to: String?, discontinuity: Int): ListeningEnd {
        val requested = next
        next = null
        val cause = when {
            discontinuity == Player.DISCONTINUITY_REASON_AUTO_TRANSITION -> ListeningEnd.AUTO
            discontinuity == Player.DISCONTINUITY_REASON_SEEK &&
                requested != null && requested.first == from && requested.second == to -> ListeningEnd.MANUAL_NEXT
            else -> ListeningEnd.EXIT
        }
        return finish(from, cause)
    }

    fun finish(entry: String, fallback: ListeningEnd): ListeningEnd {
        val recorded = interruption?.takeIf { it.first == entry } ?: return fallback
        interruption = null
        return recorded.second
    }
}
