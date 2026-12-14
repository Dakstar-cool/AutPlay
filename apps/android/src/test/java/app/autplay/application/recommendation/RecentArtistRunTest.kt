package app.autplay.application.recommendation

import app.autplay.data.local.dao.WaveListen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecentArtistRunTest {
    private val listens = List(30) { WaveListen("song", it * 180_000L, 180_000L, "ORGANIC") }
    private val artists = mapOf("song" to "Joji", "other" to "Other")
    private val end = 90 * 60_000L

    @Test fun onlyContinuousDirectListeningCounts() {
        assertNull(recentArtistRun(listens.dropLast(1), artists, end))
        for (middle in listOf(listens[15].copy(origin = "WAVE"), listens[15].copy(origin = "RECOMMENDED"),
            listens[15].copy(refId = "other"), listens[15].copy(refId = "unknown"))) {
            assertNull(recentArtistRun(listens.toMutableList().apply { set(15, middle) }, artists, end))
        }
        val split = listens.take(15).map { it.copy(startedAtMs = it.startedAtMs - WAVE_DAY_MS) } + listens.drop(15)
        assertNull(recentArtistRun(split, artists, end))
        assertNull(recentArtistRun(listens, artists, end + WAVE_DAY_MS))
    }

    @Test fun anAdjacentSwapChecksTheArtistsAfterTheExchange() {
        val run = requireNotNull(recentArtistRun(listens, artists, end))
        val ids = List(21) { it.toString() }
        val credits = ids.associateWith { if (it == "19") "Joji" else "Artist $it" }
        assertEquals(listOf("20", "19"), run.space(ids, credits, emptySet(), null).takeLast(2))
        assertEquals(ids, run.space(ids, credits + ("18" to "Artist 20"), emptySet(), null))
    }

    @Test fun fewerOrdinarySlotsInTheNextTwentyRecoverOverTwoHours() {
        val ids = List(32) { it.toString() }
        val credits = ids.associateWith { if (it.toInt() in listOf(0, 5, 10, 15)) "Joji" else "Artist $it" }
        fun order(minutes: Long) = recentArtistRun(listens, artists, end + minutes * 60_000L)
            ?.space(ids, credits, setOf("20"), null) ?: ids
        assertEquals(listOf(0, 2, 4, 4), listOf(0L, 60L, 120L, 1440L).map { time ->
            val result = order(time)
            assertEquals(ids.sorted(), result.sorted())
            assertEquals("20", result[20])
            result.take(20).count { credits[it] == "Joji" }
        })
        val run = requireNotNull(recentArtistRun(listens, artists, end))
        assertEquals(ids, run.space(ids, ids.associateWith { "Joji" }, emptySet(), null))
        assertEquals("0", run.space(ids, credits, setOf("0"), null).first())
    }
}
