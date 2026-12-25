package app.autplay.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.recommendation.HomeWheelMix
import app.autplay.application.recommendation.HomeWheelSuggestions
import app.autplay.application.recommendation.MueWheel
import app.autplay.application.recommendation.PlaylistThemes
import app.autplay.application.recommendation.NamedWaveMix
import app.autplay.application.recommendation.WaveActivities
import app.autplay.localizedAppContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class NamedWaveMixTest {
    @get:Rule val compose = createComposeRule()

    @Test fun playlistRenameUpdatesPulseAndSearchWithoutDispatchingAnotherPlay() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val local = localizedAppContext(context, AppLanguage.Russian)
        val index = PlaylistThemes.Index(emptyMap())
        val title = mutableStateOf("Тренировка")
        val played = mutableListOf<String>()
        compose.setContent {
            val weights = index.weights(title.value)
            val mixes = weights.keys.associateWith { HomeWheelMix(it, null, setOf("a", "b")) }
            val roots = MueWheel.roots(18, HomeWheelSuggestions(weights, mixes))
            CompositionLocalProvider(LocalContext provides local, LocalResources provides local.resources,
                androidx.compose.ui.platform.LocalConfiguration provides local.resources.configuration) {
                AutPlayTheme {
                    Surface {
                        Column {
                            HomeWaveWheel(roots, mixes, true, false) { played.add(it.genre) }
                            WaveSearchResults(title.value, mixes, true, PaddingValues()) { played.add(it.genre) }
                        }
                    }
                }
            }
        }
        val wheel = hasAnyAncestor(hasTestTag("home-wave-wheel"))
        fun capture(file: String) {
            if (InstrumentationRegistry.getArguments().getString("mixCapture") != "true") return
            val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
            context.openFileOutput(file, 0).use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        compose.onNode(wheel and hasText("Тренировка")).assertIsSelected().performClick()
        compose.onNodeWithTag("wave-search-running").assertIsDisplayed()
        capture("gym.png")
        compose.runOnIdle {
            assertEquals(listOf("workout"), played)
            title.value = "Перед сном"
        }
        compose.onNode(wheel and hasText("Перед сном")).assertIsSelected()
        compose.onNodeWithTag("wave-search-running").assertDoesNotExist()
        capture("sleep.png")
        compose.onNodeWithTag("wave-search-sleep").performClick()
        compose.runOnIdle { assertEquals(listOf("workout", "sleep"), played) }
    }

    @Test fun playlistThemeSearchCanStartAnExtraCategoryInEitherLanguage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val language = mutableStateOf(AppLanguage.Russian)
        val mix = HomeWheelMix("sport", null, setOf("a", "b"))
        val played = mutableListOf<String>()
        compose.setContent {
            val local = androidx.compose.runtime.remember(language.value) { localizedAppContext(context, language.value) }
            CompositionLocalProvider(LocalContext provides local, LocalResources provides local.resources) {
                AutPlayTheme {
                    WaveSearchResults("спорт", mapOf("sport" to mix), true, PaddingValues()) { played.add(it.genre) }
                }
            }
        }
        val sport = hasTestTag("wave-search-sport")
        compose.onNode(sport and hasText("Спорт")).performClick()
        compose.runOnIdle { language.value = AppLanguage.English }
        compose.onNode(sport and hasText("Sport")).performClick()
        compose.runOnIdle { assertEquals(listOf("sport", "sport"), played) }
    }

    @Test fun eitherLanguageFindsTheSameVersionedCardAndUnavailableMixCannotStart() {
        assumeTrue(NamedWaveMix.available.isNotEmpty())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val index = namedWaveSearchIndex(context)
        val groove = "mix_groove_one"
        val reading = "mix_reading_one"
        for ((key, terms) in mapOf(
            groove to listOf("Круто покачаться", "Get Your Groove On", "потанцевать", "dance party"),
            reading to listOf("Спокойно почитать", "Quiet Reading", "для чтения", "read a book"),
        )) {
            for (term in terms) {
                assertTrue(key in WaveActivities.search(term.uppercase(), index))
                assertEquals(null, WaveActivities.fromTag(term))
            }
            val renamed = index + (key to listOf("Renamed"))
            assertEquals(listOf(key), WaveActivities.search("renamed", renamed))
        }
        val choices = listOf(groove, reading, "rock", "pop", "jazz")
        val mixes = mutableStateOf(listOf(groove, reading).associateWith { HomeWheelMix(it, null, setOf("a", "b")) })
        val language = mutableStateOf(AppLanguage.Russian)
        val query = mutableStateOf("")
        val played = mutableListOf<String>()
        compose.setContent {
            val local = androidx.compose.runtime.remember(language.value) { localizedAppContext(context, language.value) }
            CompositionLocalProvider(LocalContext provides local, LocalResources provides local.resources) {
                AutPlayTheme {
                    Surface {
                        Column {
                            HomeWaveWheel(choices, mixes.value, true, false) { played.add(it.genre) }
                            WaveSearchResults(query.value, mixes.value, true, PaddingValues()) { played.add(it.genre) }
                        }
                    }
                }
            }
        }
        val wheel = hasAnyAncestor(hasTestTag("home-wave-wheel"))
        val selected = compose.onNode(wheel and hasText("Круто покачаться"))
        selected.assertIsSelected().performClick()
        compose.onNodeWithTag("wave-search-$reading").assertIsDisplayed()
        if (InstrumentationRegistry.getArguments().getString("mixCapture") == "true") {
            val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
            context.openFileOutput("mixes.png", 0).use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        compose.runOnIdle {
            language.value = AppLanguage.English
            query.value = "для чтения"
        }
        compose.onNode(wheel and hasText("Get Your Groove On")).assertIsSelected()
        compose.onNode(hasTestTag("wave-search-$reading") and hasText("Quiet Reading")).performClick()
        compose.runOnIdle {
            assertEquals(listOf(groove, reading), played)
            mixes.value = mixes.value - reading
        }
        compose.onNodeWithTag("wave-search-$reading").assert(!hasClickAction())
        val english = localizedAppContext(context, AppLanguage.English)
        compose.onNodeWithText(english.getString(R.string.home_wheel_unavailable)).assertIsDisplayed()
    }
}
