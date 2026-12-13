package app.autplay

import app.autplay.application.library.CoreReleaseDetailTrack
import app.autplay.application.server.AlbumPosition
import org.junit.Assert.assertEquals
import org.junit.Test

class AlbumPlaybackActionsTest {
    @Test fun editionKeepsPrintedOrderDiscRestartsAndRepeatedRecordings() {
        val rows = listOf(
            AlbumPosition("A1", 1, "Opening", null, null, "r1", true),
            AlbumPosition("A2", 1, "Missing", null, null, "missing", false),
            AlbumPosition("1", 2, "Reprise", null, null, "r2", true),
            AlbumPosition("2", 2, "Opening", null, null, "r1", true),
        )
        val local = CoreReleaseDetailTrack("entry", "rec", 2, 1, "1", "Reprise", "Artist", null, "local", "r2")
        assertEquals(listOf("0" to "first", "2" to "local", "3" to "first"),
            editionQueueRows(rows, mapOf(2 to local), mapOf("r1" to "first", "r2" to "alternate")))
    }

    @Test fun neverSubstitutesAnotherRecordingWithSameTitle() {
        val rows = listOf(
            AlbumPosition("1", 1, "Intro", null, null, "missing", true),
            AlbumPosition("1", 2, "Intro", null, null, "available", true),
        )
        assertEquals(listOf("1" to "track"), editionQueueRows(rows, emptyMap(), mapOf("available" to "track")))
    }
}
