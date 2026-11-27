package app.autplay.application.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class AlbumTracklistTest {
    @Test fun reopenedAlbumUsesSavedTracksAndRefreshFailureKeepsThemVisible() = kotlinx.coroutines.runBlocking {
        val page = Json.parseToJsonElement("""{"source":"discogs","id":"123","tracks":[{"title":"Song"}]}""").jsonObject
        var disk: SavedCatalogDocument? = null
        val titles = mutableListOf<String>()
        val show: (AlbumTracklist) -> Unit = { titles += it.tracks.single().title }
        readAlbumTracklist(null, false, 0L, show, { page }, { disk = SavedCatalogDocument(it, 0L) })
        readAlbumTracklist(disk, false, 1L, show, { error("fresh album requested network") }, { error("unexpected write") })
        val offline = runCatching {
            readAlbumTracklist(disk, false, CATALOG_PAGE_FRESH_MS, show, { throw java.io.IOException() }, { error("unexpected write") })
        }
        assertTrue(offline.exceptionOrNull() is java.io.IOException)
        assertEquals(listOf("Song", "Song", "Song"), titles)
        val updated = Json.parseToJsonElement("""{"source":"discogs","id":"123","tracks":[{"title":"Song","in_vault":true}]}""").jsonObject
        readAlbumTracklist(disk, true, 2L, { }, { updated }, { disk = SavedCatalogDocument(it, 2L) })
        assertEquals(true, decodeAlbumTracklist(requireNotNull(disk).document).tracks.single().inVault)
        assertEquals(albumTracklistKey("edition", null, "Old", null, null), albumTracklistKey("edition", null, "New", null, null))
    }

    @Test fun preservesPrintedPositionsRepeatedSongsAndUnknownAvailability() {
        val rows = decodeAlbumTracklist(Json.parseToJsonElement("""
            {"source":"discogs","id":"123","tracks":[
                {"position":"A1","title":"Theme","in_vault":true},
                {"position":"B4","title":"Theme","in_vault":null},
                {"position":"B5","title":"Finale","in_vault":false}]}
        """).jsonObject).tracks
        assertEquals(listOf("A1", "B4", "B5"), rows.map { it.position })
        assertEquals(listOf(true, null, false), rows.map { it.inVault })
    }

    @Test fun onlyReleaseLinksAndNumericIdsCanSelectDiscogsEditions() {
        assertEquals("123", discogsReleaseId("123"))
        assertEquals("123", discogsReleaseId("https://www.discogs.com/ru/release/123-Album"))
        assertNull(discogsReleaseId("https://www.discogs.com/master/123"))
        assertNull(discogsReleaseId("https://example.org/release/123"))
    }
}
