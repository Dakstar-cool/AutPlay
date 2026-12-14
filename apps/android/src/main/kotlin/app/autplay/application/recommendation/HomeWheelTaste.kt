package app.autplay.application.recommendation

import app.autplay.data.local.dao.TrackMetadataDao
import java.util.Locale
import kotlinx.serialization.json.*

internal data class WheelSeeds(
    val genres: Map<String, Double> = emptyMap(),
    val artists: Map<String, Double> = emptyMap(),
) {
    companion object {
        fun decode(root: JsonObject): WheelSeeds {
            fun weights(key: String) = root.getValue(key).jsonObject.entries.take(200)
                .mapNotNull { (label, raw) ->
                    val weight = (raw as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
                    if (label.length !in 1..500 || !weight.isFinite() || weight <= 0) null
                    else label.trim().lowercase(Locale.ROOT) to weight
                }.toMap()
            return WheelSeeds(weights("genres"), weights("artists"))
        }
    }
}

internal data class HomeWheelTaste(
    val scores: Map<String, Double> = emptyMap(),
    val related: Map<String, Map<String, Double>> = emptyMap(),
    val activityScores: Map<String, Double> = emptyMap(),
) {
    companion object {
        private const val HISTORY_WINDOW_MS = 30L * 24 * 60 * 60_000
        private const val STARTING_WEIGHT_MS = 30 * 60_000.0

        suspend fun load(dao: TrackMetadataDao, owner: String, seeds: WheelSeeds, now: Long): HomeWheelTaste {
            val starting = mutableMapOf<String, Double>()
            val played = mutableMapOf<String, Double>()
            val artists = mutableMapOf<String, MutableMap<String, Double>>()
            val related = mutableMapOf<String, MutableMap<String, Double>>()
            fun add(scores: MutableMap<String, Double>, tags: Set<String>, weight: Double) {
                for (id in tags) scores[id] = scores.getOrDefault(id, 0.0) + weight / tags.size
            }
            fun tags(raw: String): Set<String> = (Json.parseToJsonElement(raw) as? JsonArray).orEmpty()
                .mapNotNullTo(mutableSetOf()) { (it as? JsonPrimitive)?.contentOrNull?.let(HomeWheelTags::genre) }

            for ((label, weight) in seeds.genres) HomeWheelTags.genre(label)?.let { add(starting, setOf(it), weight) }
            for (row in dao.wheelArtistGenres(owner)) {
                val genres = tags(row.genres)
                if (genres.isEmpty()) continue
                if (row.liked > 0) add(starting, genres, row.liked.toDouble())
                val artist = row.artist?.trim()?.lowercase(Locale.ROOT)
                if (artist != null && artist in seeds.artists) {
                    add(artists.getOrPut(artist) { mutableMapOf() }, genres, row.tracks.toDouble())
                }
                for (id in genres) {
                    val neighbors = related.getOrPut(id) { mutableMapOf() }
                    add(neighbors, genres - id, row.tracks.toDouble())
                }
            }
            for ((artist, distribution) in artists) {
                val total = distribution.values.sum()
                for ((id, count) in distribution) add(starting, setOf(id), seeds.artists.getValue(artist) * count / total)
            }
            for (row in dao.wheelListening(owner, now - HISTORY_WINDOW_MS, now)) {
                add(played, tags(row.genres), row.playedMs.toDouble())
            }
            val total = starting.values.sum()
            for ((id, votes) in starting) add(played, setOf(id), STARTING_WEIGHT_MS * votes / total)
            val scores = played.toMutableMap()
            for ((id, weight) in played) HomeWheelTags.family(id)?.let { add(scores, setOf(it), weight) }
            return HomeWheelTaste(scores, related)
        }
    }

    fun arrange(fallback: List<String>, playable: Set<String>): List<String> {
        if (scores.isEmpty()) return fallback
        val ranked = scores.keys.sortedWith(compareByDescending<String> { scores.getValue(it) }.thenBy { it })
        val lead = ranked.firstOrNull { playable.isEmpty() || it in playable } ?: return fallback
        val order = (fallback + lead).distinct()
        val group = HomeWheelTags.family(lead) ?: lead
        fun relationship(id: String): Int {
            val family = HomeWheelTags.family(id) ?: id
            if (family == group) return 3
            if ((related[lead]?.get(id) ?: 0.0) > 0) return 2
            val neighbors = when (group) {
                "rock" -> setOf("tag:alternative", "tag:metal", "tag:punk", "tag:blues")
                "tag:metal", "tag:alternative", "tag:punk" -> setOf("rock")
                "hip_hop" -> setOf("tag:r&b", "tag:soul", "tag:funk")
                "pop" -> setOf("tag:r&b", "tag:dance")
                "electronic" -> setOf("tag:dance", "tag:ambient")
                "jazz" -> setOf("tag:blues", "tag:soul", "tag:funk")
                else -> emptySet()
            }
            return if (family in neighbors) 1 else 0
        }
        val neighbors = order.filter { it != lead && it in playable && HomeWheelTags.isGenreCard(it) && relationship(it) > 0 }
            .sortedWith(compareByDescending<String>(::relationship)
                .thenByDescending { related[lead]?.get(it) ?: 0.0 }
                .thenByDescending { scores[it] ?: 0.0 }).take(2)
        // The circular LazyRow shows the last item to the left of the first.
        return listOf(lead) + neighbors.take(1) + order.filterNot { it == lead || it in neighbors } + neighbors.drop(1)
    }
}
