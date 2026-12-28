package app.autplay.application.playback

import app.autplay.albumEntryId
import app.autplay.domain.LocalId

/** Preserve album slot identity, even when two tracks share an underlying recording. */
internal fun collectionEntries(
    rows: List<Pair<String, String>>,
    queueType: String,
    snapshot: LocalId,
    album: Boolean,
): List<NewPlaybackQueueEntry> = rows.map { (slot, trackId) ->
    val id = if (album) albumEntryId(snapshot.value, slot) else LocalId.random()
    NewPlaybackQueueEntry(id, LocalId(trackId), queueType, "LOCAL_THEN_VAULT")
}
