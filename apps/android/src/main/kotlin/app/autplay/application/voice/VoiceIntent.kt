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
    private val controls = mapOf(
        "пауза" to VoiceIntent.Transport.Pause,
        "поставь на паузу" to VoiceIntent.Transport.Pause,
        "продолжи" to VoiceIntent.Transport.Resume,
        "продолжить" to VoiceIntent.Transport.Resume,
        "продолжи воспроизведение" to VoiceIntent.Transport.Resume,
        "повтори один раз" to VoiceIntent.Transport.RepeatOnce,
        "повторяй трек" to VoiceIntent.Transport.RepeatOne,
        "выключи повтор" to VoiceIntent.Transport.RepeatOff,
        "перемешай очередь" to VoiceIntent.Transport.Shuffle,
        "выключи перемешивание" to VoiceIntent.Transport.Ordered,
        "выключи звук" to VoiceIntent.Volume.Mute(true),
        "верни звук" to VoiceIntent.Volume.Mute(false),
        "максимальная громкость" to VoiceIntent.Volume.Level(100),
        "какая громкость" to VoiceIntent.Volume.Read,
        "добавь в избранное" to VoiceIntent.Action.Like,
        "убери из избранного" to VoiceIntent.Action.Unlike,
        "мне нравится этот трек" to VoiceIntent.Action.Like,
        "мне не нравится этот трек" to VoiceIntent.Action.Dislike,
        "включи мою волну" to VoiceIntent.Action.StartWave,
        "поставь что-нибудь похожее" to VoiceIntent.Action.Similar,
        "поставь что нибудь похожее" to VoiceIntent.Action.Similar,
        "больше не включай этого исполнителя" to VoiceIntent.Action.Exclude,
        "добавь этот трек в очередь" to VoiceIntent.Action.AppendCurrent,
        "убери следующий трек" to VoiceIntent.Action.RemoveNext,
        "очисти оставшуюся очередь" to VoiceIntent.Action.Clear,
    )
    private val numbers = buildMap {
        val small = "ноль один два три четыре пять шесть семь восемь девять десять одиннадцать двенадцать тринадцать четырнадцать пятнадцать шестнадцать семнадцать восемнадцать девятнадцать".split(' ')
        small.forEachIndexed { index, word -> put(word, index) }
        "двадцать тридцать сорок пятьдесят шестьдесят семьдесят восемьдесят девяносто".split(' ')
            .forEachIndexed { index, word ->
                val base = 20 + index * 10
                put(word, base)
                for (i in 1..9) put("$word " + small[i], base + i)
            }
        put("сто", 100)
    }
    private val track = Regex("""(?:поставь )?(следующий|предыдущий)(?: трек)?""")
    private val level = Regex("""(?:установи |поставь )?громкость (?:на )?(.+?)(?: ?%| процент(?:а|ов)?)""")
    private val step = Regex("""(?:сделай )?(тише|громче)(?: на (.+?)(?: ?%| процент(?:а|ов)?))?""")
    private val forbidden = Regex("""(?:^| )(не|нет|ни|отмена|отмени|нельзя|без|затем|потом|или|либо|вместо|включи|выключи|добавь|убери|поставь|очисти|перемешай|пауза|продолжи|продолжить|повтори|повторяй|громче|тише|громкость|следующий|предыдущий|верни|сделай|установи)(?: |$)""")
    private val number = Regex("[0-9]{1,3}")
    private fun percent(s: String) = if (number.matches(s)) s.toInt() else numbers[s]

    fun parse(text: String): VoiceIntent? {
        if (text.length !in 1..180) return null
        val s = text.lowercase().replace('ё', 'е').trim().trimEnd('.', '?', '!').replace(Regex("""\s+"""), " ")
        controls[s]?.let { return it }
        track.matchEntire(s)?.let {
            return if (it.groupValues[1] == "следующий") VoiceIntent.Transport.Next else VoiceIntent.Transport.Previous
        }
        level.matchEntire(s)?.let {
            val value = percent(it.groupValues[1]) ?: return null
            return if (value in 0..100) VoiceIntent.Volume.Level(value) else null
        }
        step.matchEntire(s)?.let {
            val n = it.groups[2]?.let { group -> percent(group.value)?.takeIf { it in 1..20 } ?: return null }
            return VoiceIntent.Volume.Step(it.groupValues[1] == "громче", n)
        }
        val next = s.startsWith("поставь следующим ")
        if (!next && !s.startsWith("включи ")) return null
        val subject = s.removePrefix(if (next) "поставь следующим " else "включи ")
        val prefixes = mapOf(
            "альбом" to VoiceIntent.Kind.Album, "песню" to VoiceIntent.Kind.Track,
            "трек" to VoiceIntent.Kind.Track, "плейлист" to VoiceIntent.Kind.Playlist,
            "исполнителя" to VoiceIntent.Kind.Artist, "любимые песни" to VoiceIntent.Kind.Favorites,
            "любимые треки" to VoiceIntent.Kind.Favorites, "мои любимые треки" to VoiceIntent.Kind.Favorites,
            "мои любимые песни" to VoiceIntent.Kind.Favorites,
        )
        val prefix = prefixes.keys.firstOrNull { subject == it || subject.startsWith("$it ") }
        val kind = prefixes[prefix] ?: VoiceIntent.Kind.Any
        val query = prefix?.let { subject.removePrefix(it).trim() } ?: subject
        if (next && kind !in setOf(VoiceIntent.Kind.Any, VoiceIntent.Kind.Track)) return null
        if (query.isBlank() && kind != VoiceIntent.Kind.Favorites) return null
        if (forbidden.containsMatchIn(query) || query.any { it in ",.!?;:[]" } ||
            "мне нравится этот трек" in query || query.isNotEmpty() && query.none { it.isLetterOrDigit() }) return null
        return VoiceIntent.Find(kind, query, next)
    }
}
