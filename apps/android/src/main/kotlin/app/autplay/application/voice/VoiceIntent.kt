package app.autplay.application.voice

internal sealed interface VoiceIntent {
    enum class Transport : VoiceIntent { Pause, Resume, Next, Previous, RepeatOne, RepeatOnce, RepeatOff, Shuffle, Ordered }
    sealed interface Volume : VoiceIntent {
        data class Step(val louder: Boolean, val amount: Int? = null) : Volume
        data class Level(val percent: Int) : Volume
        data class Mute(val enabled: Boolean) : Volume
        data object Read : Volume
    }

    enum class Action : VoiceIntent { Like, Unlike, Dislike, AppendCurrent, RemoveNext, Clear, StartWave, Similar, Exclude }
    enum class Kind { Any, Track, Album, Playlist, Artist, Favorites }
    data class Find(val kind: Kind, val query: String, val next: Boolean = false) : VoiceIntent
}

/** Only a final, complete utterance may enter the dispatcher. Never log the argument or the result. */
internal object VoiceParser {
    private val spaces = Regex("""\s+""")

    fun parse(text: String): VoiceIntent? {
        if (text.length !in 1..180) return null
        val input = text.lowercase().replace('ё', 'е').trim()
        val phrase = input.trimEnd('.', '?', '!').trimEnd().replace(spaces, " ")
        val command = VoiceCommandForms.normalize(phrase)
        if ('?' in input) return VoiceVolumeCommands.parse(command)?.takeIf { it == VoiceIntent.Volume.Read }
        return VoiceCommandForms.control(command)
            ?: VoiceVolumeCommands.parse(command)
            ?: VoiceCommandForms.search(command)
    }
}
