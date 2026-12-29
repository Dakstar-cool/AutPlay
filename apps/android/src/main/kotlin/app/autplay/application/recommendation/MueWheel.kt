package app.autplay.application.recommendation

import kotlin.math.ln
import java.util.Locale

/** QA167 (fold 0) uses separate axes for sound and genre. IDs travel in the saved queue. */
internal object MueWheel {
    private const val PREFIX = "mue:"
    private const val PRIMARY_LIMIT = 12
    private val rows = requireNotNull(javaClass.getResourceAsStream("/autplay-qa167-waves.tsv"))
        .bufferedReader(Charsets.UTF_8).useLines { lines -> lines.map { it.split('\t') }.toList() }
    val axes = rows.first().drop(1).toSet()
    val directions = rows.drop(1).associate { it.first() to it.drop(1).toSet() }
    val branches = directions.filterValues { it.size > 1 }.mapKeys { PREFIX + it.key }
    private val byFirst = branches.entries.groupBy { it.value.first() }
    private val moodAxes = axes.filterNot(HomeWheelTags::isGenreCard).toSet()

    fun mood(raw: String): String? {
        val key = raw.lowercase(Locale.ROOT).trim().replace(' ', '_')
        return (if (key == "electronic") "sound_electronic" else key).takeIf { it in moodAxes }
    }

    fun sign(id: String): String = when {
        id in branches -> id.removePrefix(PREFIX)
        id == "sound_electronic" -> "electronic"
        else -> PulsePalette.key(id)
    }

    /** Test one recording at a time, before any per-mix cap or aggregation. */
    fun matching(tags: Set<String>): Set<String> = buildSet {
        for (tag in tags) for ((key, terms) in byFirst[tag].orEmpty()) {
            if (tags.containsAll(terms)) add(key)
        }
    }

    /** A confirmed refinement also supplies every registered subset, even if a
     * particular axis has no intermediate pair. Never infer sibling branches. */
    fun parents(id: String): Set<String> {
        val terms = branches[id] ?: return setOfNotNull(HomeWheelTags.family(id))
        return terms + (matching(terms) - id)
    }

    fun children(parent: String, mixes: Map<String, HomeWheelMix>): List<String> {
        val terms = branches[parent] ?: setOf(parent)
        if (terms.size >= 3) return emptyList()
        return branches.filter { (id, child) ->
            child.size == terms.size + 1 && child.containsAll(terms) &&
                mixes[id]?.isAvailable == true
        }.keys.sortedWith(compareByDescending<String> { mixes.getValue(it).recordingCount }.thenBy { it })
    }

    /** Keep the current chip in the centre and the next two choices on opposite sides. */
    private fun fold(ranked: List<String>): List<String> = ranked.filterIndexed { i,_ -> i == 0 || i % 2 == 1 } +
        ranked.filterIndexed { i,_ -> i > 0 && i % 2 == 0 }.asReversed()

    fun level(parent: String, mixes: Map<String, HomeWheelMix>) = fold(listOf(parent) + children(parent, mixes))

    fun moments(hour: Int) = when (hour) {
        in 6..9 -> listOf("wake_up", "energy", "running")
        in 10..16 -> listOf("focus", "calm", "classical")
        in 17..20 -> listOf("workout", "sport", "running")
        else -> listOf("sleep", "calm", "meditation")
    }

    // A listen in a sub-wave counts once, shared between its parent tags.
    fun byAxis(activityScores: Map<String, Double>): Map<String, Double> {
        val totals = mutableMapOf<String, Double>()
        for ((key, score) in activityScores) {
            val terms = branches[key] ?: setOf(key)
            for (term in terms) if (term in axes) totals[term] = totals.getOrDefault(term, 0.0) + score / terms.size
        }
        return totals
    }

    /** Keep a frequent choice next to the time suggestion, even on a large library. */
    fun roots(hour: Int, suggestions: HomeWheelSuggestions): List<String> {
        val playable = suggestions.mixes.filterValues { it.isAvailable }
        // Named mixes can be played directly, but are not axes for combining tags.
        val roots = playable.keys.filter { it in axes || it in NamedWaveMix.available }
        if (roots.isEmpty()) return emptyList()
        val now = moments(hour)
        val taste = suggestions.taste
        val listens = byAxis(taste.activityScores)
        fun history(key: String) = ln(1.0 + (listens[key] ?: 0.0)) +
            ln(1.0 + (taste.scores[key] ?: 0.0) / 180_000.0)
        fun score(key: String): Double {
            val index = now.indexOf(key)
            val context = if (index < 0) 0.0 else .45 - index * .15
            return context + history(key) + .20 * ln(1.0 + (suggestions.weights[key] ?: 0.0)) +
                .10 * ln(1.0 + playable.getValue(key).recordingCount)
        }
        val ranked = roots.sortedWith(compareByDescending<String>(::score).thenBy { it })
        val frequent = ranked.maxByOrNull(::history)?.takeIf { history(it) > 0 }
        val lead = listOfNotNull(ranked.first(), frequent, now.firstOrNull { it in playable })
        return fold((lead + ranked).distinct().take(PRIMARY_LIMIT))
    }
}
