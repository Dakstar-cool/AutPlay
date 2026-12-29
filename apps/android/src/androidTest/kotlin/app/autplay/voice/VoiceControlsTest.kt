package app.autplay.voice

import android.Manifest
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.localizedAppContext
import app.autplay.playback.ServicePlaybackSessionOwner
import app.autplay.ui.AppLanguage
import app.autplay.ui.AutPlayTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test

@UnstableApi
class VoiceControlsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun disabledEnglishControlsShowSettingsOnly() = disabled(AppLanguage.English, 1f, true)
    @Test fun disabledRussianControlsAtDoubleFontScale() = disabled(AppLanguage.Russian, 2f, false)

    private fun disabled(language: AppLanguage, fontScale: Float, motion: Boolean) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val store = applicationNonSecretSettingsStore(app)
        val before = runBlocking { store.playerControls.first() }
        assumeFalse(before.voiceEnabled)
        val permission = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
        val labels = localizedAppContext(app, language)
        val owner = ServicePlaybackSessionOwner(app)
        val wave = PersonalWaveQueue(AutPlayRuntime.database(app))
        compose.setContent {
            val base = LocalContext.current
            val localized = remember(base) { localizedAppContext(base, language) }
            CompositionLocalProvider(
                LocalContext provides localized,
                LocalConfiguration provides localized.resources.configuration,
                LocalResources provides localized.resources,
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                AutPlayTheme(interfaceAnimationsEnabled = motion) {
                    Row {
                        VoiceControls(owner, null, ActiveQueueContext.Absent, wave, null, { emptySet() }, allowed = true)
                    }
                }
            }
        }
        compose.waitUntil(15000) {
            compose.onAllNodes(hasTestTag("voice-microphone") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("voice-volume").assertDoesNotExist()
        compose.onNodeWithTag("voice-microphone").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        compose.waitUntil(15000) { compose.onAllNodesWithTag("voice-enabled").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("voice-enabled").performScrollTo().assertIsDisplayed().assertIsOff()
        compose.onNodeWithTag("voice-series").performScrollTo().assertIsOff().assertIsNotEnabled()
        compose.onNodeWithTag("voice-level").assertDoesNotExist()
        compose.onNodeWithTag("voice-mute").assertDoesNotExist()
        compose.onNodeWithText(labels.getString(R.string.voice_done)).performClick()
        compose.onNodeWithTag("voice-enabled").assertDoesNotExist()
        assertEquals(permission, app.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
        assertEquals(before, runBlocking { store.playerControls.first() })
    }
}
