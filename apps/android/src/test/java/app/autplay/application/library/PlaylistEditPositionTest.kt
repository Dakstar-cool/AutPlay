package app.autplay.application.library

import org.junit.Assert.*
import org.junit.Test

class PlaylistEditPositionTest {
    @Test fun sortsBetweenServerAndLocalKeys() {
        val positions = listOf(null, "00000000:a123", "00000001:f234", "F000000000000000", null)
        for ((left, right) in positions.zipWithNext()) {
            val key = checkNotNull(playlistEditPositionBetween(left, right))
            assertTrue(left == null || left < key)
            assertTrue(right == null || key < right)
        }
    }

    @Test fun supportsOfflinePrependsUpToThePlaylistLimit() {
        var first = "00000000:a123"
        repeat(9_999) {
            val key = checkNotNull(playlistEditPositionBetween(null, first))
            assertTrue(key < first)
            first = key
        }
    }

    @Test fun canInsertBetweenAdjacentFixedWidthKeys() {
        val left = "000000000000000A"
        val right = "000000000000000B"
        val key = checkNotNull(playlistEditPositionBetween(left, right))
        assertTrue(left < key && key < right)
    }
}
