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
