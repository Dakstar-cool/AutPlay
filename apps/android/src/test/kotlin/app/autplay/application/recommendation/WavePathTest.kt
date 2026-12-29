package app.autplay.application.recommendation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WavePathTest {
    private val pair = "mue:running+genre:rock"
    private val triple = "mue:aggressive+running+genre:rock"
    private fun route(theme: String, vararg ancestors: String) =
        WavePath.start(HomeWheelMix(theme, null, emptySet(), ancestors = ancestors.toList()))

    @Test fun anIntersectionReturnsAlongTheActualWheelPath() {
        for (root in listOf("rock", "running")) {
            val leaf = route(triple, root, pair)
            val restored = requireNotNull(WavePath.decode(leaf.encoded))
            assertEquals(listOf(triple, pair, root, null), generateSequence(restored) { it.parent() }.map { it.genre }.toList())
            assertEquals("", restored.parent()?.parent()?.parent()?.encoded)
            assertNull(restored.parent()?.parent()?.parent()?.parent())
        }
    }

    @Test fun searchUsesARegisteredAncestorAndNeverASibling() {
        assertEquals("rock", route("tag:post rock").parent()?.genre)
        assertEquals("", route(NamedWaveMix.Groove.key).parent()?.encoded)
        assertEquals("running", route(pair).parent()?.genre)
        assertEquals(route(pair).encoded, route(pair, "jazz").encoded)
        assertNull(WavePath.decode("jazz|" + pair))
        assertNull(WavePath.decode("rock|rock"))
        assertNull(WavePath.decode("rock|"))
        assertNull(WavePath.decode("rock|running|rock|running"))
    }

    @Test fun aPrefetchedParentDoesNotRelabelEarlierListens() {
        val initial = PersonalWaveSession.start("GENERAL", genre = pair)
        val raw = initial.queueContext(null)
        val leaf = route(pair, "rock")
        val parent = requireNotNull(leaf.parent())
        val broader = WavePath.contextFor(raw, parent.encoded)
        val general = WavePath.contextFor(raw, parent.parent()?.encoded)
        assertEquals(raw, WavePath.contextFor(raw, leaf.encoded))
        assertEquals(pair, WaveActivities.localCategoryOf(raw))
        assertEquals("rock", WaveActivities.localCategoryOf(broader))
        assertEquals(initial.copy(genre = "rock"), PersonalWaveSession.restore(broader, null))
        assertEquals(initial.copy(genre = null), PersonalWaveSession.restore(general, null))
        assertNull(WaveActivities.localCategoryOf(general))
        assertEquals(raw, WavePath.contextFor(raw, null))
        assertEquals(raw, WavePath.contextFor(raw, "jazz|" + pair))
        val album = PersonalWaveSession.start("GENERAL", album = AlbumWave("album", "artist")).queueContext(null)
        assertEquals(album, WavePath.contextFor(album, "rock"))
        val cleared = PersonalWaveSession.finished(raw)
        assertEquals(cleared, WavePath.contextFor(cleared, parent.encoded))
    }
}
