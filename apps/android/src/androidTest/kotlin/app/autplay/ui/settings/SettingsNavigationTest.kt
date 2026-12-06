package app.autplay.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import app.autplay.CheckForAndroidUpdate
import app.autplay.LocalCheckForAndroidUpdate
import app.autplay.R
import app.autplay.data.settings.NonSecretSettings
import app.autplay.ui.AutPlayTheme
import app.autplay.ui.UiDestination
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun aboutChecksForUpdatesAndReportsTheResult() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val firstResult = CompletableDeferred<Result<Boolean>>()
        var attempts = 0
        val check: CheckForAndroidUpdate = {
            when (++attempts) {
                1 -> firstResult.await()
                2 -> Result.failure(IOException("offline"))
                else -> Result.success(true)
            }
        }
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalCheckForAndroidUpdate provides check) {
                    SettingsProductScreen(NonSecretSettings(), {}, {}, {}, {}, {}, {},
                        onNavigate = {}, page = UiDestination.SettingsAbout)
                }
            }
        }

        fun label(res: Int) = compose.onNodeWithText(context.getString(res))
        val button = label(R.string.android_update_check)
        button.performClick()
        button.assertIsNotEnabled()
        label(R.string.android_update_checking).assertIsDisplayed()
        compose.runOnIdle { firstResult.complete(Result.success(false)) }
        label(R.string.android_update_current).assertIsDisplayed()

        button.performClick()
        label(R.string.android_update_check_failed).assertIsDisplayed()
        label(R.string.android_update_current).assertDoesNotExist()

        button.performClick()
        label(R.string.android_update_check_failed).assertDoesNotExist()
        compose.runOnIdle { assertEquals(3, attempts) }
    }

    @Test fun diagnosticsChecksAccountAccessAndOffersAccountSetupInLocalMode() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val bound = mutableStateOf(false)
        var page: UiDestination? = null
        var probes = 0
        compose.setContent {
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SettingsProductScreen(NonSecretSettings(), {}, {}, {}, {}, {}, {},
                        onNavigate = { page = it }, page = UiDestination.SettingsDiagnostics,
                        checkConnection = if (bound.value) ({
                            probes++
                            if (probes == 2) throw java.io.IOException("offline")
                            if (probes == 3) throw app.autplay.application.server.ServerFeatureHttpException.from(503, null)
                        }) else null)
                }
            }
        }
        fun label(res: Int) = compose.onNodeWithText(context.getString(res))
        label(app.autplay.R.string.settings_account_devices).performClick()
        label(app.autplay.R.string.settings_developer_refresh).assertDoesNotExist()
        compose.runOnIdle { assertEquals(UiDestination.SettingsAccount, page); bound.value = true }
        label(app.autplay.R.string.server_check_connection).performClick()
        label(app.autplay.R.string.settings_account_reachable).assertIsDisplayed()
        label(app.autplay.R.string.server_check_connection).performClick()
        label(app.autplay.R.string.settings_account_check_network).assertIsDisplayed()
        label(app.autplay.R.string.server_check_connection).performClick()
        label(app.autplay.R.string.settings_account_service_unavailable).assertIsDisplayed()
        label(app.autplay.R.string.nav_server_features).assertDoesNotExist()
        compose.runOnIdle { assertEquals(3, probes) }
    }

    @Test fun profileAndSixSectionsNavigateAndLocalAudioActionIsDirect() {
        val page = mutableStateOf<UiDestination>(UiDestination.Settings)
        var audioRequests = 0
        compose.setContent {
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SettingsProductScreen(NonSecretSettings(), {}, {}, {}, {}, {}, {},
                        onNavigate = { page.value = it }, page = page.value, onChooseAudio = { audioRequests++ })
                }
            }
        }
        compose.onNodeWithTag("settings-row-settings-downloads").assertDoesNotExist()
        compose.onNodeWithTag("settings-row-profile").performClick()
        compose.runOnIdle { assertEquals(UiDestination.Profile, page.value) }
        assertEquals(6, UiDestination.settingsNavigation.size)
        UiDestination.settingsNavigation.forEach { destination ->
            compose.runOnIdle { page.value = UiDestination.Settings }
            compose.onNodeWithTag("settings-row-${destination.route}").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(destination, page.value) }
        }
        compose.runOnIdle { page.value = UiDestination.SettingsMusic }
        compose.onNodeWithTag("settings-add-audio").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, audioRequests) }
        compose.runOnIdle { page.value = UiDestination.SettingsAbout }
        compose.onNodeWithTag("settings-row-settings-diagnostics").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(UiDestination.SettingsDiagnostics, page.value) }
    }
}
