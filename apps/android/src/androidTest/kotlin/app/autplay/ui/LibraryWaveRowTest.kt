package app.autplay.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.recommendation.HomeWheelMix
import app.autplay.application.recommendation.NamedWaveMix
import app.autplay.localizedAppContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LibraryWaveRowTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val reading = NamedWaveMix.Reading.key

    @Test fun oneRecordingIsHiddenButTwoRemainVisibleDuringSharedListening() {
        val local = localizedAppContext(context, AppLanguage.Russian)
        val query = mutableStateOf("")
        val allowed = mutableStateOf(true)
        val mix = mutableStateOf(HomeWheelMix(reading, null, setOf("ref1", "ref2"), recordingCount = 1, durationMs = 3_600_000L))
        val played = mutableListOf<HomeWheelMix>()
        compose.setContent {
            CompositionLocalProvider(LocalContext provides local, LocalResources provides local.resources,
                LocalConfiguration provides local.resources.configuration) {
                AutPlayTheme {
                    WaveSearchResults(query.value, mapOf(reading to mix.value), allowed.value, PaddingValues()) {
                        played.add(it)
                    }
                }
            }
        }
        val row = compose.onNodeWithTag("wave-search-$reading")
        val empty = compose.onAllNodesWithText(local.getString(R.string.search_empty))
        val warning = compose.onNodeWithText(local.getString(R.string.home_wheel_unavailable))
        val lock = compose.onNodeWithText(local.getString(R.string.home_my_wave_locked))
        for (text in listOf("", "Quiet Reading", "Спокойно почитать")) {
            compose.runOnIdle { query.value = text }
            empty.assertCountEquals(1)
            row.assertDoesNotExist()
            warning.assertDoesNotExist()
        }
        compose.runOnIdle {
            mix.value = mix.value.copy(recordingCount = 2)
            allowed.value = false
        }
        empty.assertCountEquals(0)
        lock.assertIsDisplayed()
        row.assertIsNotEnabled().assert(!hasClickAction()).performTouchInput { click() }
        compose.runOnIdle {
            assertTrue(played.isEmpty())
            allowed.value = true
        }
        lock.assertDoesNotExist()
        row.assertIsEnabled().assertTextContains("Спокойно почитать")
        assertEquals(local.getString(R.string.action_play), row.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        compose.onAllNodes(hasClickAction()).assertCountEquals(1)
        row.performTouchInput { click(Offset(30.dp.toPx(), centerY)) }
        row.performTouchInput { click(Offset(width - 28.dp.toPx(), centerY)) }
        compose.runOnIdle { assertEquals(listOf(mix.value, mix.value), played) }
    }

    @Test fun compactRowsGrowWithTextAndLastItemClearsTheMiniPlayer() {
        val mixes = listOf(reading, "focus", "happy", "sleep", "running", "workout", "sad").associateWith {
            HomeWheelMix(it, null, setOf("a", "b"), durationMs = 3_600_000L)
        }
        val mode = mutableStateOf(0)
        val playerHeight = 72.dp
        compose.setContent {
            val language = if (mode.value == 1) AppLanguage.English else AppLanguage.Russian
            val local = remember(language) { localizedAppContext(context, language) }
            val theme = if (mode.value == 1) AutPlayThemeMode.Light else AutPlayThemeMode.Dark
            val density = Density(LocalDensity.current.density, if (mode.value == 0) 1f else 2f)
            CompositionLocalProvider(LocalContext provides local, LocalResources provides local.resources,
                LocalConfiguration provides local.resources.configuration, LocalDensity provides density) {
                AutPlayTheme(AutPlayAppearance(theme), interfaceAnimationsEnabled = mode.value != 1) {
                    CompositionLocalProvider(LocalSystemAnimationsEnabled provides (mode.value != 2)) {
                        Box(Modifier.size(320.dp, 304.dp)) {
                            WaveSearchResults("", mixes, true, PaddingValues(bottom = playerHeight)) {}
                        }
                    }
                }
            }
        }
        val list = compose.onNodeWithTag("wave-search-results")
        for ((i, title) in listOf("Спокойно почитать", "Quiet Reading", "Спокойно почитать").withIndex()) {
            compose.runOnIdle { mode.value = i }
            list.performScrollToIndex(0)
            val first = compose.onNodeWithTag("wave-search-$reading").assertIsDisplayed().assertTextContains(title)
            val height = first.getUnclippedBoundsInRoot().height
            assertTrue(height >= 48.dp)
            if (i == 0) assertTrue(height <= 64.dp)
            if (i == 2) assertTrue(height > 64.dp)
            list.performScrollToIndex(mixes.size - 1)
            val last = compose.onNodeWithTag("wave-search-sad").assertIsDisplayed().getUnclippedBoundsInRoot()
            val viewport = list.getUnclippedBoundsInRoot()
            assertTrue(last.top >= viewport.top && last.bottom <= viewport.bottom - playerHeight)
        }
    }
}
