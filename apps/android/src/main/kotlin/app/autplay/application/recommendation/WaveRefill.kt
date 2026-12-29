package app.autplay.application.recommendation

import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.WaveRecordingRow

/**
 * A random page missing the chip is not proof of exhaustion. Read the owner's
 * tagged rows once per refill, retaining only this route's IDs. A sparse parent
 * can have just one song left after its descendants have already played.
 */
internal class WaveRefill(
    private val database: AutPlayDatabase,
    private val profile: String,
    private val snapshot: String,
    private val vault: Boolean,
    private val weights: PlaylistWaveWeights,
    private val tagged: Map<String, List<String>>,
) {
    suspend fun remaining(theme: String, queued: List<WaveRecordingRow>, size: Int, now: Long): List<String> {
        val personal = weights.forTheme(theme)
        val ids = (personal.keys.sortedByDescending { personal[it] } + tagged[theme].orEmpty()).distinct()
        val library = database.libraryDao()
        val candidates = mutableListOf<String>()
        for (page in ids.chunked(200)) {
            candidates += library.playbackCandidates(
                profile, vault, page.size, randomOrder = false, excludeSnapshot = snapshot,
                requireWaveAudio = true, onlyTrackIds = page, includePlaylist = true,
                confirmedPlaylistIds = weights.confirmedPlaylists(page),
            )
        }
        if (candidates.isEmpty()) return emptyList()
        val selection = database.wheelSelection(profile, theme, candidates, weights)
        val ordered = selection.order(candidates.filter(selection::contains))
        val ranked = database.rankActivityTracks(profile, theme, ordered, now)
        val rows = ranked.chunked(200).flatMap { library.waveRecordings(profile, it) }
        return database.eligibleRecordings(profile, ranked, now, wave = true, queued = queued,
            queueSize = size, balanceArtists = true, preloaded = rows)
    }

    companion object {
        suspend fun load(
            database: AutPlayDatabase, profile: String, snapshot: String, vault: Boolean,
            owner: ClientEventBinding?, themes: Set<String>,
        ): WaveRefill {
            val weights = PlaylistWaveWeights.load(database, profile, binding = owner)
            val tagged = mutableMapOf<String, MutableList<String>>()
            var after = ""
            do {
                val page = database.trackMetadataDao().taggedLibraryTracks(profile, after, 200)
                if (page.isEmpty()) break
                after = page.last().metadata.localUserTrackRefId
                for (row in page) {
                    val card = WheelCard.read(row) ?: continue
                    val ref = row.metadata.localUserTrackRefId
                    for (theme in HomeWheelRanking.mixTags(card)) {
                        if (theme in themes && !weights.rejects(ref, theme)) {
                            tagged.getOrPut(theme) { mutableListOf() }.add(ref)
                        }
                    }
                }
            } while (page.size == 200)
            return WaveRefill(database, profile, snapshot, vault, weights, tagged)
        }
    }
}
