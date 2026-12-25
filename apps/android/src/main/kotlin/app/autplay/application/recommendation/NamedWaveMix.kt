package app.autplay.application.recommendation

import app.autplay.BuildConfig
import app.autplay.application.library.TrackMetadata
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.TrackMetadataEntity
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Version words keep the saved key compatible with the letters-only checkpoint genre. */
internal enum class NamedWaveMix(val id: String, val version: String, private val parts: List<String>) {
    Groove("mix_groove", "one", listOf("dance", "pop", "energy")),
    Reading("mix_reading", "one", listOf("calm", "focus"));

    val key = "${id}_$version"

    fun accepts(tags: Set<String>): Boolean = parts.any(tags::contains)

    // Rotate through available components. A multi-tag track only gets one turn.
    fun order(ids: List<String>, tags: Map<String, Set<String>>): List<String> {
        val lanes = parts.map { part -> ids.filter { part in tags.getValue(it) }.iterator() }
        val result = linkedSetOf<String>()
        while (lanes.any { it.hasNext() }) {
            for (lane in lanes) {
                while (lane.hasNext()) if (result.add(lane.next())) break
            }
        }
        return if (this == Reading) result.sortedByDescending { "instrumental" in tags.getValue(it) }
        else result.toList()
    }

    companion object {
        val available: Map<String, NamedWaveMix> = if (BuildConfig.DEBUG && BuildConfig.APPLICATION_ID in
            setOf("app.autplay.qa", "app.autplay.qa.musicshare")) entries.associateBy { it.key } else emptyMap()

        private val dance = setOf("tag:dance", "tag:танцевальная", "tag:танцевальная музыка", "tag:танцы")
        private val instrumental = setOf("tag:instrumental", "tag:инструментальная", "tag:инструментальная музыка")

        fun explicitTags(metadata: TrackMetadata): Set<String> = buildSet {
            for (genre in metadata.genres()) {
                val key = HomeWheelTags.genre(genre) ?: continue
                when {
                    key == "pop" || HomeWheelTags.family(key) == "pop" -> add("pop")
                    key in dance -> add("dance")
                    key in instrumental -> add("instrumental")
                }
                if (key == "tag:dance pop") add("dance")
            }
            val proof = metadata.provenance["moods"] as? JsonObject
            val manual = (proof?.get("locked") as? JsonPrimitive)?.booleanOrNull == true ||
                (proof?.get("source") as? JsonPrimitive)?.content == "USER"
            if (manual || metadata.payload["audio_moods_v1"] != metadata.fields["moods"]) {
                for (mood in metadata.moods()) {
                    HomeWheelTags.mood(mood)?.let(::add)
                    when (HomeWheelTags.genre(mood)) {
                        in dance -> add("dance")
                        in instrumental -> add("instrumental")
                    }
                }
            }
        }
    }
}

/** Recheck the latest metadata before replacing or extending a queue. */
internal class WheelSelection(
    genre: String, rows: List<TrackMetadataEntity>,
    private val playlist: Map<String, Double> = emptyMap(),
) {
    private val recipe = NamedWaveMix.available[genre]
    private val tags = buildMap {
        for (row in rows) {
            if (recipe == null) {
                if (genre in HomeWheelRanking.mixTags(row.payloadJson)) put(row.localUserTrackRefId, emptySet<String>())
            } else {
                val metadata = HomeWheelRanking.metadata(row.payloadJson) ?: continue
                val explicit = NamedWaveMix.explicitTags(metadata)
                if (recipe.accepts(explicit)) put(row.localUserTrackRefId, explicit)
            }
        }
    }

    fun contains(id: String): Boolean = id in tags || (recipe == null && id in playlist)

    fun order(ids: List<String>): List<String> = recipe?.order(ids, tags)
        ?: if (playlist.isEmpty()) ids else ids.sortedByDescending {
            maxOf(playlist[it] ?: 0.0, if (it in tags) 1.0 else 0.0)
        }
}

internal suspend fun AutPlayDatabase.wheelSelection(
    profile: String, genre: String, ids: List<String>,
    weights: PlaylistWaveWeights? = null,
): WheelSelection {
    val personal = weights ?: PlaylistWaveWeights.load(this, profile)
    val rows = trackMetadataDao().forTracks(profile, ids).filterNot { personal.rejects(it.localUserTrackRefId, genre) }
    return WheelSelection(genre, rows, ids.mapNotNull { id -> personal.byTrack[id]?.get(genre)?.let { id to it } }.toMap())
}
