package app.autplay.ui

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.library.ArtistWelcomeStatus
import app.autplay.application.library.WelcomeArtist
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ArtistWelcomeTest {
    @get:Rule val ui = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(id: Int) = ui.onNodeWithText(context.getString(id))
    private fun cards(vararg names: String) = names.map { WelcomeArtist(it, it, "Song by $it") }
    private fun artist(name: String): SemanticsNodeInteraction {
        ui.onNodeWithTag("artist-grid").performScrollToNode(hasText(name))
        return ui.onNodeWithText(name)
    }

    @Test fun choicesPrecedeFavoritesAndRelatedArtistsKeepTheirOrder() {
        val events = mutableListOf<String>()
        ui.setContent {
            showArtistSetup(
                status = { ArtistWelcomeStatus(true, 5, listOf("Two")) },
                browse = { parent, _, _ ->
                    when (parent) {
                        null -> cards("One", "Two", "Three")
                        "One" -> cards("Four", "Five", "Three")
                        "Four" -> cards("Six", "Seven", "Five")
                        else -> emptyList()
                    }
                },
                finish = { artists, enforce -> check(enforce); events.addAll(artists) },
                onFinished = { events.add("home") },
                importFavorites = { onSaved, _ ->
                    Button(onClick = { events.add("favorites"); onSaved() }) { Text("Confirm import") }
                },
            )
        }
        text(R.string.ext_favorites).assertDoesNotExist()
        artist("Two").assertIsSelected().assertIsNotEnabled()
        ui.onNodeWithText("Song by Two").assertDoesNotExist()
        text(R.string.artist_setup_continue).assertIsNotEnabled()
        for (name in listOf("One", "Four", "Six", "Three")) artist(name).performClick()
        text(R.string.artist_setup_continue).performClick()
        ui.runOnIdle { assertEquals(listOf("One", "Four", "Six", "Three"), events) }
        text(R.string.ext_favorites).performClick()
        ui.onNodeWithText("Confirm import").performClick()
        ui.runOnIdle { assertEquals(listOf("One", "Four", "Six", "Three", "favorites", "home"), events) }
    }

    @Test fun fullImportedCountDoesNotBypassTheNewFirstStepAndClosingImportKeepsTheSave() {
        var saves = 0
        var finished = false
        ui.setContent {
            showArtistSetup(
                status = { ArtistWelcomeStatus(true, 10, List(10) { "$it" }) },
                browse = { _, _, _ -> emptyList() },
                finish = { artists, enforce -> check(enforce && artists.isEmpty()); saves++ },
                onFinished = { finished = true },
                importFavorites = { _, close -> Button(onClick = close) { Text("Close import") } },
            )
        }
        ui.onNodeWithTag("artist-choices").assertExists()
        text(R.string.artist_setup_continue).performClick()
        text(R.string.ext_favorites).performClick()
        ui.onNodeWithText("Close import").performClick()
        text(R.string.artist_setup_later).performClick()
        ui.runOnIdle { check(finished); assertEquals(1, saves) }
    }

    @Test fun manualSetupNeedsTenChoices() {
        val artists = (1..10).map { WelcomeArtist("$it", "Artist $it", "Song $it") }
        var saved: List<String>? = null
        ui.setContent {
            showArtistSetup(
                status = { ArtistWelcomeStatus(true, 10) },
                browse = { parent, _, _ -> if (parent == null) artists else emptyList() },
                finish = { choices, _ -> saved = choices },
                importFavorites = { _, _ -> error("Unexpected import") },
            )
        }
        text(R.string.artist_setup_continue).assertIsNotEnabled()
        for (index in 1..9) artist("Artist $index").performClick()
        ui.onNodeWithContentDescription(context.getString(R.string.artist_setup_progress, 9, 10)).assertExists()
        text(R.string.artist_setup_continue).assertIsNotEnabled()
        artist("Artist 10").performClick()
        text(R.string.artist_setup_continue).assertIsEnabled().performClick()
        text(R.string.artist_setup_later).performClick()
        ui.runOnIdle { assertEquals(artists.map { it.id }, saved) }
    }

    @Test fun editorPreservesSearchSelectionAndSavesOnlyAfterConfirmation() {
        var saved: List<String>? = null
        ui.setContent {
            EditArtistChoices(
                load = { cards("First artist") },
                browse = { parent, query, _ ->
                    if (parent == null && query == "Second") cards("Second artist") else emptyList()
                },
                save = { saved = it },
                close = {},
            )
        }
        artist("First artist").assertIsSelected().performClick()
        ui.onNodeWithTag("artist-search").performTextInput("Second")
        ui.mainClock.advanceTimeBy(300)
        artist("Second artist").performClick()
        ui.onNodeWithContentDescription(context.getString(R.string.artist_setup_clear)).performClick()
        artist("Second artist").assertIsSelected()
        text(R.string.artist_setup_continue).performClick()
        text(R.string.artist_setup_warning).assertExists()
        text(R.string.artist_setup_cancel).performClick()
        ui.runOnIdle { assertEquals(null, saved) }
        text(R.string.artist_setup_continue).performClick()
        text(R.string.artist_setup_save).performClick()
        ui.runOnIdle { assertEquals(listOf("Second artist"), saved) }
    }

    @Test fun clearingSearchDoesNotCancelRelatedArtistsForASelection() {
        val answer = CompletableDeferred<List<WelcomeArtist>>()
        var started = false
        ui.setContent {
            showArtistSetup(
                status = { ArtistWelcomeStatus(true, 2) },
                browse = { parent, query, _ ->
                    when {
                        parent == "Found" -> { started = true; answer.await() }
                        query == "Find" -> cards("Found")
                        else -> cards("Initial")
                    }
                },
                finish = { _, _ -> error("Unexpected save") },
                importFavorites = { _, _ -> error("Unexpected import") },
            )
        }
        ui.onNodeWithTag("artist-search").performTextInput("Find")
        ui.mainClock.advanceTimeBy(300)
        artist("Found").performClick()
        ui.runOnIdle { check(started) }
        ui.onNodeWithContentDescription(context.getString(R.string.artist_setup_clear)).performClick()
        ui.runOnIdle { answer.complete(cards("Related")) }
        artist("Found").assertIsSelected()
        artist("Related").assertIsDisplayed()
        ui.onAllNodesWithText("Related").assertCountEquals(1)
    }

    @Test fun sharedMusicWindowDoesNotErasePendingChoices() {
        val shared = mutableStateOf(false)
        var saved: List<String>? = null
        ui.setContent {
            showArtistSetup(
                status = { ArtistWelcomeStatus(true, 1) },
                browse = { parent, _, _ -> if (parent == null) cards("Solo") else emptyList() },
                finish = { ids, _ -> saved = ids },
                suspended = shared.value,
                importFavorites = { _, _ -> error("Unexpected import") },
            )
        }
        artist("Solo").performClick()
        ui.runOnIdle { shared.value = true }
        ui.onNodeWithTag("artist-choices").assertDoesNotExist()
        ui.runOnIdle { shared.value = false }
        artist("Solo").assertIsSelected()
        text(R.string.artist_setup_continue).performClick()
        text(R.string.artist_setup_later).performClick()
        ui.runOnIdle { assertEquals(listOf("Solo"), saved) }
    }

    @Test fun canContinueWithAnEmptyCatalog() {
        var saved: List<String>? = null
        ui.setContent {
            showArtistSetup({ ArtistWelcomeStatus(true, 0) }, { _, _, _ -> emptyList() },
                { artists, _ -> saved = artists }, importFavorites = { _, _ -> error("Unexpected import") })
        }
        text(R.string.artist_setup_continue).performClick()
        text(R.string.artist_setup_later).performClick()
        ui.runOnIdle { assertEquals(emptyList<String>(), saved) }
    }

    @Test fun completedAccountSkipsBothSteps() {
        ui.setContent {
            showArtistSetup({ ArtistWelcomeStatus(false, 0) }, { _, _, _ -> error("Unexpected browse") },
                { _, _ -> error("Unexpected finish") }, importFavorites = { _, _ -> error("Unexpected import") })
        }
        ui.onNodeWithTag("artist-choices").assertDoesNotExist()
        text(R.string.artist_setup_offer).assertDoesNotExist()
    }

    @Test fun lostResponseAfterCommitStillOffersImportWithoutSecondSave() {
        var saves = 0
        ui.setContent {
            showArtistSetup({ ArtistWelcomeStatus(saves == 0, 1) }, { _, _, _ -> cards("Solo") },
                { _, _ -> saves++; error("Lost reply") }, importFavorites = { _, _ -> error("Unexpected import") })
        }
        artist("Solo").performClick()
        text(R.string.artist_setup_continue).performClick()
        text(R.string.artist_setup_later).performClick()
        ui.runOnIdle { assertEquals(1, saves) }
    }
}
