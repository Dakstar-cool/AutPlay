package app.autplay.ui

import app.autplay.application.library.ExternalCollection
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalCollectionPreviewTest {
    private val favorites = ExternalCollection.decode(Json.parseToJsonElement("""
        {"operation_id":"e2985428-de82-4936-8033-88522eb50e39","revision":1,"state":"PREVIEW",
         "name":"Test","action":"FAVORITES","read":1,"identified":1,"playable":1,
         "complete":true,"entries":[{"title":"Test song"}]}
    """).jsonObject)

    @Test fun welcomeRejectsMismatchedActionsBeforeConfirmEvenOnResume() = runBlocking {
        for (kind in listOf("PLAYLIST", "ALBUM")) {
            val set = favorites.copy(action = kind, state = "SESSION_PREVIEW", selectionKey = "test")
            val shown = mutableListOf<String>()
            val direct = readImportPreview(set, true, { error("Unexpected resume") }) { shown.add(it.state) }
            assertNull(direct)
            val resumed = readImportPreview(favorites.copy(state = "READING"), true, { set }) { shown.add(it.state) }
            assertNull(resumed)
            assertEquals(listOf("READING"), shown)
        }
    }

    @Test fun welcomeAcceptsFavoritesAndRegularImportStillAcceptsPlaylists() = runBlocking {
        val playlist = favorites.copy(action = "PLAYLIST")
        val welcome = readImportPreview(favorites.copy(state = "READING"), true, { favorites }) {}
        val ordinary = readImportPreview(playlist, false, { error("Unexpected resume") }) {}
        assertEquals(favorites, welcome)
        assertEquals(playlist, ordinary)
    }
}
