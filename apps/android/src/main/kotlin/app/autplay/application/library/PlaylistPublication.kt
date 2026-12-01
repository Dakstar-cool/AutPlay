package app.autplay.application.library

import androidx.room3.withReadTransaction
import app.autplay.data.local.AutPlayDatabase
import kotlinx.serialization.json.*

/** Read the full ordered list and its labels within the same Room snapshot. */
suspend fun playlistPublication(
    database: AutPlayDatabase,
    playlistId: String,
    profile: String,
    hiddenEntries: Set<String> = emptySet(),
): JsonObject =
    database.withReadTransaction {
        val detail = checkNotNull(CoreProductRepository(database).playlistDetail(
            playlistId, profile, SharedPlaylist.MAX_ENTRIES + 1))
        require(detail.playlistType == "MANUAL" && detail.entries.size <= SharedPlaylist.MAX_ENTRIES)
        val entries = detail.entries.filterNot { it.localPlaylistEntryId in hiddenEntries }
        val unique = entries.distinctBy { it.localUserTrackRefId }
        val indices = unique.mapIndexed { index, row -> row.localUserTrackRefId to index }.toMap()
        val refs = indices.keys.chunked(500).flatMap { database.libraryDao().trackRefs(it, it.size) }
            .filter { it.serverProfileId == profile && it.deletedAtMs == null }.associateBy { it.localUserTrackRefId }
        buildJsonObject {
            put("playlist_id", database.playlistDao().playlist(playlistId)?.serverPlaylistId ?: playlistId)
            put("name", detail.name)
            put("description", JsonPrimitive(detail.description))
            putJsonArray("tracks") {
                unique.forEach { row ->
                    val ref = refs[row.localUserTrackRefId]
                    add(buildJsonObject {
                        put("ref", JsonPrimitive(ref?.serverUserTrackRefId ?: row.localUserTrackRefId))
                        put("title", JsonPrimitive(row.title))
                        put("artist", JsonPrimitive(row.artistName))
                        put("duration_ms", JsonPrimitive(row.durationMs))
                    })
                }
            }
            putJsonArray("entries") { entries.forEach { add(indices.getValue(it.localUserTrackRefId)) } }
        }
    }

/** A single-entry snapshot uses the same portable format as a shared playlist. */
internal suspend fun trackPublication(
    database: AutPlayDatabase,
    trackId: String,
    profile: String,
    untitled: String,
): JsonObject = database.withReadTransaction {
    val ref = checkNotNull(database.libraryDao().trackRef(trackId))
    require(ref.serverProfileId == profile && ref.deletedAtMs == null)
    val detail = checkNotNull(CoreProductRepository(database).trackDetail(trackId, profile))
    val title = detail.title?.shareLabel(2048)
    val artist = detail.artistName?.shareLabel(2048)
    buildJsonObject {
        put("playlist_id", ref.localUserTrackRefId)
        put("name", title?.shareLabel(120) ?: untitled)
        putJsonArray("tracks") {
            add(buildJsonObject {
                put("ref", ref.serverUserTrackRefId ?: ref.localUserTrackRefId)
                put("title", JsonPrimitive(title))
                put("artist", JsonPrimitive(artist))
                put("duration_ms", JsonPrimitive(detail.durationMs?.takeIf { it >= 0 }))
            })
        }
        putJsonArray("entries") { add(0) }
    }
}

private fun String.shareLabel(limit: Int): String? =
    filterNot { it == '\u0000' }.trim().take(limit).dropLastWhile(Char::isHighSurrogate)
        .trimEnd().takeIf(String::isNotEmpty)
