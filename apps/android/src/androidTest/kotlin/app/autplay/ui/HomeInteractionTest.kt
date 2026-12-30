package app.autplay.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.playback.presentation.PlaybackControlGate
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.ui.player.PlaybackMiniPlayer
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class HomeInteractionTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var next = 0
    private var previous = 0
    private var toggles = 0

    private fun render() {
        compose.setContent {
            var liked by remember { mutableStateOf(false) }
            var player by remember { mutableStateOf(PlaybackPresentationState(mediaId = "entry", title = "Current song", artist = "Current artist", isPlaying = true, controls = PlaybackControlGate.Allowed)) }
            AutPlayTheme {
                AutPlayAdaptiveShell(
                    selectedDestination = UiDestination.Home,
                    onDestinationSelected = {},
                    nowPlayingAvailable = true,
                    nowPlayingBar = {
                        PlaybackMiniPlayer(player, {}, { toggles++ }, {}, liked, true, { liked = !liked })
                    },
                ) { _, padding, _ ->
                    HomeProductScreen(
                        state = HomeScreenUiState(false, false, false,
                            listOf(HomeReleaseUiItem("release", "New album", "Artist", "2026-12")), emptyList(),
                            recentlyPlayed = (1..30).map { HomeTrackUiItem("$it", "Recent $it", "Artist") }),
                        contentPadding = padding,
                        playerState = player, currentTrackRefId = "track", currentTrackLiked = liked,
                        onTogglePlayPause = { toggles++ },
                        onLikeHeroTrack = { liked = !liked },
                        onPreviousTrack = { previous++; player = player.copy(mediaId = "entry", title = "Current song") },
                        onNextTrack = { next++; player = player.copy(mediaId = "next", title = "Next song") },
                        swipeTargets = HomeSwipeTargets(
                            HomeSwipeTarget("entry", "track", "Current song", "Current artist"),
                            HomeSwipeTarget("next", "next-track", "Next song", "Current artist"),
                        ),
                    )
                }
            }
        }
    }

    @Test fun populatedHomeContainsOnlyThePlayerWheelAndReleasesInOrder() {
        val tracks = (1..5).map { HomeTrackUiItem("track-$it", "Song $it", "Artist") }
        val opened = mutableListOf<String>()
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(
                    state = HomeScreenUiState(
                        false, false, false,
                        listOf(HomeReleaseUiItem("new", "New album", "Artist", null)),
                        listOf(HomeRecommendationUiItem("rec", "Joji", "Joji", "discover", true)),
                        recentlyPlayed = tracks.take(3), recentlyAdded = tracks, offlineReady = tracks,
                        wheelOrder = listOf("rock"), wheelMixes = mapOf(
                            "rock" to app.autplay.application.recommendation.HomeWheelMix("rock", null, setOf("a", "b"), durationMs = 3_600_000L)),
                        problems = listOf(HomeProblemUiItem("problem", "Check downloads")),
                    ),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(),
                    onOpenRelease = { opened.add(it) },
                )
            }
        }
        val list = compose.onNodeWithTag("home-product-list")
        val index = list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
        assertEquals(0, index("home:playback-hero"))
        assertEquals(1, index("home:contexts:"))
        assertEquals(2, index("home:new-releases"))
        for (key in listOf("home:recent-heading", "home:recommendations-heading", "home:recommendations-hint",
                "home:downloads-heading", "home:offline-open", "home-recent:track-1", "home-offline:track-5",
                "home-problem:problem", "rec")) {
            assertEquals(key, -1, index(key))
        }
        list.performScrollToNode(hasTestTag("home-wave-wheel"))
        list.performScrollToNode(hasTestTag("home-releases-section"))
        compose.onNodeWithTag("home-release:new").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("new"), opened) }
    }

    @Test fun horizontalSwipesSwitchDirectionAndVerticalScrollDoesNotSkip() {
        render()
        compose.onNodeWithTag("home-track-carousel").performTouchInput { swipeLeft() }
        compose.onNodeWithTag("home-track-carousel").performTouchInput { swipeRight() }
        compose.onNodeWithTag("home-product-list").performTouchInput { swipeUp() }
        compose.runOnIdle { assertEquals(1, next); assertEquals(1, previous) }
    }

    @Test fun topBarActionsStayInPlaceWhenHomeScrolls() {
        render()
        val settings = compose.onNodeWithContentDescription(context.getString(R.string.action_open_profile_settings))
        val together = compose.onNodeWithContentDescription(context.getString(R.string.nav_wave_rooms))
        val settingsBounds = settings.fetchSemanticsNode().boundsInRoot
        val togetherBounds = together.fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue(settingsBounds.bottom < togetherBounds.top)
        val hero = hasAnyAncestor(hasTestTag("home-playback-hero"))
        compose.onNode(hasContentDescription(context.getString(R.string.action_like)) and hero).performClick()
        compose.onNode(hasContentDescription(context.getString(R.string.action_liked)) and hero).performClick()
        compose.onNode(hasContentDescription(context.getString(R.string.action_pause)) and hero).performClick()
        compose.onNodeWithTag("home-product-list").performScrollToNode(hasTestTag("home-releases-section"))
        compose.onNodeWithTag("persistent-mini-player").assertDoesNotExist()
        assertEquals(settingsBounds, settings.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        assertEquals(togetherBounds, together.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { assertEquals(1, toggles) }
    }
}
