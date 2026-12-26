package app.autplay.application.recommendation

import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.PlaylistWaveMember
import app.autplay.data.local.entity.WaveSuitabilityEntity
import app.autplay.data.local.entity.WaveFit

/** An ephemeral projection. Re-read inside the playback transaction instead of trusting an old wheel. */
internal class PlaylistWaveWeights private constructor(
    val byTrack: Map<String, Map<String, Double>>,
    private val rejected: Map<String, Set<String>> = emptyMap(),
    private val responses: Set<Pair<String, String>> = emptySet(),
) {
    fun rejects(ref: String, theme: String) = theme in rejected[ref].orEmpty()
    fun answered(ref: String, theme: String) = (ref to theme) in responses

    fun forTheme(theme: String): Map<String, Double> = buildMap {
        for ((track, weights) in byTrack) weights[theme]?.let { put(track, it) }
    }

    companion object {
        val empty = PlaylistWaveWeights(emptyMap())

        suspend fun load(
            db: AutPlayDatabase, profile: String, related: Map<String, Map<String, Double>>? = null,
        ): PlaylistWaveWeights {
            val dao = db.playlistDao()
            val playlists = dao.ownerNamed(profile)
            val answers = db.libraryDao().waveSuitability(profile)
            if (playlists.isEmpty()) return if (answers.isEmpty()) empty else combine(emptyMap(), emptyList(), answers)
            val index = PlaylistThemes.Index(related ?: HomeWheelTaste.relations(db.trackMetadataDao(), profile), answers)
            val membersByList = if (playlists.any { it.waveAnalysisJson != null })
                dao.serverMembers(profile).groupBy({ it.playlistId }, { it.serverRef }) else emptyMap()
            val now = System.currentTimeMillis()
            val weights = playlists.associate { list ->
                val inferred = PlaylistAnalysis.topics(list, membersByList[list.localPlaylistId].orEmpty(), now)
                list.localPlaylistId to index.weights(list.name, inferred)
            }
            val members = if (weights.values.all { it.isEmpty() }) emptyList() else dao.waveMembers(profile)
            return combine(weights, members, answers)
        }

        fun combine(
            lists: Map<String, Map<String, Double>>, members: List<PlaylistWaveMember>,
            answers: List<WaveSuitabilityEntity> = emptyList(),
        ): PlaylistWaveWeights {
            val tracks = mutableMapOf<String, Map<String, Double>>()
            for ((playlist, ref) in members) {
                val incoming = lists[playlist]?.takeIf { it.isNotEmpty() } ?: continue
                val current = tracks[ref]
                if (current == null) tracks[ref] = incoming
                else if (current !== incoming) {
                    val merged = current.toMutableMap()
                    for ((key, weight) in incoming) merged[key] = maxOf(weight, current[key] ?: 0.0)
                    tracks[ref] = merged
                }
            }
            val rejected = mutableMapOf<String, MutableSet<String>>()
            for ((_, ref, theme, choice) in answers) {
                if (!PlaylistThemes.supported(theme) && theme !in MueWheel.branches) continue
                val current = tracks[ref].orEmpty()
                if (choice == WaveFit.UNSURE) continue
                if (choice != WaveFit.NO) tracks[ref] = current + (theme to if (choice == WaveFit.STRONG) 1.25 else 1.125)
                else {
                    rejected.getOrPut(ref) { mutableSetOf() }.add(theme)
                    val remaining = current - theme
                    if (remaining.isEmpty()) tracks.remove(ref) else tracks[ref] = remaining
                }
            }
            return PlaylistWaveWeights(tracks, rejected, answers.mapTo(mutableSetOf()) { it.refId to it.theme })
        }
    }
}
