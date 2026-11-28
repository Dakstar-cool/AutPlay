package app.autplay.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.playback.presentation.PlaybackControlGate
import app.autplay.playback.presentation.PlaybackPresentationState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class HomeMyWaveTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun emptyLocalLibraryOffersImportBeforePlayback() {
        var imports = 0
        var starts = 0
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(
                    state = HomeScreenUiState(true, false, false, emptyList(), emptyList(), localLibraryEmpty = true),
                    contentPadding = PaddingValues(),
                    onRecommendationVisible = {}, onLike = {}, onDislike = {},
                    onAddLocal = { imports++ }, onStartMyWave = { starts++ },
                )
            }
        }
        compose.onNodeWithTag("home-add-first-track").assertIsDisplayed().performClick()
        compose.onNodeWithTag("home-my-wave").assertIsNotEnabled()
        compose.onNodeWithTag("home-track-title").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, imports); assertEquals(0, starts) }
    }

    @Test fun pausedTimelineSeeksWithoutOpeningThePlayer() {
        val state = mutableStateOf(PlaybackPresentationState(mediaId = "paused-entry", positionMs = 12_000,
            durationMs = 80_000, isSeekable = true, seekEnabled = true, controls = PlaybackControlGate.Allowed))
        var targetMs = 0L
        var commits = 0
        var playerOpens = 0
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(HomeScreenUiState(false, false, false, emptyList(), emptyList()),
                    PaddingValues(), {}, {}, {}, playerState = state.value,
                    onSeek = { targetMs = it; commits++ }, onOpenPlayer = { playerOpens++ })
            }
        }
        val slider = compose.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        slider.performScrollTo().assertIsDisplayed().performTouchInput {
            swipe(start = percentOffset(.15f, .5f), end = percentOffset(.9f, .5f))
        }
        compose.runOnIdle {
            org.junit.Assert.assertTrue("Expected a seek near the end, got $targetMs", targetMs > 60_000)
            assertEquals(1, commits)
            assertEquals(0, playerOpens)
        }
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(43_000f) }
        compose.runOnIdle {
            assertEquals(43_000L, targetMs)
            assertEquals(2, commits)
            state.value = state.value.copy(seekEnabled = false)
        }
        slider.assertIsDisplayed().assertIsNotEnabled()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(50_000f) }
        compose.runOnIdle { assertEquals(2, commits) }
    }

    @Test fun randomActionCanBeRepeated() {
        var starts = 0
        render(true) { starts++ }
        compose.onNodeWithTag("home-my-wave").assertIsDisplayed().assertIsEnabled().performClick().performClick()
        compose.runOnIdle { assertEquals(2, starts) }
    }

    @Test fun groupAuthorityDisablesPersonalRandomPlayback() {
        var starts = 0
        render(false) { starts++ }
        compose.onNodeWithTag("home-product-list").performScrollToNode(hasTestTag("home-my-wave"))
        compose.onNodeWithTag("home-my-wave").assertIsNotEnabled().performClick()
        compose.onNodeWithTag("home-product-list").performScrollToNode(
            androidx.compose.ui.test.hasText(context.getString(R.string.home_my_wave_locked)),
        )
        compose.onNodeWithText(context.getString(R.string.home_my_wave_locked)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, starts) }
    }

    @Test fun waveStartsItsOwnQueueAndDisplayedTrackCanBeResumedSeparately() {
        var waveStarts = 0
        var resumes = 0
        var toggles = 0
        val player = mutableStateOf(PlaybackPresentationState())
        val saved = HomeContinueUiItem("saved", "Saved track", "Artist", "0:42")
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(
                    state = HomeScreenUiState(true, false, false, emptyList(), emptyList(), continueListening = saved),
                    contentPadding = PaddingValues(), playerState = player.value,
                    onRecommendationVisible = {}, onLike = {}, onDislike = {},
                    onStartMyWave = { waveStarts++ }, onContinueListening = { resumes++ },
                    onTogglePlayPause = { toggles++ },
                )
            }
        }
        compose.onNodeWithText("Artist — Saved track").assertIsDisplayed()
        compose.onNodeWithTag("home-track-carousel").assertDoesNotExist()
        compose.onNodeWithTag("home-my-wave").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.action_continue)).performClick()
        compose.runOnIdle {
            assertEquals(1, waveStarts)
            assertEquals(1, resumes)
            player.value = PlaybackPresentationState(
                mediaId = "wave-entry", title = "Wave track", artist = "Wave artist",
                controls = PlaybackControlGate.Allowed, isPlaying = true,
            )
        }
        val hero = hasAnyAncestor(hasTestTag("home-playback-hero"))
        compose.onNode(hasText("Wave track") and hero).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.action_pause)).performScrollTo().performClick()
        compose.runOnIdle { player.value = player.value.copy(isPlaying = false) }
        compose.onNodeWithContentDescription(context.getString(R.string.action_play)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("home-product-list").performScrollToNode(hasTestTag("home-my-wave"))
        compose.onNodeWithTag("home-my-wave").performClick()
        compose.runOnIdle {
            assertEquals(2, waveStarts)
            assertEquals(1, resumes)
            assertEquals(1, toggles)
        }
    }

    @Test fun wheelMixesCardsAndOnlyExplicitPlayStartsAMix() {
        val order = mutableStateOf(listOf("rock", "focus", "sleep", "pop", "energy"))
        val rock = app.autplay.application.recommendation.HomeWheelMix("rock", "pack", setOf("a", "b"))
        val played = mutableListOf<app.autplay.application.recommendation.HomeWheelMix>()
        compose.setContent {
            AutPlayTheme { HomeWaveWheel(order.value, mapOf("rock" to rock), true, false) { played.add(it) } }
        }
        val label = context.getString(R.string.home_wheel_rock)
        compose.onNodeWithText(label).assertIsSelected()
        compose.onNodeWithText(context.getString(R.string.home_wheel_play, label)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(rock), played)
            order.value = order.value.reversed()
        }
        val focus = context.getString(R.string.home_context_focus)
        compose.onNodeWithText(focus).performClick()
        compose.onNodeWithText(focus).assertIsSelected()
        compose.onNodeWithText(context.getString(R.string.home_wheel_preview)).assertDoesNotExist()
        compose.onNodeWithTag("home-wave-wheel").performTouchInput { swipeLeft() }
        compose.runOnIdle { assertEquals(1, played.size) }
    }

    private fun render(allowed: Boolean, start: () -> Unit) {
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(
                    state = HomeScreenUiState(true, false, false, emptyList(), emptyList()),
                    contentPadding = PaddingValues(),
                    onRecommendationVisible = {}, onLike = {}, onDislike = {},
                    onStartMyWave = start, myWaveAllowed = allowed,
                )
            }
        }
    }
}
