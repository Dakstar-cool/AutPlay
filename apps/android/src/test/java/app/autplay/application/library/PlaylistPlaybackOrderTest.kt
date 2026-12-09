package app.autplay.application.library

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PlaylistPlaybackOrderTest {
    @Test
    fun shufflePreservesRepeatedTracksAndOmitsHiddenOrUnavailableEntries() {
        val rows = listOf(
            CorePlaylistOrderEntry("first", "a", false),
            CorePlaylistOrderEntry("missing", "b", true),
            CorePlaylistOrderEntry("middle", "c", false),
            CorePlaylistOrderEntry("hidden", "d", false),
            CorePlaylistOrderEntry("repeat", "a", false),
        )
        val hidden = setOf("hidden")
        val ordered = listOf("first" to "a", "middle" to "c", "repeat" to "a")
        assertEquals(ordered, playlistPlaybackOrder(rows, hidden, shuffle = false))
        repeat(24) { seed ->
            val shuffled = playlistPlaybackOrder(rows, hidden, shuffle = true, random = Random(seed))
            assertEquals(ordered.size, shuffled.size)
            assertEquals(ordered.toSet(), shuffled.toSet())
            assertNotEquals(ordered.map { it.second }, shuffled.map { it.second })
        }
        assertEquals(ordered, playlistPlaybackOrder(rows, hidden, shuffle = false))
    }

    @Test
    fun shuffleSupportsAnEmptyPlaylistAndOnePlayableTrack() {
        val track = CorePlaylistOrderEntry("first", "song", false)
        val missing = CorePlaylistOrderEntry("missing", "unavailable", true)
        assertEquals(emptyList<Pair<String, String>>(), playlistPlaybackOrder(emptyList(), emptySet(), shuffle = true))
        assertEquals(emptyList<Pair<String, String>>(), playlistPlaybackOrder(listOf(missing), emptySet(), shuffle = true))
        assertEquals(listOf("first" to "song"), playlistPlaybackOrder(listOf(missing, track), emptySet(), shuffle = true))
    }
}
