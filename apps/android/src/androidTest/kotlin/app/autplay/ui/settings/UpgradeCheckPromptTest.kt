package app.autplay.ui.settings

import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.autplay.R
import app.autplay.data.local.ProfileUpgradeSession
import app.autplay.ui.AutPlayTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Render the opt-in UI on its own. No MainActivity, production singleton, database or profile. */
@RunWith(AndroidJUnit4::class)
class UpgradeCheckPromptTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val calls = mutableListOf<String>()

    private fun text(id: Int) = compose.onNodeWithText(compose.activity.getString(id))

    private fun prompt(available: Boolean) {
        val shown = mutableStateOf(true)
        compose.setContent {
            if (shown.value) UpgradeCheckPrompt(
                enable = { calls.add("enable"); available },
                open = { calls.add("open"); shown.value = false },
                cancel = { calls.add("cancel"); shown.value = false },
            )
        }
        text(R.string.upgrade_check_prompt).assertIsDisplayed()
        text(R.string.upgrade_check_start).assertIsDisplayed()
        text(R.string.upgrade_check_cancel).assertIsDisplayed()
        compose.runOnIdle {
            check(calls.isEmpty())
            check(compose.activity.window.attributes.flags and FLAG_SECURE != 0)
        }
    }

    private fun closed(vararg expected: String) {
        text(R.string.upgrade_check_title).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(expected.toList(), calls)
            check(compose.activity.window.attributes.flags and FLAG_SECURE == 0)
        }
    }

    @Test fun cancelNeverEnablesOrOpens() {
        prompt(available = true)
        text(R.string.upgrade_check_cancel).performClick()
        closed("cancel")
    }

    @Test fun explicitChoiceEnablesBeforeOpening() {
        prompt(available = true)
        text(R.string.upgrade_check_start).performClick()
        closed("enable", "open")
    }

    @Test fun alreadyOpenedDatabaseRequiresAcknowledgementAndDoesNotRetry() {
        prompt(available = false)
        text(R.string.upgrade_check_start).performClick()
        text(R.string.upgrade_check_late).assertIsDisplayed()
        text(R.string.upgrade_check_start).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("enable"), calls) }
        text(R.string.upgrade_check_open).performClick()
        closed("enable", "open")
    }

    @Test fun stoppingHidesAllSixResults() {
        val session = ProfileUpgradeSession()
        try {
            compose.setContent {
                val status = session.state.collectAsState().value
                AutPlayTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (status.enabled) UpgradeCheckResults(status, session::stop)
                    }
                }
            }
            val rows = listOf(
                R.string.upgrade_check_migration, R.string.upgrade_check_queue,
                R.string.upgrade_check_history, R.string.upgrade_check_sync,
                R.string.upgrade_check_repeat, R.string.upgrade_check_extension,
            ).map { field ->
                compose.activity.getString(R.string.upgrade_check_row,
                    compose.activity.getString(field), compose.activity.getString(R.string.upgrade_check_waiting))
            }
            rows.forEach { compose.onNodeWithText(it).performScrollTo().assertIsDisplayed() }
            text(R.string.upgrade_check_stop).performScrollTo().assertIsDisplayed().performClick()
            compose.runOnIdle { check(!session.state.value.enabled) }
            rows.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
            text(R.string.upgrade_check_stop).assertDoesNotExist()
        } finally {
            session.stop()
        }
    }
}
