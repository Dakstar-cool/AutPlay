package app.autplay.application.recommendation

import java.text.Normalizer
import java.util.Locale

/** Extra cards come from playable metadata. The key must round-trip through a saved wave session. */
internal object HomeWheelTags {
    private const val PREFIX = "tag:"
    private val labelPattern = Regex("""[\p{L}\p{N}][\p{L}\p{M}\p{N} &+.'’()/\-]{0,99}""")
    private val separators = Regex("""[\s_\p{Pd}]+""")
    private val unknown = setOf("unknown", "unknown genre", "other", "misc", "none", "n/a", "неизвестно", "прочее")
    private val aliases = mapOf(
        "метал" to "metal", "металл" to "metal", "металкор" to "metalcore", "metal core" to "metalcore",
        "дэткор" to "deathcore", "деткор" to "deathcore", "death core" to "deathcore",
        "альтернативный рок" to "alternative rock", "поп рок" to "pop rock", "хард рок" to "hard rock",
        "панк рок" to "punk rock", "прогрессивный рок" to "progressive rock", "гранж" to "grunge",
        "дэт метал" to "death metal", "пост рок" to "post rock",
        "трип хоп" to "trip hop", "triphop" to "trip hop", "инди рок" to "indie rock",
        "drum & bass" to "drum and bass", "drum n bass" to "drum and bass", "dnb" to "drum and bass",
        "драм н бейс" to "drum and bass", "ритм энд блюз" to "r&b",
    )
    private val spellings = mapOf("trip hop" to "Trip-hop", "post rock" to "Post-rock", "r&b" to "R&B",
        "edm" to "EDM", "idm" to "IDM", "ebm" to "EBM", "k pop" to "K-pop", "j pop" to "J-pop")
    private val moods = mapOf(
        "energy" to "energy", "energetic" to "energy", "энергия" to "energy", "энергичный" to "energy",
        "running" to "running", "workout" to "running", "для бега" to "running",
        "focus" to "focus", "concentration" to "focus", "концентрация" to "focus",
        "calm" to "calm", "relaxing" to "calm", "спокойствие" to "calm", "спокойный" to "calm",
        "evening" to "evening", "вечер" to "evening",
        "sleep" to "sleep", "bedtime" to "sleep", "перед сном" to "sleep",
    )

    private fun normalized(raw: String) = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).replace(separators, " ").trim()

    fun genre(value: String): String? {
        val label = normalized(value)
        WaveWheel.genre(label)?.let { return it }
        if (label in setOf("rap/hip hop", "rap / hip hop", "рэп/хип хоп")) return "hip_hop"
        if (!labelPattern.matches(label) || label.none(Char::isLetter) || label in unknown) return null
        return PREFIX + (aliases[label] ?: label)
    }

    private val broadCards = setOf("rock", "pop", "hip_hop", "electronic", "jazz", "classical")
    fun isGenreCard(id: String) = id in broadCards || id.startsWith(PREFIX)

    // Only unambiguous subgenres generate an additional playable family mix.
    fun family(id: String): String? {
        val label = id.removePrefix(PREFIX)
        return when {
            !id.startsWith(PREFIX) -> null
            label.endsWith(" rock") || label in setOf("rockabilly", "grunge", "shoegaze", "britpop") -> "rock"
            label.endsWith(" metal") || label in setOf("metalcore", "deathcore", "thrash", "djent") -> "tag:metal"
            label.endsWith(" pop") || label in setOf("synthpop", "electropop", "hyperpop") -> "pop"
            label.endsWith(" rap") || label in setOf("rap", "рэп", "trap", "drill", "boom bap") -> "hip_hop"
            label in setOf("techno", "house", "trance", "drum and bass", "dubstep", "electro", "edm", "idm", "trip hop")
                || label.endsWith(" house") -> "electronic"
            label.endsWith(" jazz") || label in setOf("bebop", "hard bop", "swing") -> "jazz"
            else -> null
        }
    }

    fun mood(value: String): String? = moods[normalized(value)]

    fun customLabel(key: String): String? {
        if (!key.startsWith(PREFIX)) return null
        val label = key.removePrefix(PREFIX)
        if (!labelPattern.matches(label) || genre(label) != key) return null
        return spellings[label] ?: label.replaceFirstChar { it.titlecase(Locale.ROOT) }
    }
}
