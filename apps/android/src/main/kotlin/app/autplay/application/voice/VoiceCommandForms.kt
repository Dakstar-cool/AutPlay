package app.autplay.application.voice

import app.autplay.application.voice.VoiceIntent.Action
import app.autplay.application.voice.VoiceIntent.Transport
import app.autplay.application.voice.VoiceIntent.Find
import app.autplay.application.voice.VoiceIntent.Kind

/** Closed Russian command vocabulary. Inflect only grammar slots, never an artist or a title. */
internal object VoiceCommandForms {
    // An imperative or infinitive can start a request. Statements and past tense cannot.
    private val verbs = buildMap {
        fun verb(base: String, vararg forms: String) {
            put(base, base)
            for (form in forms) put(form, base)
        }
        verb("поставь", "поставьте", "поставить", "ставь", "ставьте")
        verb("продолжи", "продолжить", "продолжите", "продолжай", "продолжайте", "продолжать")
        verb("включи", "включите", "включить", "включай", "включайте")
        verb("выключи", "выключите", "выключить", "выключай", "выключайте", "отключи", "отключить", "отключите")
        verb("запусти", "запустить", "запустите", "запускай", "запускайте", "воспроизведи", "воспроизведите", "воспроизвести")
        verb("приостанови", "приостановите", "приостановить")
        verb("возобнови", "возобновите", "возобновить")
        verb("сними", "снимите", "снять")
        verb("переключи", "переключить", "переключите", "переключай")
        verb("пропусти", "пропустить", "пропустите")
        verb("играй", "играйте", "играть")
        verb("перейди", "перейдите", "перейти")
        verb("повтори", "повторите", "повторить")
        verb("повторяй", "повторяйте", "повторять")
        verb("перемешай", "перемешайте", "перемешать")
        verb("сделай", "сделайте", "сделать")
        verb("установи", "установите", "установить", "выставь", "выставить", "выставьте", "задай", "задать", "задайте")
        verb("прибавь", "прибавить", "прибавьте")
        verb("убавь", "убавить", "убавьте")
        verb("увеличь", "увеличить", "увеличьте", "повысь", "повысить", "повысьте")
        verb("уменьши", "уменьшить", "уменьшите", "снизь", "снизить", "снизьте", "понизь", "понизьте", "понизить")
        verb("скажи", "скажите", "сказать")
        verb("верни", "верните", "вернуть")
        verb("добавь", "добавьте", "добавить")
        verb("убери", "уберите", "убрать", "удали", "удалите", "удалить")
        verb("исключи", "исключить", "исключите")
        verb("подбери", "подберите", "подобрать")
        verb("очисти", "очистите", "очистить")
    }
    // Match the entire request, including the object for verbs with several meanings.
    private val pause = Regex("""(?:(?:поставь (?:музыку |трек |песню |воспроизведение )?)?на |поставь |включи )?пауз[ау]""")
    private const val PLAYBACK = "(?:воспроизведени[ея]|воспроизведень[ея]|проигрывание|музыку|песню|трек)"
    private val resume = Regex("""(?:продолжи|возобнови) (?:$PLAYBACK|играть|слушать|воспроизведение (?:музыки|песни|трека))""")
    private val wave = Regex("""(?:включи|запусти|поставь) (?:(?:моя|мою) )?волн[ау]""")
    private val liked = Regex("""(?:включи|запусти|поставь) (?:мое )?избранное""")
    private val skip = Regex("""(?:(?:включи|поставь|запусти|переключи|переключи на|перейди на) )?(следующ|предыдущ)(?:ий|ая|ую)(?: трек| песн[яю]| композици[яю])?""")
    private val rating = Regex("""мне (не )?нравится (?:этот трек|эта песня|эта композиция)""")
    private val exclusion = Regex("""(?:больше не (?:включай|включайте|включать|ставь|ставьте|ставить)|исключи) (?:этого (?:исполнителя|артиста)|эту группу)(?: из рекомендаций)?""")
    private val similar = Regex("""(?:поставь|подбери|включи) (?:что[- ]нибудь похожее|что[- ]то похожее|похожий трек|похожую песню)""")

    fun normalize(phrase: String): String {
        val request = phrase.removePrefix("пожалуйста ")
        val first = request.substringBefore(' ')
        val verb = verbs[first] ?: return request
        return verb + request.substring(first.length)
    }

