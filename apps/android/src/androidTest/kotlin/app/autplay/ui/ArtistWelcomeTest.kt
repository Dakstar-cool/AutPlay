package app.autplay.ui

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.autplay.application.library.ArtistWelcomeStatus
import app.autplay.application.library.WelcomeArtist
import app.autplay.ui.welcome.EditWelcomeArtistsDialog
import app.autplay.ui.welcome.showArtistWelcomeDialog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ArtistWelcomeTest {
    @get:Rule val ui = createComposeRule()

    @Test fun importCountsTowardTheGoalAndRelatedChoicesKeepTheirOrder() {
        var imported = false
        var saved: List<String>? = null
        fun cards(vararg names: String) = names.map { WelcomeArtist(it, it, "Song by $it") }
        ui.setContent {
            showArtistWelcomeDialog(false, {
                ArtistWelcomeStatus(true, 5, if (imported) listOf("Two") else emptyList())
            }, { parent, _, _ ->
                check(imported)
                when (parent) {
                    null -> cards("One", "Two", "Three")
                    "One" -> cards("Four", "Five")
                    "Four" -> cards("Six", "Seven")
                    else -> emptyList()
                }
            }, { artists, enforceMinimum ->
                check(enforceMinimum)
                saved = artists
            }, importFavorites = { onSaved, _ ->
                Button(onClick = { imported = true; onSaved() }) { Text("Confirm import") }
            })
        }
        ui.onNodeWithText("Import favorites").performClick()
        ui.onNodeWithText("Confirm import").performClick()
        ui.onNodeWithText("1 of 5 selected").assertExists()
        ui.onNodeWithText("Continue").assertIsNotEnabled()
        for (artist in listOf("One", "Four", "Six", "Three")) {
            ui.onNodeWithText(artist).performScrollTo().performClick()
        }
        ui.onNodeWithText("Continue").performClick()
        ui.runOnIdle { assertEquals(listOf("One", "Four", "Six", "Three"), saved) }
    }

    @Test fun enoughImportedArtistsFinishWithoutOpeningThePicker() {
        var imported = false
        var finished = false
        ui.setContent {
            showArtistWelcomeDialog(
                ru = false,
                status = { ArtistWelcomeStatus(true, 10, if (imported) List(10) { "$it" } else emptyList()) },
                browse = { _, _, _ -> error("The picker must not open") },
                finish = { artists, enforceMinimum -> check(enforceMinimum); assertEquals(emptyList<String>(), artists) },
                onFinished = { finished = true },
                importFavorites = { onSaved, _ ->
                    Button(onClick = { imported = true; onSaved() }) { Text("Confirm import") }
                },
            )
        }
        ui.onNodeWithText("Import favorites").performClick()
        ui.onNodeWithText("Confirm import").performClick()
        ui.runOnIdle { check(finished) }
        ui.onNodeWithText("Who do you like listening to?").assertDoesNotExist()
    }

    @Test fun manualSetupNeedsTenChoices() {
        val artists = (1..10).map { WelcomeArtist("$it", "Artist $it", "Song $it") }
        var saved: List<String>? = null
        ui.setContent {
            showArtistWelcomeDialog(
                ru = false,
                status = { ArtistWelcomeStatus(true, 10) },
                browse = { parent, _, _ -> if (parent == null) artists else emptyList() },
                finish = { choices, _ -> saved = choices },
                importFavorites = { _, _ -> error("Unexpected import") },
            )
        }
        ui.onNodeWithText("Choose artists").performClick()
        ui.onNodeWithText("Continue").assertIsNotEnabled()
        for (index in 1..9) ui.onNodeWithText("Artist $index").performScrollTo().performClick()
        ui.onNodeWithText("9 of 10 selected").assertExists()
        ui.onNodeWithText("Continue").assertIsNotEnabled()
        ui.onNodeWithText("Artist 10").performScrollTo().performClick()
        ui.onNodeWithText("Continue").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(artists.map { it.id }, saved) }
    }

    @Test fun editorLoadsSavedChoicesAndSavesOnlyAfterConfirmation() {
        val first = WelcomeArtist("first", "First artist", "First song")
        val second = WelcomeArtist("second", "Second artist", "Second song")
        var saved: List<String>? = null
        ui.setContent {
            EditWelcomeArtistsDialog(
                ru = false,
                load = { listOf(first) },
                browse = { parent, _, _ -> if (parent == null) listOf(second) else emptyList() },
                save = { saved = it },
                close = {},
            )
        }
        ui.onNodeWithText("First artist").assertIsSelected().performClick()
        ui.onNodeWithText("Second artist").performClick()
        ui.onNodeWithText("Continue").performClick()
        ui.onNodeWithText("Your new choices may replace", substring = true).assertExists()
        ui.onNodeWithText("Cancel").performClick()
        ui.runOnIdle { assertEquals(null, saved) }
        ui.onNodeWithText("Continue").performClick()
        ui.onNodeWithText("Save choices").performClick()
        ui.runOnIdle { assertEquals(listOf(second.id), saved) }
    }

    @Test fun canContinueWithAnEmptyCatalog() {
        var saved: List<String>? = null
        ui.setContent {
            showArtistWelcomeDialog(false, { ArtistWelcomeStatus(true, 0) }, { _, _, _ -> emptyList() },
                { artists, _ -> saved = artists }, importFavorites = { _, _ -> error("Unexpected import") })
        }
        ui.onNodeWithText("Choose artists").performClick()
        ui.onNodeWithText("Continue").performClick()
        ui.runOnIdle { assertEquals(emptyList<String>(), saved) }
    }
}
