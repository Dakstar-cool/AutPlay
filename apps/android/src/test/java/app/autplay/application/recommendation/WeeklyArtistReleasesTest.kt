package app.autplay.application.recommendation

import app.autplay.data.local.dao.ArtistListeningTotal
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class WeeklyArtistReleasesTest {
    @Test fun thresholdUsesHeardMillisecondsAndCombinesCreditsWithoutDoubleCounting() {
        val history = listOf(
            ArtistListeningTotal("One", 3_599_999L),
            ArtistListeningTotal("Two", 3_600_000L),
            ArtistListeningTotal("Three", 3_600_001L),
            ArtistListeningTotal("Four feat. Two", 1_800_000L),
            ArtistListeningTotal("FOUR", 1_800_000L),
            ArtistListeningTotal("Guest feat. Guest", 1_800_000L),
            ArtistListeningTotal("", 4_000_000L),
        )
        assertTrue(recommendedReleaseArtists(emptyList()).isEmpty())
        assertEquals(setOf("two", "three", "four"), recommendedReleaseArtists(history))
        assertTrue("one" in recommendedReleaseArtists(history + ArtistListeningTotal("ONE", 1)))
    }

    @Test fun allQualifiedArtistsAreEligibleForSevenDaysAndTheCurrentMonth() {
        val artists = recommendedReleaseArtists((1..13).map { ArtistListeningTotal("Artist $it", 3_600_000L + it) })
        assertEquals((13 downTo 1).map { "artist $it" }, artists.toList())
        val today = LocalDate.parse("2026-11-25")
        fun matches(artist: String, date: String?) = isWeeklyArtistRelease(artist, date, artists, today)
        assertTrue(matches("Artist 11", "2026-11-19"))
        assertTrue(matches("Guest feat. ARTIST 1", "2026-11-25"))
        assertTrue(matches("Artist 12", "2026-11-25"))
        assertFalse(matches("Artist 14", "2026-11-25"))
        assertTrue(matches("Artist 1", "2026-11"))
        for (date in listOf("2026-11-18", "2026-11-26", "2026-10", "2026-12", "2026-11-31", null)) {
            assertFalse(matches("Artist 1", date))
        }
    }

    @Test fun monthOnlyDoesNotBecomeARealDayAtYearRollover() {
        val today = LocalDate.parse("2027-01-02")
        for (days in listOf(6L, 14L)) {
            assertEquals(ReleasePeriod.Recent, releasePeriod("2027-01", today, days))
            assertEquals(ReleasePeriod.Earlier, releasePeriod("2026-12", today, days))
            assertEquals(ReleasePeriod.Recent, releasePeriod("2026-12-31", today, days))
            assertEquals(ReleasePeriod.Recent, releasePeriod(today.minusDays(days).toString(), today, days))
            assertEquals(ReleasePeriod.Earlier, releasePeriod(today.minusDays(days + 1).toString(), today, days))
            for (invalid in listOf("2027-01-03", "2027-02", "2027", "2026-13", "2026-00", "2026-02-29", null)) {
                assertNull(releasePeriod(invalid, today, days))
            }
        }
    }
}