    fun control(command: String): VoiceIntent? = when (command) {
        "приостанови", "приостанови воспроизведение", "приостанови музыку", "паузу поставь",
        "поставь на паузу музыку", "поставь на паузу трек", "поставь на паузу песню" -> Transport.Pause
        "продолжи", "возобнови", "сними с паузы", "сними паузу", "выключи паузу",
        "играй дальше", "включи воспроизведение", "продолжи с паузы", "возобнови с паузы" -> Transport.Resume
        "пропусти трек", "пропусти песню", "пропусти этот трек", "пропусти эту песню", "трек вперед" -> Transport.Next
        "трек назад", "верни предыдущий трек", "верни предыдущую песню", "переключи на прошлый трек" -> Transport.Previous
        "повтори один раз", "повтори трек один раз", "повтори еще раз", "повтори песню один раз" -> Transport.RepeatOnce
        "повторяй трек", "повторяй песню", "включи повтор трека", "поставь трек на повтор",
        "поставь песню на повтор", "включи повтор песни", "включи повтор", "включи трек на повтор",
        "включи песню на повтор", "поставь на повтор" -> Transport.RepeatOne
        "выключи повтор", "выключи повтор трека", "выключи режим повтора", "убери повтор" -> Transport.RepeatOff
        "перемешай очередь", "перемешай треки", "перемешай песни", "включи перемешивание",
        "включи случайный порядок" -> Transport.Shuffle
        "выключи перемешивание", "выключи случайный порядок", "играй по порядку", "включи по порядку" -> Transport.Ordered
        "добавь в избранное", "добавь трек в избранное", "добавь эту песню в избранное",
        "добавь этот трек в избранное", "добавь в любимые", "поставь лайк" -> Action.Like
        "убери из избранного", "убери этот трек из избранного", "убери эту песню из избранного",
        "убери из любимых", "убери лайк", "сними лайк" -> Action.Unlike
        "поставь дизлайк" -> Action.Dislike
        "добавь этот трек в очередь", "добавь эту песню в очередь", "добавь текущий трек в очередь",
        "добавь трек в конец очереди", "добавь эту песню в конец очереди",
        "добавь этот трек в конец очереди", "добавь текущую песню в очередь" -> Action.AppendCurrent
        "убери следующий трек", "убери следующую песню", "убери следующий трек из очереди",
        "убери следующую песню из очереди" -> Action.RemoveNext
        "очисти оставшуюся очередь", "очисти остаток очереди", "убери оставшиеся треки из очереди" -> Action.Clear
        else -> when {
            pause.matches(command) -> Transport.Pause
            resume.matches(command) -> Transport.Resume
            wave.matches(command) -> Action.StartWave
            liked.matches(command) -> Find(Kind.Favorites, "")
            exclusion.matches(command) -> Action.Exclude
            similar.matches(command) -> Action.Similar
            rating.matches(command) -> if (" не " in command) Action.Dislike else Action.Like
            else -> skip.matchEntire(command)?.let {
                if (it.groupValues[1] == "следующ") Transport.Next else Transport.Previous
            }
        }
    }

    private val kinds = buildMap {
        fun kind(type: Kind, vararg forms: String) {
            for (form in forms) put(form, type)
        }
        kind(Kind.Album, "альбом", "альбома", "альбоме")
        kind(Kind.Playlist, "плейлист", "плейлиста", "плейлисте")
        kind(Kind.Artist, "исполнитель", "исполнителя", "артист", "артиста", "группу", "группа", "группы")
        kind(Kind.Track, "песня", "песню", "песни", "трек", "трека", "композиция", "композицию")
    }
    private val possessives = setOf("мои", "моих", "мою", "моя", "мой", "моего", "моей")
    private val favorite = setOf("любимые", "любимых", "любимую", "любимая", "любимый", "любимого", "любимой")
    private val pluralTracks = setOf("песни", "песен", "треки", "треков", "композиции", "композиций")
    private val artistMarkers = setOf("исполнителя", "артиста", "группы")
    private val queueNext = setOf("следующим", "следующей")
    private val blocked = setOf(
        "не", "нет", "ни", "отмена", "отмени", "отменить", "нельзя", "без", "ли", "затем", "потом", "или", "либо", "вместо",
        "пауза", "паузу", "громче", "тише", "громкость", "следующий", "предыдущий",
        "следующую", "предыдущую", "следующая", "предыдущая", "следующим", "следующей",
        "погромче", "потише", "полгромкости", "нравится", "прекрати", "отмените", "хватит",
    )
    private val reserved = setOf(
        "звук", "уровень", "повтор", "перемешивание", "волну", "волна", "воспроизведение", "похожий", "похожую",
        "избранное", "мое", "случайный", "что-то", "что-нибудь",
        "свет", "телевизор", "камеру", "микрофон", "будильник", "фонарик",
    )

    fun search(command: String): Find? {
        val words = command.split(' ')
        if (words.size > 24) return null
        val next = (words[0] == "поставь" || words[0] == "добавь") && words.getOrNull(1) in queueNext
        if (!next && words[0] != "включи" && words[0] != "запусти" && words[0] != "поставь") return null
        var start = if (next) 2 else 1
        val head = words.getOrNull(start) ?: return null
        val adjective = if (head in possessives) start + 1 else start
        val kind = when {
            words.getOrNull(adjective) in favorite -> {
                val noun = words.getOrNull(adjective + 1) ?: return null
                if (noun !in pluralTracks && kinds[noun] != Kind.Track) return null
                start = adjective + 2
                // A missing artist after a singular request must not play all liked tracks.
                if (start == words.size && noun !in pluralTracks) return null
                if (words.getOrNull(start) in artistMarkers) {
                    start++
                    if (start == words.size) return null
                }
                Kind.Favorites
            }
            head in kinds -> {
                start++
                kinds.getValue(head)
            }
            head in reserved || head in possessives -> return null
            !next && words[0] != "включи" -> return null
            else -> Kind.Any
        }
        if (next && kind != Kind.Any && kind != Kind.Track) return null
        if (start == words.size) return if (kind == Kind.Favorites) Find(kind, "") else null

        // Reuse every accepted verb form here: a second command must not become a search term.
        val tail = words.subList(start, words.size)
        if (tail.first() == "и" || tail.last() == "и" || tail.any { it in verbs || it in blocked }) return null
        val query = tail.joinToString(" ")
        if (query.any { it in ",.!?;:[]" } || query.none { it.isLetterOrDigit() }) return null
        // Favorites is a complete command even without an artist. An appended control can
        // thus begin at the very first optional word, with no verb or conjunction.
        val firstSuffix = if (kind == Kind.Favorites) 0 else 1
        for (i in firstSuffix until tail.size) {
            val suffix = tail.subList(i, tail.size).joinToString(" ")
            if (control(suffix) != null || VoiceVolumeCommands.parse(suffix) != null) return null
        }
        return Find(kind, query, next)
    }
}
