package app.autplay

import app.autplay.application.library.CoreReleaseDetailTrack
import app.autplay.application.server.AlbumPosition
import app.autplay.application.server.AlbumEditionChoice
import app.autplay.application.server.AlbumTracklist
import app.autplay.ui.localEditionRows
import app.autplay.ui.matchAlbumRow
import app.autplay.application.library.CoreAlbumTrackIdentity
import org.junit.Assert.assertNotEquals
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
        val edition = AlbumTracklist(AlbumEditionChoice("discogs", "123", ""), rows)
        val actual = editionQueueRows(edition, mapOf(2 to local), mapOf("r1" to "first", "r2" to "alternate"))
        assertEquals(listOf(0, 2, 3).map(edition::slot), actual.map { it.first })
        assertEquals(listOf("first", "local", "first"), actual.map { it.second })
        assertEquals(3, actual.map { albumEntryId("snapshot", it.first) }.distinct().size)
        assertNotEquals(albumEntryId("snapshot", edition.slot(0)), albumEntryId("next", edition.slot(0)))
    }

    @Test fun repeatedLocalPositionsMatchTheirDiscAndOnlyMissingSlotsAreAppended() {
        val opening = CoreReleaseDetailTrack("a", "one", 1, 1, "1", "Opening", "Artist", null, "same", "r1")
        val reprise = opening.copy(localReleaseTrackId = "b", localRecordingId = "two", title = "Reprise",
            numberText = "2", sequenceNo = 2, localUserTrackRefId = "other", serverRecordingId = "r2")
        val repeat = opening.copy(localReleaseTrackId = "c", mediumPosition = 2)
        val extra = opening.copy(localReleaseTrackId = "d", mediumPosition = 3)
        val tracks = listOf(repeat, extra, reprise, opening)
        val edition = AlbumTracklist(null, listOf(
            AlbumPosition("1", 1, "Opening", null, null, "r1", true),
            AlbumPosition("2", 1, "Reprise", null, null, "r2", true),
            AlbumPosition("1", 2, "Opening", null, null, "r1", true),
        ))
        val linked = localEditionRows(edition, tracks)
        assertEquals(mapOf(0 to opening, 1 to reprise, 2 to repeat), linked)
        val local = localAlbumRows(tracks)
        assertEquals(listOf("a", "b", "c", "d"), local.map { it.first })
        val queue = editionQueueRows(edition, linked, emptyMap(), local)
        assertEquals(listOf("same", "other", "same", "same"), queue.map { it.second })
        assertEquals(edition.tracks.indices.map(edition::slot) + "d", queue.map { it.first })
        val playing = CoreAlbumTrackIdentity("same", "one", "r1", "s", albumEntryId("s", edition.slot(2)).value)
        assertEquals(2, playing.matchAlbumRow(tracks, edition, linked).online)
        assertEquals(2, playing.matchAlbumRow(emptyList(), edition, emptyMap()).online)
        val bonus = playing.copy(queueEntryId = albumEntryId("s", "d").value).matchAlbumRow(tracks, edition, linked)
        assertEquals(extra, bonus.local)
        assertEquals(null, bonus.online)
    }

    @Test fun neverSubstitutesAnotherRecordingWithSameTitle() {
        val rows = listOf(
            AlbumPosition("1", 1, "Intro", null, null, "missing", true),
            AlbumPosition("1", 2, "Intro", null, null, "available", true),
        )
        val edition = AlbumTracklist(null, rows)
        assertEquals(listOf(edition.slot(1) to "track"), editionQueueRows(edition, emptyMap(), mapOf("available" to "track")))
    }
}
