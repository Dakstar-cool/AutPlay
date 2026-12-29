package app.autplay.application.playback

import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

public data class PortablePlaybackEntry(
    val entryId: String,
    val trackRefId: String?,
    val recordingId: String?,
    val title: String?,
    val artist: String?,
    val albumTrack: Boolean = false,
)

public data class OnlinePlaybackCheckpoint(
    val items: List<PortablePlaybackEntry>,
    val currentEntryId: String,
    val positionMs: Long,
    val repeatMode: String = "OFF",
    val waveMode: String? = null,
    val genre: String? = null,
    val albumTitle: String? = null,
    val albumArtist: String? = null,
    val unfamiliarOnly: Boolean = false,
) {
    init {
        // Old readers ignore the flag and play a finite queue instead of refilling it with ordinary songs.
        require(!unfamiliarOnly || (waveMode == null && genre == null && albumTitle == null &&
            albumArtist == null && items.none { it.albumTrack }))
    }

    public fun toJson(): JsonObject = buildJsonObject {
        put("items", JsonArray(items.map { entry ->
            buildJsonObject {
                put("entry_id", entry.entryId)
                put("track_ref_id", entry.trackRefId)
                put("recording_id", entry.recordingId)
                put("title", entry.title?.take(128))
                put("artist", entry.artist?.take(128))
                put("album_track", entry.albumTrack)
            }
        }))
        put("current_entry_id", currentEntryId)
        put("position_ms", positionMs)
        put("repeat_mode", repeatMode)
        put("wave_mode", waveMode)
        if (unfamiliarOnly) put("unfamiliar_only", true)
        put("genre", genre)
        put("album_title", albumTitle?.take(256))
        put("album_artist", albumArtist?.take(256))
    }

    public companion object {
        public fun fromJson(value: JsonObject): OnlinePlaybackCheckpoint {
            val rows = value["items"] as? JsonArray ?: error("PLAYBACK_CHECKPOINT_REQUIRED")
            require(rows.size in 1..1000)
            val entries = rows.map {
                val row = it as? JsonObject ?: error("PLAYBACK_ENTRY_REQUIRED")
                PortablePlaybackEntry(
                    requireNotNull(row.text("entry_id")).uuid(), row.text("track_ref_id")?.uuid(),
                    row.text("recording_id")?.uuid(), row.text("title"), row.text("artist"),
                    (row["album_track"] as? JsonPrimitive)?.contentOrNull == "true",
                )
            }
            val current = requireNotNull(value.text("current_entry_id")).uuid()
            require(entries.any { it.entryId == current } && entries.distinctBy { it.entryId }.size == entries.size)
            val position = requireNotNull((value["position_ms"] as? JsonPrimitive)?.longOrNull).coerceAtLeast(0)
            return OnlinePlaybackCheckpoint(
                entries, current, position, value.text("repeat_mode") ?: "OFF",
                value.text("wave_mode"), value.text("genre"), value.text("album_title"), value.text("album_artist"),
                unfamiliarOnly = value["unfamiliar_only"] == JsonPrimitive(true),
            )
        }

        private fun String.uuid(): String = UUID.fromString(this).toString().also { require(it == this) }
    }
}

public data class OnlinePlaybackReply(
    val state: String,
    val deviceName: String?,
    val leaseId: String?,
    val leaseMs: Long?,
    val checkpoint: OnlinePlaybackCheckpoint?,
) {
    public companion object {
        public fun fromJson(document: JsonObject): OnlinePlaybackReply = OnlinePlaybackReply(
            requireNotNull(document.text("state")),
            document.text("device_name"),
            document.text("lease_id"),
            (document["lease_ms"] as? JsonPrimitive)?.longOrNull,
            (document["checkpoint"] as? JsonObject)?.let(OnlinePlaybackCheckpoint::fromJson),
        )
    }
}

private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
