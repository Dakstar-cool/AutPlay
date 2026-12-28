package app.autplay.application.voice

import app.autplay.application.artist.StageCredits
import app.autplay.application.artist.artistNameMatches
import app.autplay.application.artist.artistSearchKey
import app.autplay.application.artist.musicSearchKey
import app.autplay.application.recommendation.HomeWheelTags

/** Resolve a spelling to catalog labels first. Only the chosen catalog object's ID may leave search. */
internal object VoiceNames {
    private val group = setOf("киш", "ки ш", "короля и шута", "королю и шуту", "королем и шутом", "короле и шуте")
    private val alphabet = "абвгдежзийклмнопрстуфхцчшщъыьэюя"
    private val roman = listOf("a", "b", "v", "g", "d", "e", "zh", "z", "i", "y", "k", "l", "m", "n", "o",
        "p", "r", "s", "t", "u", "f", "h", "ts", "ch", "sh", "sch", "", "y", "", "e", "yu", "ya")
    private val suffix = Regex("(ами|ями|ому|ему|ого|его|ой|ей|ом|ем|ов|ев|ам|ям|ах|ях|а|я|у|ю|ы|и|ь|й|е)$")
    private val separator = Regex("""[\s.-]+""")
    private val spokenDigits = listOf("ноль", "один", "два", "три", "четыре", "пять", "шесть", "семь", "восемь", "девять")

    fun artistQuery(raw: String): String {
        val key = artistSearchKey(StageCredits.display(raw.trim())).replace('ё', 'е')
        return if (key in group) "король и шут" else key
    }

    private fun latin(value: String) = buildString {
        for (c in value) {
            val i = alphabet.indexOf(c)
            if (i == -1) append(c) else append(roman[i])
        }
    }

    // Generate suggestions from the current personal row. No global cache or cross-profile aliases.
    private fun spokenAlias(query: String, name: String): Boolean {
        if (name.length !in 3..180) return false
        if (query.length <= 11 && ' ' in name) {
            val letters = query.replace(" ", "")
            if (letters.length in 3..6 && letters.all(Char::isLetter)) {
                val parts = name.split(separator)
                if (parts.size == letters.length && parts.indices.all { parts[it].firstOrNull() == letters[it] }) return true
            }
        }
        if (name.any(Char::isDigit)) {
            val spoken = name.split(separator).joinToString(" ") { word ->
                word.singleOrNull()?.digitToIntOrNull()?.let { spokenDigits[it] } ?: word
            }
            if (query == spoken) return true
        }
        return false
    }

    /** One changed, missing, extra or transposed letter. Never merge numbers or versions. */
    private fun closeTitle(a: String, b: String): Boolean {
        if (a.length !in 5..100 || b.length !in 5..100 || kotlin.math.abs(a.length - b.length) > 1) return false
        if (a.any { !it.isLetter() && it != ' ' } || b.any { !it.isLetter() && it != ' ' }) return false
        val short = if (a.length <= b.length) a else b
        val long = if (a.length <= b.length) b else a
        var i = 0
        while (i < short.length && short[i] == long[i]) i++
        if (short.length < long.length) return short.regionMatches(i, long, i + 1, short.length - i)
        if (i == short.length) return false
        if (short.regionMatches(i + 1, long, i + 1, short.length - i - 1)) return true
        return i + 1 < short.length && short[i] == long[i + 1] && short[i + 1] == long[i] &&
            short.regionMatches(i + 2, long, i + 2, short.length - i - 2)
    }

    /** 0 is an exact spelling or explicit alias. Other ranks always require a user choice. */
    fun rank(raw: String, label: String?, artist: Boolean): Int? {
        if (label.isNullOrBlank() || raw.isBlank()) return null
        val query = if (artist) artistQuery(raw) else musicSearchKey(raw).replace('ё', 'е')
        val name = if (artist) artistQuery(label) else musicSearchKey(label).replace('ё', 'е')
        if (query == name) return 0
        if (query.length < 3) return null
        if (query in name) return 1
        val words = name.split(' ')
        val tokens = query.split(' ')
        if (words.size == tokens.size && words.indices.all { i ->
                val word = words[i]
                word == tokens[i] || word.length >= 4 &&
                    word.replace(suffix, "") == tokens[i].replace(suffix, "")
            }) return 1
        if (latin(query) == latin(name)) return 2
        if (spokenAlias(query, name) || !artist && closeTitle(query, name)) return 3
        return if (artist && artistNameMatches(name, query)) 3 else null
    }
}

internal data class SimilarityTags(val genres: Set<String>, val moods: Set<String>) {
    // Do not feed inferred families back into exact genre matches.
    private val families = genres.mapTo(mutableSetOf()) { HomeWheelTags.family(it) ?: it }

    fun score(candidate: SimilarityTags): Pair<Int, Int>? {
        val exact = genres.count { it in candidate.genres }
        val mood = moods.any { it in candidate.moods }
        return when {
            exact > 0 && mood -> 1 to exact
            exact > 0 -> 2 to exact
            mood && families.any { it in candidate.families } -> 3 to 0
            else -> null
        }
    }

    companion object {
        fun from(genres: List<String>, moods: List<String>) = SimilarityTags(
            genres.mapNotNullTo(mutableSetOf(), HomeWheelTags::genre),
            moods.mapNotNullTo(mutableSetOf(), HomeWheelTags::mood),
        )
    }
}

internal data class SimilarityCandidate(val ref: String, val tags: SimilarityTags, val rank: Int = Int.MAX_VALUE)

internal fun SimilarityTags.rankSimilar(candidates: List<SimilarityCandidate>): List<String> =
    candidates.mapNotNull { item -> score(item.tags)?.let { it to item } }
        .sortedWith(compareBy({ it.first.first }, { -it.first.second }, { it.second.rank }, { it.second.ref }))
        .map { it.second.ref }
