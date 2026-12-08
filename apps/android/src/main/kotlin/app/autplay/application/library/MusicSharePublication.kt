package app.autplay.application.library

import androidx.room3.withReadTransaction
import app.autplay.application.server.AlbumTracklist
import app.autplay.data.local.AutPlayDatabase
import kotlinx.serialization.json.*

internal suspend fun trackMusicPublication(
    database: AutPlayDatabase,
    trackId: String,
    profile: String,
    untitled: String,
): JsonObject = database.withReadTransaction {
    val ref = checkNotNull(database.libraryDao().trackRef(trackId))
    require(ref.serverProfileId == profile && ref.deletedAtMs == null)
    val detail = checkNotNull(CoreProductRepository(database).trackDetail(trackId, profile))
    val title = detail.title?.shareLabel(2048) ?: untitled
    val artist = detail.artistName?.shareLabel(2048)
    buildJsonObject {
        put("kind", "SINGLE")
        put("name", title.shareLabel(500) ?: untitled)
        put("artist", artist?.shareLabel(500))
        detail.metadata?.text("mb_release_id")?.canonicalMusicUuid()?.let { put("edition", edition("musicbrainz", it)) }
        putJsonArray("tracks") {
            add(musicShareTrack(title, artist, detail.durationMs, 1, "1",
                ref.serverUserTrackRefId ?: ref.localUserTrackRefId, detail.metadata?.text("mb_recording_id")))
        }
    }
}

internal suspend fun albumMusicPublication(
    database: AutPlayDatabase,
    profile: String,
    title: String,
    artist: String?,
    fullEdition: AlbumTracklist?,
    localTracks: List<CoreReleaseDetailTrack>,
    linked: Map<Int, CoreReleaseDetailTrack>,
): JsonObject = database.withReadTransaction {
    val refs = (if (fullEdition != null) linked.values else localTracks).mapNotNull { it.localUserTrackRefId }
        .distinct().chunked(500)
        .flatMap { database.libraryDao().trackRefs(it, it.size) }
        .filter { it.serverProfileId == profile && it.deletedAtMs == null }
        .associate { it.localUserTrackRefId to (it.serverUserTrackRefId ?: it.localUserTrackRefId) }
    buildJsonObject {
        put("kind", "ALBUM")
        put("name", requireNotNull(title.shareLabel(500)))
        put("artist", artist?.shareLabel(500))
        fullEdition?.edition?.let { put("edition", edition(it.source, it.id)) }
        putJsonArray("tracks") {
            if (fullEdition != null) fullEdition.tracks.forEachIndexed { index, track ->
                add(musicShareTrack(track.title, track.artist ?: artist, track.durationMs, track.disc,
                    track.position, refs[linked[index]?.localUserTrackRefId], track.recordingMbid))
            } else localTracks.forEachIndexed { index, track ->
                add(musicShareTrack(track.title, track.artistName.ifBlank { artist.orEmpty() },
                    track.durationMs, track.mediumPosition, track.numberText ?: (track.sequenceNo ?: index + 1).toString(),
                    refs[track.localUserTrackRefId], null))
            }
        }
    }
}

private fun edition(source: String, id: String) = buildJsonObject {
    put("source", source)
    put("id", id)
}

private fun musicShareTrack(
    title: String,
    artist: String?,
    durationMs: Long?,
    disc: Int?,
    position: String?,
    serverRef: String?,
    recordingMbid: String?,
) = buildJsonObject {
    put("title", requireNotNull(title.shareLabel(2048)))
    put("artist", artist?.shareLabel(2048))
    put("duration_ms", durationMs?.takeIf { it > 0 })
    put("disc", disc?.takeIf { it in 1..999 })
    put("position", position?.shareLabel(32))
    put("ref", serverRef?.canonicalMusicUuid())
    put("recording_mbid", recordingMbid?.canonicalMusicUuid())
}

private fun String.shareLabel(limit: Int): String? =
    filterNot { it == '\u0000' }.trim().take(limit).dropLastWhile(Char::isHighSurrogate)
        .trimEnd().takeIf(String::isNotEmpty)
