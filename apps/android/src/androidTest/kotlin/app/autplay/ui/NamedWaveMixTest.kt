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
import org.junit.Rule
import org.junit.Test

class NamedWaveMixTest {
    @get:Rule val compose = createComposeRule()

    @Test fun pulseStartsTheNamedMixOnceWithAndWithoutMotion() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val mode = mutableStateOf(0)
        val played = mutableListOf<String>()
        val mixes = NamedWaveMix.available.keys.associateWith { HomeWheelMix(it, null, setOf("a", "b"), durationMs = 3_600_000L) }
        val roots = MueWheel.roots(12, HomeWheelSuggestions(mixes = mixes))
        compose.setContent {
            val language = if (mode.value == 1) AppLanguage.English else AppLanguage.Russian
            val local = androidx.compose.runtime.remember(language) { localizedAppContext(context, language) }
            val density = androidx.compose.ui.platform.LocalDensity.current
            CompositionLocalProvider(
                LocalContext provides local, LocalResources provides local.resources,
                androidx.compose.ui.platform.LocalConfiguration provides local.resources.configuration,
                androidx.compose.ui.platform.LocalDensity provides
                    androidx.compose.ui.unit.Density(density.density, if (mode.value == 2) 2f else 1f),
                LocalSystemAnimationsEnabled provides (mode.value != 2),
            ) {
                AutPlayTheme(interfaceAnimationsEnabled = mode.value != 1) {
                    HomeWaveWheel(roots, mixes, true, false) { played.add(it.genre) }
                }
            }
        }
        for ((i, title) in listOf("Спокойно почитать", "Get Your Groove On", "Спокойно почитать").withIndex()) {
            compose.runOnIdle { mode.value = i }
            val chip = compose.onNode(hasText(title) and hasClickAction())
            chip.assertIsDisplayed().performClick()
            chip.assertIsSelected()
            compose.runOnIdle { assertEquals(i + 1, played.size) }
        }
        assertEquals(listOf("mix_reading_one", "mix_groove_one", "mix_reading_one"), played)
    }

    @Test fun playlistRenameUpdatesPulseAndSearchWithoutDispatchingAnotherPlay() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val local = localizedAppContext(context, AppLanguage.Russian)
        val index = PlaylistThemes.Index(emptyMap())
        val title = mutableStateOf("Тренировка")
        val played = mutableListOf<String>()
        compose.setContent {
            val weights = index.weights(title.value)
            val mixes = index.direct(title.value).associateWith {
                HomeWheelMix(it, null, setOf("a", "b"), durationMs = 3_600_000L)
            }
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
        compose.onNodeWithTag("wave-search-workout").assertIsDisplayed()
        compose.onNodeWithTag("wave-search-running").assertDoesNotExist()
        capture("gym.png")
        compose.runOnIdle {
            assertEquals(listOf("workout"), played)
            title.value = "Перед сном"
        }
        compose.onNode(wheel and hasText("Перед сном")).assertIsSelected()
        compose.onNodeWithTag("wave-search-workout").assertDoesNotExist()
        capture("sleep.png")
        compose.onNodeWithTag("wave-search-sleep").performClick()
        compose.runOnIdle { assertEquals(listOf("workout", "sleep"), played) }
    }

    @Test fun playlistThemeSearchCanStartAnExtraCategoryInEitherLanguage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val language = mutableStateOf(AppLanguage.Russian)
        val mix = HomeWheelMix("sport", null, setOf("a", "b"), durationMs = 3_600_000L)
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

    @Test fun eitherLanguageFindsTheSameVersionedCardWithAtLeastThirtyMinutesOfMusic() {
        assertEquals(NamedWaveMix.entries.toSet(), NamedWaveMix.available.values.toSet())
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
        val mixes = mutableStateOf(listOf(groove, reading).associateWith {
            HomeWheelMix(it, null, setOf("a", "b"), durationMs = 1_800_000L)
        })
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
            mixes.value = mixes.value + (reading to mixes.value.getValue(reading).copy(durationMs = 1_799_999L))
        }
        compose.onNodeWithTag("wave-search-$reading").assertDoesNotExist()
        val english = localizedAppContext(context, AppLanguage.English)
        compose.onNodeWithText(english.getString(R.string.search_empty)).assertIsDisplayed()
        compose.onNodeWithText(english.getString(R.string.home_wheel_unavailable)).assertDoesNotExist()
        compose.runOnIdle { mixes.value = mixes.value - reading }
        compose.onNodeWithTag("wave-search-$reading").assertDoesNotExist()
        compose.onNodeWithText(english.getString(R.string.search_empty)).assertIsDisplayed()
        compose.runOnIdle {
            mixes.value = mixes.value + (reading to HomeWheelMix(reading, null, setOf("a", "c"), durationMs = 1_800_000L))
        }
        compose.onNodeWithText(english.getString(R.string.search_empty)).assertDoesNotExist()
        compose.onNodeWithTag("wave-search-$reading").performClick()
        compose.runOnIdle { assertEquals(listOf(groove, reading, reading), played) }
    }

    @Test fun aPairAndATripleCanLaunchWithoutAnyFirstRingCards() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val ru = localizedAppContext(context, AppLanguage.Russian)
        val en = localizedAppContext(context, AppLanguage.English)
        val pair = "mue:aggressive+genre:rock"
        val triple = "mue:aggressive+running+genre:rock"
        val mixes = listOf(pair, triple).associateWith { HomeWheelMix(it, null, setOf("a", "b"), durationMs = 1_800_000L) }
        assertTrue(MueWheel.roots(12, HomeWheelSuggestions(mixes = mixes)).isEmpty())
        val russian = mutableStateOf(true)
        val played = mutableListOf<HomeWheelMix>()
        compose.setContent {
            val local = if (russian.value) ru else en
            CompositionLocalProvider(LocalContext provides local, LocalResources provides local.resources,
                androidx.compose.ui.platform.LocalConfiguration provides local.resources.configuration) {
                AutPlayTheme {
                    WaveSearchResults(if (russian.value) "Heavy Rock" else "Рок на бегу",
                        mixes, true, PaddingValues()) { played.add(it) }
                }
            }
        }
        compose.onNode(hasTestTag("wave-search-$pair") and hasText("Тяжёлый рок")).performClick()
        compose.runOnIdle { russian.value = false }
        compose.onNode(hasTestTag("wave-search-$triple") and hasText("Rock on the Run")).performClick()
        compose.runOnIdle { assertEquals(listOf(mixes.getValue(pair), mixes.getValue(triple)), played) }
    }
}
