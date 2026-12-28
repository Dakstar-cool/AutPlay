package app.autplay.application.voice

import app.autplay.application.voice.VoiceIntent.Volume

/** Absolute levels and signed steps have different units, ranges and safety rules. */
internal object VoiceVolumeCommands {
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
        put("нуля", 0)
        put("нуль", 0)
    }

    private val fractions = mapOf(
        "половина" to 50, "половину" to 50, "половины" to 50, "наполовину" to 50,
        "четверть" to 25, "четверти" to 25, "одну четверть" to 25, "одна четверть" to 25,
        "три четверти" to 75, "минимум" to 0, "минимума" to 0,
        "максимум" to 100, "максимума" to 100, "полную" to 100, "полная" to 100,
        "1/4" to 25, "1/2" to 50, "3/4" to 75,
    )
    private val digits = Regex("[0-9]{1,3}")
    private val unit = Regex("""(?: ?%| процент(?:а|ов)?)$""")
    private const val SET = "(?:(?:установи|поставь|сделай) )?"
    private const val SOUND = "(?:громкость|звук|уровень громкости|уровень звука)(?: плеера)?"
    private val level = Regex("""$SET$SOUND (?:(?:на|до|в) )?(.+)""")
    private val inverted = Regex("""$SET(?:(?:на|до) )?(.+) (?:громкости|звука)""")
    private val step = Regex("""(?:сделай )?(?:$SOUND )?(?:чуть |немного )?(?:по)?(тише|громче)(?: (?:на )?(.+))?""")
    private val adjust = Regex("""(прибавь|убавь|увеличь|уменьши|добавь) (?:громкость|громкости|звук|звука)(?: (?:на )?(.+))?""")
    private val shortAdjust = Regex("""(прибавь|убавь)(?: (?:на )?(.+))?""")
    private val full = Regex("""$SET(?:на )?(?:полную|всю|максимальную) громкость""")
    private val half = Regex("""$SET(?:на )?полгромкости""")

    private fun number(value: String): Int? {
        val n = value.replace(unit, "")
        return if (digits.matches(n)) n.toInt() else numbers[n]
    }

    private fun amount(value: String): Int? {
        fractions[value]?.let { return it }
        val n = if (value.endsWith(" из ста")) value.removeSuffix(" из ста") else value.removeSuffix(" из 100")
        if (n != value) return if (digits.matches(n)) n.toInt() else numbers[n]
        return number(value)
    }

    fun parse(command: String): Volume? {
        when (command) {
            "выключи звук", "убери звук", "без звука", "сделай без звука", "выключи звук плеера" -> return Volume.Mute(true)
            "верни звук", "включи звук", "включи звук обратно", "верни звук обратно", "включи звук плеера" -> return Volume.Mute(false)
            "какая громкость", "какая сейчас громкость", "какая громкость сейчас", "какой уровень громкости",
            "какой сейчас уровень громкости", "какая громкость плеера", "сколько процентов громкости",
            "громкость какая", "скажи громкость", "скажи уровень громкости" -> return Volume.Read
            "максимальная громкость", "полная громкость" -> return Volume.Level(100)
            "минимальная громкость" -> return Volume.Level(0)
        }
        if (full.matches(command)) return Volume.Level(100)
        if (half.matches(command)) return Volume.Level(50)
        val stepMatch = step.matchEntire(command) ?: adjust.matchEntire(command) ?: shortAdjust.matchEntire(command)
        if (stepMatch != null) {
            val louder = when (stepMatch.groupValues[1]) {
                "громче", "прибавь", "увеличь", "добавь" -> true
                else -> false
            }
            val delta = stepMatch.groups[2]?.value?.let { number(it)?.takeIf { n -> n in 1..20 } ?: return null }
            return Volume.Step(louder, delta)
        }
        val levelMatch = level.matchEntire(command) ?: inverted.matchEntire(command) ?: return null
        val percent = amount(levelMatch.groupValues[1]) ?: return null
        return if (percent in 0..100) Volume.Level(percent) else null
    }
}
