package app.autplay.ui.profilepairing

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.sync.MusicResetStatus
import app.autplay.ui.AutPlayTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class MusicResetControlTest {
    @get:Rule val compose = createComposeRule()

    @Test fun onlyTheThirdConfirmationStartsResetAndEachStepWarns() {
        val strings = InstrumentationRegistry.getInstrumentation().targetContext
        var calls = 0
        val actions = MusicResetActions(status = { MusicResetStatus(null, false) }, reset = { _, _ -> calls++ })
        compose.setContent { AutPlayTheme { MusicResetControl(actions, true) } }
        fun open() = compose.onNodeWithTag("music-reset-open").performClick()
        fun confirm() = compose.onNodeWithTag("music-reset-confirm").performClick()
        fun cancel() = compose.onNodeWithTag("music-reset-cancel").performClick()
        fun warning(res: Int) = compose.onNodeWithText(strings.getString(res)).assertIsDisplayed()

        open()
        warning(R.string.music_reset_warning_data)
        confirm()
        warning(R.string.music_reset_warning_devices)
        cancel()
        compose.runOnIdle { assertEquals(0, calls) }

        open()
        warning(R.string.music_reset_warning_data)
        confirm()
        warning(R.string.music_reset_warning_devices)
        confirm()
        warning(R.string.music_reset_warning_final)
        compose.runOnIdle { assertEquals(0, calls) }
        confirm()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("music-reset-confirm").fetchSemanticsNodes().isEmpty()
        }
        compose.runOnIdle { assertEquals(1, calls) }
        warning(R.string.music_reset_complete)
    }
}
