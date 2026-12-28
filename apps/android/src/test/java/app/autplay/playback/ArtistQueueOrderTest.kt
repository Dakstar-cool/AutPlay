package app.autplay.playback

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ShuffleOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@UnstableApi
class ArtistQueueOrderTest {
    private fun order(ids: List<String>, shuffle: ShuffleOrder) =
        ArtistQueueOrder.shuffled(ids, shuffle.firstIndex, shuffle::getNextIndex)

    @Test fun allWrapsOnceButOneAndOnceNeverHideTheTail() {
        val playback = listOf("earlier", "manual", "now", "later")
        assertEquals(listOf("later"), ArtistQueueOrder.upcoming(playback, "now", false))
        assertEquals(listOf("later", "earlier", "manual"), ArtistQueueOrder.upcoming(playback, "now", true))
        assertEquals(emptyList<String>(), ArtistQueueOrder.upcoming(listOf("now"), "now", true))
        assertEquals(emptyList<String>(), ArtistQueueOrder.upcoming(playback, "different", true))
    }

    @Test fun restoreAndMedia3DeletionAgreeAcrossShufflesAndKeepManualCopies() {
        val ids = listOf("guest-first", "manual", "current", "guest-second", "band", "guest-third")
        repeat(64) { seed ->
            val shuffle = ShuffleOrder.DefaultShuffleOrder(ids.size, seed.toLong())
            val before = order(ids, shuffle)
            for (all in listOf(false, true)) {
                val upcoming = ArtistQueueOrder.upcoming(before, "current", all)
                val removed = upcoming.filter { it.startsWith("guest-") }
                val retained = ids - removed.toSet()
                val remap = requireNotNull(ArtistQueueOrder.afterRemoval(ids, before, retained))
                val restored = ShuffleOrder.DefaultShuffleOrder(remap, seed.toLong())
                var media3: ShuffleOrder = shuffle
                for (i in ids.indices.reversed()) {
                    if (ids[i] in removed) media3 = media3.cloneAndRemove(i, i + 1)
                }
                assertEquals(before - removed.toSet(), order(retained, restored))
                assertEquals(order(retained, media3), order(retained, restored))
                assertEquals(upcoming - removed.toSet(), ArtistQueueOrder.upcoming(order(retained, restored), "current", all))
            }
        }
    }

    @Test fun concurrentInsertOrMoveIsNotTreatedAsDeletion() {
        val ids = listOf("a", "b", "c")
        assertNull(ArtistQueueOrder.afterRemoval(ids, ids, listOf("a", "d", "b")))
        assertNull(ArtistQueueOrder.afterRemoval(ids, ids, listOf("c", "a")))
    }
}
