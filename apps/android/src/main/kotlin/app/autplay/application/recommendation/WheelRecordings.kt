package app.autplay.application.recommendation

import app.autplay.application.artist.ArtistExclusions
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.LibraryDao
import app.autplay.data.local.entity.UserTrackRefEntity

/** Match the scope of a wave answer. A local recording ID is never a server recording ID. */
internal fun UserTrackRefEntity.waveRecordingKey(): String =
    serverRecordingId?.let { "s:$it" } ?: localRecordingId?.let { "l:$it" } ?: "r:$localUserTrackRefId"

internal suspend fun LibraryDao.wheelDurations(owner: String, refs: Collection<String>): Map<String, Long> = buildMap {
    for (page in refs.chunked(200)) for (row in waveDurations(owner, page)) {
        val duration = row.durationMs ?: continue
        if (duration in 1L..604_800_000L) put(row.refId, duration)
    }
}

/** One owner's current wheel calculation. The queue still rechecks every playable reference. */
internal class WheelRecordings {
    private val keys = mutableMapOf<String, String>()

    fun include(rows: List<UserTrackRefEntity>) {
        for (row in rows) keys.putIfAbsent(row.localUserTrackRefId, row.waveRecordingKey())
    }

    suspend fun load(database: AutPlayDatabase, owner: String, ids: Collection<String>) {
        // A blocked artist must not occupy a place under the per-theme cap, even as a guest.
        val unseen = ids.filterNot(keys::containsKey)
        val blocked = ArtistExclusions(database).blockedTracks(owner, unseen)
        for (page in unseen.filterNot(blocked::contains).chunked(200)) {
            include(database.libraryDao().questionTracks(owner, page))
        }
    }

    fun contribution(ids: Collection<String>, weight: (String) -> Double): Double {
        val strongest = mutableMapOf<String, Double>()
        for (id in ids) {
            val key = keys[id] ?: continue
            val value = weight(id)
            if (value > strongest.getOrDefault(key, 0.0)) strongest[key] = value
        }
        return strongest.values.sum()
    }

    inner class Candidates(private val limit: Int = Int.MAX_VALUE) {
        private val tracks = linkedSetOf<String>()
        private val recordings = hashSetOf<String>()
        private val alternatives = ArrayDeque<String>()
        val refs: Set<String> get() = tracks
        val full: Boolean get() = recordings.size >= limit

        fun add(id: String): Boolean {
            val key = keys[id] ?: return false
            if (full || id in tracks) return false
            if (recordings.add(key)) {
                // At the reference cap, only a spare can give way to a new recording.
                if (tracks.size == limit) tracks.remove(alternatives.removeLast())
            } else {
                if (tracks.size == limit) return false
                alternatives.addLast(id)
            }
            return tracks.add(id)
        }

        fun mix(
            genre: String, packId: String? = null, fallback: HomeWheelMix? = null,
            pulseKeys: Set<String> = emptySet(),
        ): HomeWheelMix? {
            if (recordings.size < HomeWheelRanking.MIN_MIX_TRACKS) return null
            return HomeWheelMix(genre, packId, tracks.toSet(), fallback?.trackIds.orEmpty(),
                fallback?.let { pulseKeys intersect it.pulseKeys } ?: pulseKeys, recordings.size)
        }
    }
}
