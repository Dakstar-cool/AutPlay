package app.autplay.application.recommendation

import app.autplay.application.artist.ArtistExclusions
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.WaveRecordingRow

/** Keep the existing order and variant policy; only remove disallowed identities. */
internal suspend fun AutPlayDatabase.eligibleRecordings(
    profile: String,
    ids: List<String>,
    now: Long,
    wave: Boolean,
    confirmedVariationRecordings: Set<String> = emptySet(),
    lessFrequentRecordings: Set<String> = emptySet(),
    queued: List<WaveRecordingRow> = emptyList(),
    queueSize: Int = 0,
    topRankedRefs: Set<String>? = null,
    balanceArtists: Boolean = false,
    generalWave: Boolean = false,
    preloaded: List<WaveRecordingRow>? = null,
): List<String> {
    val exclusions = ArtistExclusions(this)
    val blocked = exclusions.blockedTracks(profile, ids)
    val chosen = libraryDao().selectSongRefs(
        profile, ids.filterNot(blocked::contains), now, wave,
        confirmedVariationRecordings, lessFrequentRecordings, queued, queueSize,
        topRankedRefs, balanceArtists, generalWave, preloaded?.filterNot { it.refId in blocked },
    )
    val rejected = exclusions.blockedTracks(profile, chosen)
    return chosen.filterNot(rejected::contains)
}
