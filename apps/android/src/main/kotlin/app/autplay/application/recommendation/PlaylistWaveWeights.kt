package app.autplay.application.recommendation

import androidx.room3.withReadTransaction
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.PlaylistWaveMember
import app.autplay.data.local.entity.WaveSuitabilityEntity
import app.autplay.data.local.entity.WaveFit

// Break timestamp ties by event ID. A contradictory replay of one event must not undo a veto.
private val answerOrder = compareBy<WaveSuitabilityEntity>(
    { it.answeredAtMs }, { it.eventId }, { it.choice == WaveFit.NO }, { it.choice.name },
)

/** Room projects an answer onto every live alias. Resolve corrections before applying any vote. */
internal fun List<WaveSuitabilityEntity>.currentWaveAnswers(): List<WaveSuitabilityEntity> {
    if (size < 2) return this
    require(all { it.profile == first().profile })
    val latest = mutableMapOf<Pair<String, String>, WaveSuitabilityEntity>()
    for (answer in this) {
        val recording = answer.recordingKey ?: continue
        val key = recording to answer.theme
        val old = latest[key]
        if (old == null || answerOrder.compare(answer, old) > 0) latest[key] = answer
    }
    // Legacy decisions without a recording key stay on their original reference.
    val references = mutableMapOf<Pair<String, String>, WaveSuitabilityEntity>()
    for (row in this) {
        val current = row.recordingKey?.let { latest.getValue(it to row.theme) } ?: row
        val key = row.refId to row.theme
        val old = references[key]
        if (old == null || answerOrder.compare(current, old) > 0) {
            references[key] = if (current.refId == row.refId) current else current.copy(refId = row.refId)
        }
    }
    return references.values.toList()
}

/** An ephemeral projection. Re-read inside the playback transaction instead of trusting an old wheel. */
internal class PlaylistWaveWeights private constructor(
    val byTrack: Map<String, Map<String, Double>>,
    private val rejected: Map<String, Set<String>> = emptyMap(),
    private val responses: Set<Pair<String, String>> = emptySet(),
    private val confirmedByTrack: Map<String, String> = emptyMap(),
    private val directByTrack: Map<String, Set<String>> = emptyMap(),
) {
    fun rejects(ref: String, theme: String) = theme in rejected[ref].orEmpty()
    fun marks(ref: String, theme: String) = theme in directByTrack[ref].orEmpty() && !rejects(ref, theme)
    fun answered(ref: String, theme: String) = (ref to theme) in responses

    // One verified list per member suffices for membership. Bound SQL parameters by the candidate page.
    fun confirmedPlaylists(refs: Collection<String>): List<String> =
        if (confirmedByTrack.isEmpty()) emptyList() else refs.mapNotNull(confirmedByTrack::get).distinct()

    fun forTheme(theme: String): Map<String, Double> = buildMap {
        for ((track, weights) in byTrack) weights[theme]?.let { put(track, it) }
    }

    companion object {
        val empty = PlaylistWaveWeights(emptyMap())

        suspend fun load(
            db: AutPlayDatabase, profile: String, related: Map<String, Map<String, Double>>? = null,
            binding: ClientEventBinding? = null,
        ): PlaylistWaveWeights = db.withReadTransaction {
            val dao = db.playlistDao()
            val scope = PlaylistAnalysis.scope(db, profile, binding)
            val playlists = dao.ownerNamed(profile, includeAnalyzed = scope != null)
            val moments = dao.momentNames(profile)
            val answers = db.libraryDao().waveSuitability(profile)
            if (playlists.isEmpty() && moments.isEmpty()) return@withReadTransaction if (answers.isEmpty()) empty
                else combine(emptyMap(), emptyList(), answers)
            val index = PlaylistThemes.Index(related ?: HomeWheelTaste.relations(db.trackMetadataDao(), profile), answers)
            val membersByList = if (scope == null) emptyMap() else playlists
                .filter { it.waveAnalysisJson != null }.map { it.localPlaylistId }.chunked(100)
                .flatMap { dao.serverMembers(profile, it) }.groupBy({ it.playlistId }, { it.serverRef })
            val now = System.currentTimeMillis()
            val matches = playlists.associate { list ->
                list.localPlaylistId to PlaylistAnalysis.matches(index, list,
                    membersByList[list.localPlaylistId].orEmpty(), now, scope)
            } + moments.associate { "moments:${it.id}" to index.matches(it.name) }
            val weights = matches.mapValues { it.value.weights }
            val members = if (weights.values.all { it.isEmpty() }) emptyList()
                else dao.waveMembers(profile, includeAnalyzed = scope != null) +
                    if (moments.isEmpty()) emptyList() else dao.momentMembers(profile)
            // Only a valid M04 snapshot can produce weights for a list not named on this device.
            val confirmed = if (scope == null) emptySet() else playlists.asSequence()
                .filter { !it.ownerNamed && !weights[it.localPlaylistId].isNullOrEmpty() }
                .map { it.localPlaylistId }.toSet()
            combine(weights, members, answers, confirmed, matches.mapValues { it.value.direct })
        }

        fun combine(
            lists: Map<String, Map<String, Double>>, members: List<PlaylistWaveMember>,
            answers: List<WaveSuitabilityEntity> = emptyList(),
            confirmed: Set<String> = emptySet(),
            direct: Map<String, Set<String>> = lists.mapValues { it.value.filterValues { weight -> weight >= 1.0 }.keys },
        ): PlaylistWaveWeights {
            val tracks = mutableMapOf<String, Map<String, Double>>()
            val tagged = mutableMapOf<String, Set<String>>()
            val confirmedByTrack = mutableMapOf<String, String>()
            for ((playlist, ref) in members) {
                val incoming = lists[playlist]?.takeIf { it.isNotEmpty() } ?: continue
                val labels = direct[playlist].orEmpty()
                tagged[ref] = tagged[ref]?.plus(labels) ?: labels
                if (playlist in confirmed) confirmedByTrack[ref] = playlist
                val current = tracks[ref]
                if (current == null) tracks[ref] = incoming
                else if (current !== incoming) {
                    val merged = current.toMutableMap()
                    for ((key, weight) in incoming) merged[key] = maxOf(weight, current[key] ?: 0.0)
                    tracks[ref] = merged
                }
            }
            val rejected = mutableMapOf<String, MutableSet<String>>()
            for ((_, ref, theme, choice) in answers.currentWaveAnswers()) {
                if (!PlaylistThemes.supported(theme) && theme !in MueWheel.branches) continue
                val current = tracks[ref].orEmpty()
                if (choice == WaveFit.UNSURE) continue
                if (choice != WaveFit.NO) {
                    val parents = MueWheel.parents(theme).filterNot { it in rejected[ref].orEmpty() }
                    tagged[ref] = tagged[ref].orEmpty() + parents + theme
                    val merged = current.toMutableMap()
                    for (parent in parents) merged[parent] = maxOf(1.0, merged[parent] ?: 0.0)
                    merged[theme] = if (choice == WaveFit.STRONG) 1.25 else 1.125
                    tracks[ref] = merged
                } else {
                    rejected.getOrPut(ref) { mutableSetOf() }.add(theme)
                    val remaining = current - theme
                    if (remaining.isEmpty()) tracks.remove(ref) else tracks[ref] = remaining
                }
            }
            return PlaylistWaveWeights(tracks, rejected, answers.mapTo(mutableSetOf()) { it.refId to it.theme },
                confirmedByTrack, tagged)
        }
    }
}
