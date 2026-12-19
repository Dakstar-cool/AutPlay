package app.autplay.ui

import app.autplay.application.artist.ArtistAppearance
import app.autplay.application.artist.ArtistLocalTarget
import app.autplay.data.local.dao.ArtistPlaybackRef
import app.autplay.data.local.dao.ArtistPlaybackSource
import app.autplay.domain.ServerId
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID

class ArtistRecordingsTest {
    @Test fun catalogLinksKeepNamesakesAndUseEachValidArtistIdOnce() {
        val members = kotlinx.serialization.json.Json.parseToJsonElement("""[
            {"mbid":"${id(1)}","name":null},
            {"mbid":"${id(1)}","name":"Same"},
            {"mbid":"${id(1)}","name":"Alias"},
            {"mbid":"${id(2)}","name":"Same"},
            {"mbid":"${id(3)}","name":" "},
            {"mbid":"bad","name":"AC/DC"}
        ]""") as kotlinx.serialization.json.JsonArray
        assertEquals(listOf(id(1) to "Same", id(2) to "Same"), performerLinks(members))
    }

    @Test
    fun queueFollowsPopularRowsWithPublicLocalAndUnknownCounts() {
        val local = recording("local", "Welcome to Horrorwood", 14)
        val public = recording("public", "Hip to Be Scared", 50)
        val tied = recording("tied", "A Grave Mistake", 14)
        val unavailable = recording("missing", "Funeral Derangements", 99)
        val unknown = recording("unknown", "The Shower Scene", 0)
        val publicMbid = id(2)
        val publicOnlyMbid = id(3)
        val state = CoreProductDetailUiState(
            target = null,
            artistAppearances = listOf(unknown, public, unavailable, local, tied, local),
            libraryRecordings = mapOf(publicMbid to public.displayKey),
            publicCounts = mapOf(publicMbid to 3, publicOnlyMbid to 7),
        )
        val rows = artistRecordings(state)
        assertEquals(listOf(unavailable, tied, local, public, unknown), rows.map { it.local })

        val available = listOf(
            ArtistPlaybackRef("unknown", null),
            ArtistPlaybackRef("local", null),
            ArtistPlaybackRef("tied", null),
            ArtistPlaybackRef("public", publicMbid),
            ArtistPlaybackRef("public-copy", publicMbid),
            ArtistPlaybackRef("catalogue-only", publicOnlyMbid),
        )
        assertEquals(
            listOf("tied", "local", "catalogue-only", "public", "unknown"),
            artistPlaybackTrackIds(rows, available, state.publicCounts),
        )
        assertEquals(
            listOf("tied", "local", "catalogue-only", "public-copy", "unknown"),
            artistPlaybackTrackIds(rows, available.filterNot { it.trackId == "public" }, state.publicCounts),
        )
    }

    @Test
    fun catalogCountsAndPersonalPlaysStayDistinctAfterReloadAndWithIncompleteData() {
        val known = recording("known", "Known", 12)
        val local = recording("local", "Local", 7)
        val zero = recording("zero", "Zero", 99)
        val unknown = recording("unknown", "Unknown", 0)
        val state = CoreProductDetailUiState(null, artistAppearances = listOf(unknown, local, zero, known),
            libraryRecordings = mapOf(id(1) to known.displayKey, id(2) to zero.displayKey),
            publicCounts = mapOf(id(1) to 19L), ranking = mapOf(zero.displayKey to 0L))
        val rows = artistRecordings(state)
        assertEquals(listOf(known, local, zero, unknown), rows.map { it.local })
        assertEquals(listOf(19L, null, 0L, null), rows.map { it.publicCount })
        assertEquals(listOf(12L, 7L, 99L, null), rows.map { it.personalCount })
        assertEquals(rows, artistRecordings(state.copy(artistAppearances = state.artistAppearances.reversed())))
    }

    @Test fun onlyCompletedMedia3CopiesReceiveDownloadPriority() {
        val sources = listOf(
            ArtistPlaybackSource("stale", null, "removed", false),
            ArtistPlaybackSource("stream", null, "evicted", true),
            ArtistPlaybackSource("valid", null, "old", false),
            ArtistPlaybackSource("valid", null, "saved", false),
        )
        val available = availableArtistRefs(sources, setOf("saved"))
        assertEquals(listOf(ArtistPlaybackRef("stream", null), ArtistPlaybackRef("valid", null, true)), available)
        val rows = listOf("stale", "stream", "valid").mapIndexed { i, name -> recording(name, name, 30 - i) }
        val state = CoreProductDetailUiState(target = null, artistAppearances = rows)
        assertEquals(listOf("valid", "stream"), artistPlaybackTrackIds(artistRecordings(state), available, emptyMap()))
    }

    @Test
    fun downloadedTracksPlayFirstAndWinOverAnEquivalentStream() {
        val popular = recording("popular", "Popular", 50)
        val stream = recording("stream", "Duplicate", 20, id(1))
        val downloaded = recording("downloaded", "Downloaded", 10)
        val state = CoreProductDetailUiState(target = null, artistAppearances = listOf(popular, stream, downloaded))
        val playable = listOf(
            ArtistPlaybackRef("popular", null),
            ArtistPlaybackRef("stream", id(1)),
            ArtistPlaybackRef("downloaded-copy", id(1), downloaded = true),
            ArtistPlaybackRef("downloaded", null, downloaded = true),
        )

        assertEquals(
            listOf("downloaded-copy", "downloaded", "popular"),
            artistPlaybackTrackIds(artistRecordings(state), playable, emptyMap()),
        )
    }

    @Test
    fun offlineQueueKeepsLocalCountsAndBreaksEqualTitlesByRecordingId() {
        val z = recording("z", "Same song", 10, id(2))
        val a = recording("a", "same song", 10, id(1))
        val unknown = recording("unknown", "A title", 0)
        val state = CoreProductDetailUiState(target = null, artistAppearances = listOf(z, unknown, a))
        val rows = artistRecordings(state)
        val available = listOf("z", "unknown", "a").map { ArtistPlaybackRef(it, null) }
        assertEquals(listOf(a, z, unknown), rows.map { it.local })
        assertEquals(listOf("a", "z", "unknown"), artistPlaybackTrackIds(rows, available, emptyMap()))
    }

    private fun recording(ref: String, title: String, count: Int, id: String? = null): ArtistAppearance =
        ArtistAppearance(null, "RECORDING", id?.let(::ServerId), title, ArtistLocalTarget.Track(ref), count)

    private fun id(number: Long): String = UUID(0, number).toString()
}
