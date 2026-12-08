package app.autplay.work

import app.autplay.application.server.InternetMusicCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackAudioRecoveryTest {
    private val studio = InternetMusicCandidate("studio", "Queue Up For Infinity", "April Rain", "source", 341_000)

    @Test fun downloadUsesTheExactCreditTitleAndClosestDuration() {
        val candidates = listOf(
            studio.copy(id = "live", title = "Queue Up For Infinity (Live)"),
            studio.copy(id = "cover", artist = "Another artist"),
            studio.copy(id = "short", durationMs = 338_000),
            studio,
        )
        assertEquals(studio, matchTrackAudio(candidates, "queue up for infinity", "April Rain", 341_120))
        assertNull(matchTrackAudio(candidates.dropLast(1), studio.title, studio.artist, 341_120))
    }

    @Test fun downloadDoesNotGuessBetweenEquallyMatchingRecordings() {
        assertNull(matchTrackAudio(listOf(studio, studio.copy(id = "duplicate")), studio.title, studio.artist, 341_000))
        assertEquals(studio, matchTrackAudio(listOf(studio), studio.title, studio.artist, null))
    }
}
