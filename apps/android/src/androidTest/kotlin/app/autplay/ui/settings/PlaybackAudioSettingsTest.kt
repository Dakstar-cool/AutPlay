package app.autplay.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.data.settings.EqualizerPreset
import app.autplay.data.settings.PlaybackAudioSettings
import app.autplay.localizedAppContext
import app.autplay.ui.AppLanguage
import app.autplay.ui.AutPlayTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PlaybackAudioSettingsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun gainModesPreampAndEqualizerControlsApplyAndReset() {
        var latest = PlaybackAudioSettings()
        compose.setContent {
            var settings by remember { mutableStateOf(latest) }
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PlaybackAudioSettingsPanel(settings) { transform -> settings = transform(settings); latest = settings }
                }
            }
        }
        compose.onNodeWithTag("replay-gain-OFF").assertIsSelected()
        compose.onNodeWithTag("replay-gain-preamp").assertDoesNotExist()
        compose.onNodeWithTag("replay-gain-protection").assertDoesNotExist()
        compose.onNodeWithTag("replay-gain-TRACK").performClick().assertIsSelected()
        compose.onNodeWithTag("replay-gain-preamp").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(-3f) }
        compose.runOnIdle { assertEquals("TRACK", latest.replayGainMode); assertEquals(-3, latest.preampDb) }
        compose.onNodeWithTag("replay-gain-ALBUM").performScrollTo().performClick()
        compose.onNodeWithTag("replay-gain-protection").performScrollTo().assertIsOn().performClick().assertIsOff()
        compose.onNodeWithTag("equalizer-enabled").performScrollTo().assertIsOff().performClick().assertIsOn()
        compose.onNodeWithTag("equalizer-band-2").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(-6f) }
        compose.runOnIdle { assertEquals(-6, latest.equalizerBandsDb[2]); assertEquals("ALBUM", latest.replayGainMode) }
        compose.onNodeWithTag("equalizer-reset").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(List(5) { 0 }, latest.equalizerBandsDb) }
        compose.onNodeWithTag("equalizer-enabled").performScrollTo().performClick().assertIsOff()
        compose.onNodeWithTag("equalizer-band-2").assertDoesNotExist()
        compose.onNodeWithTag("replay-gain-OFF").performScrollTo().performClick()
        compose.onNodeWithTag("replay-gain-preamp").assertDoesNotExist()
        compose.runOnIdle { assertEquals("OFF", latest.replayGainMode); assertEquals(-3, latest.preampDb) }
        compose.onNodeWithTag("replay-gain-TRACK").performScrollTo().performClick()
        compose.onNodeWithTag("replay-gain-protection").assertIsOff()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithTag("replay-gain-preamp").assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, context.getString(R.string.settings_audio_level_db, -3),
        ))
    }

    @Test fun draggingMiddleBandUpChangesOnlyThatBandAndClearsWarmPreset() {
        var settings by mutableStateOf(PlaybackAudioSettings())
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1f)) {
                AutPlayTheme {
                    Column(Modifier.width(360.dp).verticalScroll(rememberScrollState())) {
                        PlaybackAudioSettingsPanel(settings) { settings = it(settings) }
                    }
                }
            }
        }
        compose.onNodeWithTag("equalizer-enabled").performClick().assertIsOn()
        val warm = compose.onNodeWithTag("equalizer-preset-warm")
        warm.performClick().assertIsSelected()
        val initial = EqualizerPreset.Warm.bandsDb
        compose.runOnIdle { assertEquals(initial, settings.equalizerBandsDb) }

        val bands = List(5) { compose.onNodeWithTag("equalizer-band-$it") }
        val middle = bands[2].performScrollTo()
        val bounds = bands.map { band ->
            band.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(160.dp)
                .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
                .getUnclippedBoundsInRoot()
        }
        bounds.zipWithNext().forEach { (left, right) ->
            assertEquals(left.top, right.top)
            assertEquals(left.bottom, right.bottom)
            assertTrue(left.right <= right.left)
        }
        middle.performTouchInput { swipe(center.copy(y = height * .86f), center) }
        compose.runOnIdle { assertEquals(initial, settings.equalizerBandsDb) }
        middle.performScrollTo().performTouchInput { swipe(center, center.copy(y = height * .2f)) }
        warm.assertIsNotSelected()
        compose.runOnIdle {
            val updated = settings.equalizerBandsDb
            assertTrue(updated[2] in 1..12)
            assertEquals(initial, updated.toMutableList().apply { set(2, initial[2]) })
        }
    }

    @Test fun russianChoicesFitAtDoubleFontScale() = largeChoices(AppLanguage.Russian)
    @Test fun englishChoicesFitAtDoubleFontScale() = largeChoices(AppLanguage.English)

    private fun largeChoices(language: AppLanguage) {
        compose.setContent {
            var settings by remember { mutableStateOf(PlaybackAudioSettings(replayGainMode = "UNKNOWN")) }
            val base = LocalContext.current
            val localized = remember(base) { localizedAppContext(base, language) }
            CompositionLocalProvider(
                LocalContext provides localized,
                LocalResources provides localized.resources,
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                AutPlayTheme(interfaceAnimationsEnabled = false) {
                    Column(Modifier.width(280.dp).verticalScroll(rememberScrollState())) {
                        PlaybackAudioSettingsPanel(settings) { settings = it(settings) }
                    }
                }
            }
        }
        compose.onNodeWithTag("replay-gain-OFF").assertIsSelected()
        compose.onNodeWithTag("replay-gain-ALBUM").performScrollTo().assertHeightIsAtLeast(48.dp)
            .performClick().assertIsSelected()
        compose.onNodeWithTag("equalizer-enabled").performScrollTo().performClick()
        compose.onNodeWithTag("equalizer-preset-night").performScrollTo().assertHeightIsAtLeast(48.dp)
            .performClick().assertIsSelected()
    }
}
