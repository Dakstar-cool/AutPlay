package app.autplay.desktop.presentation

import app.autplay.application.desktop.account.AccountLease
import app.autplay.application.desktop.account.AccountUuid
import app.autplay.application.server.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopCatalogFilesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun anotherWindowReadsSavedArtworkAndTracksWithoutNetworkOnlyForTheSameAccount() = runBlocking {
        val root = folder.root.toPath().toRealPath()
        val lease = AccountLease(AccountUuid.random(), AccountUuid.random(), AccountUuid.random(), AccountUuid.random(),
            1, AccountUuid.random(), 1, null, 1, null)
        val album = Json.parseToJsonElement("""{"source":"discogs","id":"123","tracks":[{"title":"Carol of the Bells"}]}""").jsonObject
        val first = DesktopCatalogFiles(root)
        val key = albumTracklistKey(null, "123", null, "Ice Nine Kills", null)
        readAlbumTracklist(null, false, 0L, {}, { album }, { first.write(lease, key, it.toString().encodeToByteArray()) })
        val cover = app.autplay.desktop.sync.DomainRoute.DiscogsCover("123")
        val image = java.io.ByteArrayOutputStream().use { stream ->
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(64, 32, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", stream)
            stream.toByteArray()
        }
        val online = DesktopCatalogArtwork(first, { assertEquals(lease, it) }, { _, _ -> image.copyOf() })
        online.cover(lease, cover) { assertEquals(64, it.width) }
        assertNotNull(online.visibleCover(lease, cover))

        val reopened = DesktopCatalogFiles(root)
        val saved = requireNotNull(reopened.read(lease, key, 2000))
        readAlbumTracklist(SavedCatalogDocument(Json.parseToJsonElement(saved.bytes.decodeToString()).jsonObject, saved.savedAt),
            false, saved.savedAt + 1, { assertEquals("Carol of the Bells", it.tracks.single().title) },
            { error("offline") }, { error("fresh album should not be replaced") })
        val offline = DesktopCatalogArtwork(reopened, { assertEquals(lease, it) }, { _, _ -> error("offline cover fetched") })
        val unavailable = app.autplay.desktop.sync.DomainRoute.DiscogsCover("456")
        var attempts = 0
        val missing = DesktopCatalogArtwork(reopened, {}, { _, _ -> attempts++; null })
        repeat(2) { missing.cover(lease, unavailable) { error("Missing image") } }
        assertEquals(1, attempts)
        assertNull(offline.visibleCover(lease, cover))
        offline.cover(lease, cover) { assertEquals(32, it.height) }
        assertNotNull(offline.visibleCover(lease, cover))
        assertNull(reopened.read(lease.copy(scopeId = AccountUuid.random()), key, 2000))
        assertNull(reopened.read(lease, key, 4))
    }
}
