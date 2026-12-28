package app.autplay.playback

import app.autplay.application.playback.OnlinePlaybackCheckpoint
import app.autplay.application.playback.PortablePlaybackEntry
import app.autplay.data.local.entity.QueueEntryEntity
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class OnlineCheckpointEntriesTest {
    private fun queue(size: Int) = List(size) { i ->
        QueueEntryEntity(
            queueEntryId = UUID(0, i.toLong() + 1).toString(),
            queueSnapshotId = "queue",
            localUserTrackRefId = "track-${i % 20}", // repeated tracks have distinct queue IDs
            position = i.toLong(),
            sourceOrigin = "LIBRARY",
            recommendationRequestId = null,
            sourceAudioPolicy = "LOCAL_THEN_VAULT",
            createdAtMs = 1,
        )
    }

    @Test fun smallQueuesAreUnchangedAndStaleSelectionsAreSkipped() {
        assertNull(onlineCheckpointEntries(emptyList(), "missing"))
        for (size in listOf(1, 999, 1000)) {
            val entries = queue(size)
            assertSame(entries, onlineCheckpointEntries(entries, entries.last().queueEntryId))
            assertNull(onlineCheckpointEntries(entries, "missing"))
        }
    }

    @Test fun largeQueuesRoundTripIncludingCurrentItemWithoutChangingLocalOrder() {
        for (size in listOf(1001, 7009, 10000)) {
            val entries = queue(size)
            val original = entries.toList()
            for (index in listOf(0, size / 2, size - 1)) {
                val current = entries[index].queueEntryId
                val selected = requireNotNull(onlineCheckpointEntries(entries, current))
                assertEquals(1000, selected.size)
                assertEquals(entries.drop(index).take(1000), selected.dropWhile { it.queueEntryId != current })
                val sent = OnlinePlaybackCheckpoint(
                    selected.map { PortablePlaybackEntry(it.queueEntryId, null, null, null, null) },
                    current, 24067L,
                )
                assertEquals(sent, OnlinePlaybackCheckpoint.fromJson(sent.toJson()))
                assertEquals(original, entries)
            }
        }
    }

    @Test fun followsShuffledPlaybackOrderEvenWhenATrackRepeats() {
        val order = queue(2048).reversed()
        val selected = onlineCheckpointEntries(order, order[512].queueEntryId)
        assertEquals(order.subList(512, 1512), selected)
        assertNull(onlineCheckpointEntries(order, "unknown"))
    }
}
