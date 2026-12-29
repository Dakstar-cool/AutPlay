package app.autplay.application.recommendation

import app.autplay.data.local.entity.WaveSuitabilityEntity
import app.autplay.data.local.entity.WaveFit
import java.text.Normalizer
import java.util.Locale

/** Personal playlist titles never become metadata or history IDs. Keys are existing wheel IDs. */
internal object PlaylistThemes {
    private data class Relation(val id: String, val aliases: List<String>, val adjacent: List<String>)

    private fun <T> read(name: String, block: (Sequence<String>) -> T): T =
        requireNotNull(javaClass.getResourceAsStream("/$name.tsv")).bufferedReader().useLines(block)

    private val relations = read("autplay-wave-relations") { lines ->
        lines.drop(1).map { line ->
            val (id, names, adjacent) = line.split('\t')
            Relation(id, names.split('|'), adjacent.split('|'))
        }.toList()
    }

    // One hop, in both directions. Never follow a neighbor's own links.
    val neighbors: Map<String, Set<String>> = buildMap<String, MutableSet<String>> {
        for ((id, _, adjacent) in relations) for (other in adjacent) {
            getOrPut(id) { linkedSetOf() }.add(other)
            getOrPut(other) { linkedSetOf() }.add(id)
        }
    }

    // Load only the two name columns. A search result can open before the vector art is ready.
    private val waveNames = read("autplay-pulse-signs") { lines ->
        val keys = (PulsePalette.moods + PulsePalette.activities + MueWheel.axes +
            neighbors.keys.filter(HomeWheelTags::isGenreCard) + MueWheel.branches.keys).associateBy(MueWheel::sign)
        lines.mapNotNull { line ->
            val fields = line.split('\t', limit = 4)
            val id = keys[fields.first()] ?: return@mapNotNull null
            id to fields.slice(1..2)
        }.toMap()
    }

    // A branch title is a search term, never a rule for interpreting personal playlist titles.
    private val pulseNames = waveNames.filterKeys { it !in MueWheel.branches }

    fun label(id: String, russian: Boolean): String? = when (id) {
        "tag:dance" -> if (russian) "Танцевальная музыка" else "Dance music"
        else -> waveNames[id]?.get(if (russian) 0 else 1)
    }
    fun supported(id: String) = id in pulseNames || HomeWheelTags.customLabel(id) != null ||
        WaveActivities.fromTag(id) == id

    private val separators = Regex("""[^\p{L}\p{N}&]+""")
    private val negations = setOf("не", "без", "кроме", "нет", "no", "not", "without", "except")
    private fun normalize(raw: String) = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        // Keep "&" as a word in named genres, without joining a theme to a negation.
        .lowercase(Locale.ROOT).replace('ё', 'е').replace("&", " & ").replace(separators, " ").trim()

    private val fixed = buildMap<String, MutableSet<String>> {
        fun register(name: String, id: String) {
            val text = normalize(name)
            if (text.isNotEmpty()) getOrPut(text) { linkedSetOf() }.add(id)
        }
        for ((id, names) in WaveActivities.vocabulary()) names.forEach { register(it, id) }
        for ((alias, id) in PulsePalette.aliases) register(alias, id)
        for ((id, names) in relations) names.forEach { register(it, id) }
        for ((alias, genre) in HomeWheelTags.aliases) {
            val id = HomeWheelTags.genre(genre) ?: continue
            register(alias, id)
            register(genre, id)
        }
        // Canonical names trump broader search synonyms (sport/workout/running).
        for ((id, names) in pulseNames) for (name in names + id.removePrefix("tag:")) {
            put(normalize(name), linkedSetOf(id))
        }
    }
    private val maxFixedWords = fixed.keys.maxOf { it.count { c -> c == ' ' } + 1 }

    data class Matches(val weights: Map<String, Double>, val direct: Set<String>)

