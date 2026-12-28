package app.autplay.application.voice

data class PlayerVolume(val percent: Int = 60, val muted: Boolean = false, val step: Int = 10) {
    init { require(percent in 0..100 && step in 1..20) }
    fun gain(ducked: Boolean) = if (muted) 0f else percent / 100f * if (ducked) .25f else 1f
}

internal fun PlayerVolume.target(command: VoiceIntent.Volume): PlayerVolume = when (command) {
    VoiceIntent.Volume.Read -> this
    is VoiceIntent.Volume.Mute -> copy(muted = command.enabled)
    is VoiceIntent.Volume.Level -> when (command.louder) {
        true -> copy(percent = maxOf(percent, command.percent))
        false -> copy(percent = minOf(percent, command.percent))
        null -> copy(percent = command.percent)
    }
    is VoiceIntent.Volume.Step -> copy(percent = (percent + (command.amount ?: step) *
        if (command.louder) 1 else -1).coerceIn(0, 100))
}

internal fun PlayerVolume.needsConfirmation(target: PlayerVolume) =
    target.percent == 100 && (percent < 100 || muted && !target.muted)

/** One UI response, one request, one audio route and one version of the device settings. */
internal class MaximumConfirmation(
    private val request: String,
    private val revision: Long,
    private val route: Int,
    private val openedAt: Long,
) {
    private var answered = false

    fun accept(id: String, currentRevision: Long, currentRoute: Int, now: Long): Boolean {
        if (answered) return false
        answered = true
        return request == id && revision == currentRevision && route == currentRoute && now - openedAt in 0L..<10000L
    }
}

internal class SpeechWindow {
    enum class State { Listening, Complete, Silence, Truncated }
    private var frames = 0
    private var active = 0
    private var gap = 0
    val hasSpeech get() = active >= 4

    /** Exactly 20 ms of signed mono PCM at 16 kHz. A spike alone is not speech. */
    fun accept(frame: ShortArray, finish: Boolean = false): State {
        require(frame.size == 320)
        frames++
        val loud = frame.sumOf { it.toLong() * it } >= 320L * 300 * 300
        gap = if (loud) 0 else gap + 1
        if (loud) active++ else if (active < 4) active = 0
        return when {
            frames >= 500 -> State.Truncated
            active < 4 && frames >= 150 -> State.Silence
            finish && !hasSpeech -> State.Silence
            hasSpeech && (finish || gap >= 160) -> State.Complete
            else -> State.Listening
        }
    }
}
