package app.autplay.playback

import app.autplay.data.local.MomentPlaylist

internal enum class MomentMode { SETS, CONTINUOUS, INTERVAL }

internal data class MomentClip(val version: String, val startMs: Long, val endMs: Long) {
    init {
        require(validVersion.matches(version))
        require(startMs in 0 until 3_600_000L && endMs in (startMs + 1)..3_600_000L)
    }

    fun encode(): String = "$version/$startMs/$endMs"

    /**
     * The player may report the end of a clip after its media clock has stopped.
     * Bound only this uninterrupted interval. A seek starts the next interval
     * at its destination, so playing the same section again still counts.
     */
    fun observedInterval(elapsedMs: Long, fromMs: Long, toMs: Long, speed: Float): Long {
        if (speed != 1f) return elapsedMs
        val length = endMs - startMs
        val progress = toMs.coerceIn(0, length) - fromMs.coerceIn(0, length)
        return minOf(elapsedMs, progress.coerceAtLeast(0L))
    }

    /** Both windows use absolute coordinates. Never add the silence offset to a stored range. */
    fun window(actualVersion: String?, originalMs: Long?, trim: PlaybackWindow?): PlaybackWindow? {
        if (version != actualVersion) return null
        val duration = trim?.durationMs ?: originalMs ?: return null
        if (startMs < (trim?.startMs ?: 0L) || endMs > (trim?.endMs ?: duration)) return null
        return PlaybackWindow(startMs, endMs, duration, exactEnd = true)
    }

    companion object {
        private val validVersion = Regex("sha256:[a-f0-9]{64}|vault:[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")

        fun decode(value: String?): MomentClip? {
            val fields = value?.split('/') ?: return null
            if (fields.size != 3) return null
            return runCatching { MomentClip(fields[0], fields[1].toLong(), fields[2].toLong()) }.getOrNull()
        }

        fun recent(version: String, window: PlaybackWindow, absolutePosition: Long): MomentClip? {
            val end = absolutePosition.coerceIn(window.startMs, window.endMs)
            if (end == window.startMs) return null
            return MomentClip(version, maxOf(window.startMs, end - 30_000), end)
        }
    }
}

/** Main-looper state. No deadline or pending play is restored from disk. */
internal class MomentTransitions {
    data class Wait(val entry: String, val deadline: Long?)
    var pending: Wait? = null
        private set

    fun prepare(list: MomentPlaylist?, next: String?, now: Long): Wait? {
        pending = null
        if (next == null || list == null || list.deleted) return null
        val deadline = when (list.mode) {
            MomentMode.SETS.name -> null
            MomentMode.INTERVAL.name -> now + list.restSeconds * 1000L
            else -> return null
        }
        return Wait(next, deadline).also { pending = it }
    }

    fun cancel() { pending = null }

    fun expire(wait: Wait, current: String?, now: Long): Boolean {
        if (pending !== wait || wait.deadline == null || now < wait.deadline) return false
        cancel()
        return current == wait.entry
    }
}
