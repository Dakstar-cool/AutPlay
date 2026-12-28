package app.autplay.playback

import app.autplay.data.local.entity.QueueEntryEntity

// Both Sona PlaybackCheckpoint and OnlinePlaybackCheckpoint.fromJson accept at most 1,000 items.
private const val MAX_ONLINE_ENTRIES = 1_000

/** Preserve the local queue. Send the current entry and its successors in playback order,
 * filling unused space at the end of the queue with preceding entries.
 */
internal fun onlineCheckpointEntries(
    playbackOrder: List<QueueEntryEntity>,
    currentEntryId: String,
): List<QueueEntryEntity>? {
    val current = playbackOrder.indexOfFirst { it.queueEntryId == currentEntryId }
    if (current < 0) return null
    if (playbackOrder.size <= MAX_ONLINE_ENTRIES) return playbackOrder
    val start = minOf(current, playbackOrder.size - MAX_ONLINE_ENTRIES)
    return playbackOrder.subList(start, start + MAX_ONLINE_ENTRIES)
}
