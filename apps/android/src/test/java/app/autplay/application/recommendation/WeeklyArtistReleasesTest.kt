package app.autplay.application.recommendation

import app.autplay.data.local.dao.ReleaseArtistActivity
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class WeeklyArtistReleasesTest {
    @Test fun requiresThreeDistinctRecordingsOrDaysWithOrWithoutRecommendations() {
        val item = HomeRecommendationItem("pack", "request", "1", "1", "Track", "Artist 1",
            1, 1, 1, "FOR_YOU", "HOME", "offline_pack", "TEST")
        val likes = (1..3).map { ReleaseArtistActivity("Artist 1", "track-$it", -1) }
        val listens = (1L..3L).map { ReleaseArtistActivity("ARTIST 1", null, it) }
        for (rows in listOf(listOf(item), emptyList())) {
            fun select(signals: List<ReleaseArtistActivity>) = recommendedReleaseArtists(rows, signals)
            for (signals in listOf(likes, listens)) {
                assertTrue(select(signals.take(1)).isEmpty())
                assertTrue(select(signals.take(2)).isEmpty())
                assertTrue(select(signals.take(2) + List(5) { signals.first() }).isEmpty())
                assertEquals(setOf("artist 1"), select(signals))
            }
            assertTrue(select(likes.take(2) + listens.take(2)).isEmpty())
            assertTrue(select(likes.take(2) + likes.last().copy(artist = "Artist 2")).isEmpty())
        }
    }

    @Test fun selectsTheFirstTenDistinctRecommendedArtistsAndSevenCompleteDates() {
        val rows = (1..13).reversed().map { i ->
            HomeRecommendationItem("pack", "request", "$i", "$i", "Track", if (i == 2) "Artist 1" else "Artist $i",
                i, i, i, "FOR_YOU", "HOME", "offline_pack", "TEST")
        }
        val activity = (1..13).flatMap { i -> (1..3).map {
            ReleaseArtistActivity("Artist $i", "$i-$it", -1)
        } }
        assertTrue(recommendedReleaseArtists(rows, emptyList()).isEmpty())
        val artists = recommendedReleaseArtists(rows, activity)
        assertEquals((1..11).filter { it != 2 }.map { "artist $it" }, artists.toList())
        assertEquals(10, recommendedReleaseArtists(emptyList(), activity).size)
        val today = LocalDate.parse("2026-11-25")
        fun matches(artist: String, date: String?) = isWeeklyArtistRelease(artist, date, artists, today)
        assertTrue(matches("Artist 11", "2026-11-19"))
        assertTrue(matches("Guest feat. ARTIST 1", "2026-11-25"))
        assertFalse(matches("Artist 12", "2026-11-25"))
        for (date in listOf("2026-11-18", "2026-11-26", "2026-11", "2026-11-31", null)) {
            assertFalse(matches("Artist 1", date))
        }
    }
}