    class Index(
        private val related: Map<String, Map<String, Double>>,
        answers: List<WaveSuitabilityEntity> = emptyList(),
    ) {
        // Only paired answers about the same song adjust a link. Never invent a link from feedback.
        private val affinity = buildMap<Pair<String, String>, Int> {
            for (song in answers.currentWaveAnswers().filterNot { it.choice == WaveFit.UNSURE }
                .distinctBy { (it.recordingKey ?: "r:${it.refId}") to it.theme }
                .groupBy { it.recordingKey ?: "r:${it.refId}" }.values) {
                for (from in song) if (from.choice != WaveFit.NO) for (to in song) {
                    if (from.theme == to.theme) continue
                    val pair = from.theme to to.theme
                    put(pair, getOrDefault(pair, 0) + if (to.choice == WaveFit.NO) -1 else 1)
                }
            }
        }
        // Only genres attested by this owner's metadata extend the dictionary.
        private val library = related.keys.mapNotNull { id ->
            HomeWheelTags.customLabel(id)?.let { normalize(it) to id }
        }.groupBy({ it.first }, { it.second })
        private val maxWords = maxOf(maxFixedWords, library.keys.maxOfOrNull { it.count { c -> c == ' ' } + 1 } ?: 0)
        private val families = related.keys.groupBy { HomeWheelTags.family(it) ?: it }

        fun direct(title: String): Set<String> {
            val words = normalize(title).split(' ')
            if (words.any(negations::contains)) return emptySet()
            val found = linkedSetOf<String>()
            var i = 0
            while (i < words.size) {
                var next = i + 1
                for (end in minOf(i + maxWords, words.size) downTo i + 1) {
                    val phrase = words.subList(i, end).joinToString(" ")
                    val matches = fixed[phrase] ?: library[phrase] ?: continue
                    matches.singleOrNull()?.let(found::add)
                    next = end
                    break
                }
                i = next
            }
            return found
        }

        fun weights(title: String, inferred: Map<String, Double> = emptyMap()) = matches(title, inferred).weights

        fun matches(title: String, inferred: Map<String, Double> = emptyMap()): Matches {
            if (normalize(title).split(' ').any(negations::contains)) return Matches(emptyMap(), emptySet())
            val sources = inferred.toMutableMap()
            for (id in direct(title)) sources[id] = 1.0
            // Similar genres can order a queue but cannot supply time for an unrelated chip.
            val tagged = sources.keys + sources.keys.mapNotNull(HomeWheelTags::family)
            return Matches(expanded(sources), tagged)
        }

        private fun expanded(sources: Map<String, Double>): Map<String, Double> = buildMap {
            fun offer(id: String, weight: Double) {
                if (weight > getOrDefault(id, 0.0)) put(id, weight)
            }
            for ((id, confidence) in sources) {
                offer(id, confidence)
                fun adjacent(peer: String, base: Double) {
                    if (peer == id) return
                    val votes = affinity[id to peer] ?: 0
                    offer(peer, confidence * (base + .15 * votes / (kotlin.math.abs(votes) + 2.0)))
                }
                val group = HomeWheelTags.family(id) ?: id
                adjacent(group, .75)
                for (member in families[group].orEmpty()) adjacent(member, .75)
                for (peer in neighbors[group].orEmpty() + neighbors[id].orEmpty()) {
                    val closeness = if (id in PulsePalette.activities && peer in PulsePalette.activities) .55 else .4
                    adjacent(peer, closeness)
                    for (member in families[peer].orEmpty()) adjacent(member, closeness)
                }
                for ((peer, count) in related[id].orEmpty()) {
                    if (count > 0) adjacent(peer, .5 + .2 * count / (count + 1.0))
                }
            }
        }
    }

    private val aliasesById = fixed.entries.mapNotNull { (name, keys) ->
        keys.singleOrNull()?.let { it to name }
    }.groupBy({ it.first }, { it.second })

    fun searchNames(ids: Set<String>): Map<String, List<String>> = buildMap {
        for (id in ids) {
            if (id in MueWheel.branches) {
                waveNames[id]?.let { put(id, it) }
                continue
            }
            if (!supported(id)) continue
            put(id, (pulseNames[id].orEmpty() + listOfNotNull(HomeWheelTags.customLabel(id)) +
                aliasesById[id].orEmpty()).distinct())
        }
    }
}
