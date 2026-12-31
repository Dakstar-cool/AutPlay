package app.autplay.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.library.ArtistWelcomeStatus
import app.autplay.application.library.WelcomeArtist
import app.autplay.application.sync.ClientEventBinding
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ArtistSetupLayoutTest {
    @get:Rule val ui = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun phoneShowsThreeNamesPerRowAndOpensFavoritesOnlyAfterSaving() {
        val names = listOf("Ария", "Моя Мишель", "Zivert", "Bag Raiders", "Lorde", "ODESZA")
        val related = listOf("Кипелов", "Мастер", "Чёрный кофе")
        fun cards(labels: List<String>) = labels.map { WelcomeArtist(it, it, "fixture song") }
        fun id() = UUID.randomUUID().toString()
        val binding = ClientEventBinding(UserId(id()), DeviceId(id()), ServerProfileId(id()))
        var saved: List<String>? = null
        ui.setContent {
            AutPlayTheme(interfaceAnimationsEnabled = false) {
                showArtistSetup(
                    status = { ArtistWelcomeStatus(true, 3) },
                    browse = { parent, _, _ -> when (parent) {
                        null -> cards(names)
                        names.first() -> cards(related)
                        else -> emptyList()
                    } },
                    finish = { choices, _ -> saved = choices },
                    justRegistered = true,
                    importFavorites = { onSaved, close -> ExternalCollectionDialog(binding, "", true, onSaved, close) },
                )
            }
        }
        fun card(name: String) = ui.onNodeWithText(name)
        val grid = ui.onNodeWithTag("artist-grid")
        val gridBounds = grid.getUnclippedBoundsInRoot()
        if (gridBounds.width.value in 300f..539f && gridBounds.height.value >= 340f) {
            val row = names.take(3).map { card(it).getUnclippedBoundsInRoot() }
            assertEquals(row.first().top, row.last().top)
            assertTrue(row.zipWithNext().all { (left, right) -> left.right <= right.left })
            assertTrue(card(names[3]).getUnclippedBoundsInRoot().top > row.first().top)
        }
        for (name in listOf(names[0], related[0], related[1])) {
            grid.performScrollToNode(hasText(name))
            card(name).performClick().assertIsSelected()
        }
        ui.onNodeWithText("fixture song").assertDoesNotExist()
        ui.onNodeWithTag("external-link").assertDoesNotExist()
        capture("artists", ui.onNodeWithTag("artist-choices"))
        ui.onNodeWithText(context.getString(R.string.artist_setup_continue)).performClick()
        ui.runOnIdle { assertEquals(listOf(names[0], related[0], related[1]), saved) }
        ui.onNodeWithText(context.getString(R.string.ext_favorites)).performClick()
        ui.onNodeWithTag("external-link").assertIsDisplayed()
        ui.onNodeWithTag("external-favorites").assertDoesNotExist()
        capture("favorites", ui.onNode(isDialog()))
    }

    private fun capture(name: String, surface: SemanticsNodeInteraction) {
        if (InstrumentationRegistry.getArguments().getString("captureSetup") != "true") return
        val image = surface.captureToImage().asAndroidBitmap()
        context.openFileOutput("setup-$name.png", 0).use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
