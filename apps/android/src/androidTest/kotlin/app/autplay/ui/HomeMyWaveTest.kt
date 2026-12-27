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
import androidx.compose.ui.test.swipeRight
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
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.playback.presentation.PlaybackControlGate
import app.autplay.playback.presentation.PlaybackPresentationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class HomeMyWaveTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun albumWaveTitleNamesTheAlbumWhileTheHeroFollowsTheCurrentRecording() {
        val album = app.autplay.application.recommendation.AlbumWave("Selected album", "Album artist")
        val session = PersonalWaveSession.start("GENERAL", album = album)
        val state = mutableStateOf(PlaybackPresentationState(
            mediaId = "song-1", title = "Song One", artist = "Track artist", isPlaying = true,
            controls = PlaybackControlGate.Allowed,
            context = ActiveQueueContext.Loaded("queue", "song-1", "USER", session.queueContext(null)),
        ))
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(HomeScreenUiState(false, false, false, emptyList(), emptyList()),
                    PaddingValues(), playerState = state.value, currentTrackRefId = state.value.mediaId)
            }
        }
        compose.onNodeWithText(context.getString(R.string.home_album_wave, "Selected album")).assertIsDisplayed()
        compose.onNodeWithText("Song One").assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.copy(
                mediaId = "song-2", title = "Song Two",
                context = ActiveQueueContext.Loaded("queue", "song-2", "USER", session.queueContext(null)),
            )
        }
        compose.onNodeWithText(context.getString(R.string.home_album_wave, "Selected album")).assertIsDisplayed()
        compose.onNodeWithText("Song Two").assertIsDisplayed()
    }

    @Test fun activeOnlinePlayerOffersAnExplicitTransfer() {
        var transfers = 0
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(HomeScreenUiState(false, false, false, emptyList(), emptyList()),
                    PaddingValues(), otherPlaybackDevice = "Tablet",
                    onTransferOnlinePlayback = { transfers++ })
            }
        }
        compose.onNodeWithText(context.getString(R.string.online_playback_named_device, "Tablet")).assertIsDisplayed()
        compose.onNodeWithTag("transfer-online-playback").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, transfers) }
    }

    @Test fun emptyLocalLibraryOffersImportBeforePlayback() {
        var imports = 0
        var starts = 0
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(
                    state = HomeScreenUiState(true, false, false, emptyList(), emptyList(), localLibraryEmpty = true),
                    contentPadding = PaddingValues(),
                    onAddLocal = { imports++ }, onStartMyWave = { starts++ },
                )
            }
        }
        compose.onNodeWithTag("home-add-first-track").assertIsDisplayed().performClick()
        compose.onNodeWithTag("home-my-wave").assertIsNotEnabled()
        compose.onNodeWithTag("home-track-title").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, imports); assertEquals(0, starts) }
    }

    @Test fun titleShowsProgressOnlyDuringPlaybackAndSeeksWithoutOpeningThePlayer() {
        val state = mutableStateOf(PlaybackPresentationState(mediaId = "paused-entry", positionMs = 12_000,
            durationMs = 80_000, isSeekable = true, seekEnabled = true, controls = PlaybackControlGate.Allowed))
        var targetMs = 0L
        var commits = 0
        var opens = 0
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(HomeScreenUiState(false, false, false, emptyList(), emptyList()),
                    PaddingValues(), playerState = state.value,
                    onSeek = { targetMs = it; commits++ }, onOpenPlayer = { opens++ })
            }
        }
        val slider = compose.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        slider.assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(isPlaying = true) }
        slider.performScrollTo().assertIsDisplayed().performTouchInput { swipeRight() }
        compose.runOnIdle { org.junit.Assert.assertTrue(targetMs > 60_000); assertEquals(1, commits) }
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(43_000f) }
        compose.runOnIdle {
            assertEquals(43_000L, targetMs)
            assertEquals(2, commits)
            assertEquals(0, opens)
            state.value = state.value.copy(isPlaying = false)
        }
        slider.assertDoesNotExist()
        compose.onNodeWithTag("home-track-carousel").assertDoesNotExist()
    }

    @Test fun delayedProgressCannotMoveToAnotherHomeTimeline() {
        val state = mutableStateOf(PlaybackPresentationState(
            mediaId = "entry-A", positionMs = 12_000, durationMs = 90_000, isPlaying = true,
            isSeekable = true, seekEnabled = true, controls = PlaybackControlGate.Allowed,
        ))
        val commits = mutableListOf<Pair<String?, Long>>()
        compose.setContent {
            AutPlayTheme {
                val displayed = state.value
                HomeProductScreen(HomeScreenUiState(false, false, false, emptyList(), emptyList()),
                    PaddingValues(), playerState = displayed,
                    onSeek = { commits.add(displayed.mediaId to it) })
            }
        }
        val slider = compose.onNodeWithTag("home-track-title").performScrollTo()
        val originalId = slider.fetchSemanticsNode().id
        lateinit var oldAction: (Float) -> Boolean
        slider.performSemanticsAction(SemanticsActions.SetProgress) { oldAction = it }
        compose.runOnIdle { state.value = state.value.copy(positionMs = 14_000) }
        assertEquals(originalId, slider.fetchSemanticsNode().id)
        compose.runOnIdle {
            assertTrue(oldAction(20_000f))
            state.value = state.value.copy(mediaId = "entry-B")
        }
        val secondId = slider.fetchSemanticsNode().id
        assertNotEquals(originalId, secondId)
        compose.runOnIdle { assertFalse(oldAction(43_000f)) }
        lateinit var secondAction: (Float) -> Boolean
        slider.performSemanticsAction(SemanticsActions.SetProgress) {
            secondAction = it
            assertFalse(it(Float.NaN))
            assertFalse(it(Float.POSITIVE_INFINITY))
            assertTrue(it(44_000f))
        }
        compose.runOnIdle { state.value = state.value.copy(durationMs = 88_000) }
        val resizedId = slider.fetchSemanticsNode().id
        assertNotEquals(secondId, resizedId)
        compose.runOnIdle { assertFalse(secondAction(45_000f)) }
        slider.performSemanticsAction(SemanticsActions.SetProgress) { secondAction = it }
        compose.runOnIdle { state.value = state.value.copy(seekEnabled = false) }
        assertNotEquals(resizedId, slider.fetchSemanticsNode().id)
        compose.runOnIdle {
            assertFalse(secondAction(46_000f))
            assertEquals(listOf("entry-A" to 20_000L, "entry-B" to 44_000L), commits)
        }
    }

    @Test fun placeholderMediaItemDoesNotShowAnUntitledTrackOrLikeAction() {
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(
                    HomeScreenUiState(false, false, false, emptyList(), emptyList()),
                    PaddingValues(),
                    currentTrackRefId = "pending-track",
                    playerState = PlaybackPresentationState(mediaId = "pending-entry"),
                )
            }
        }
        compose.onNodeWithTag("home-my-wave").assertIsDisplayed()
        compose.onNodeWithTag("home-track-title").assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.action_like)).assertDoesNotExist()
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
                    onStartMyWave = { waveStarts++ }, onContinueListening = { resumes++ },
                    onTogglePlayPause = { toggles++ },
                )
            }
        }
        compose.onNodeWithText("Saved track").assertIsDisplayed()
        compose.onNodeWithTag("home-track-carousel").assertDoesNotExist()
        compose.onNodeWithTag("home-my-wave").assertIsDisplayed().performClick()
        compose.onNodeWithTag("home-product-list").performScrollToNode(hasTestTag("home-start-new-wave"))
        compose.onNodeWithTag("home-start-new-wave").performClick()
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
        compose.onNode(hasText("Wave track") and hero).assertIsDisplayed()
        compose.onNodeWithTag("home-my-wave").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(2, waveStarts)
            assertEquals(1, resumes)
            assertEquals(1, toggles)
        }
    }

    @Test fun closeNamedWaveStartsGeneralWaveAndShowsTheCurrentPerformer() {
        val mix = PersonalWaveSession.start("GENERAL", genre = "rock")
        val general = PersonalWaveSession.start("GENERAL")
        val player = mutableStateOf(PlaybackPresentationState(
            mediaId = "entry", title = "Track", artist = "Performer", isPlaying = true,
            controls = PlaybackControlGate.Allowed,
            context = ActiveQueueContext.Loaded(mix.id.value, "entry", "USER", mix.queueContext(null)),
        ))
        var starts = 0
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(HomeScreenUiState(false, false, false, emptyList(), emptyList()),
                    PaddingValues(), playerState = player.value, onStartMyWave = {
                        starts++
                        player.value = player.value.copy(
                            context = ActiveQueueContext.Loaded(general.id.value, "entry", "USER", general.queueContext(null)),
                        )
                    })
            }
        }
        val hero = hasAnyAncestor(hasTestTag("home-playback-hero"))
        compose.onNode(hasText(context.getString(R.string.home_wheel_rock)) and hero).assertIsDisplayed()
        compose.onNodeWithText("Performer").assertIsDisplayed()
        compose.onNodeWithTag("home-close-wave").performClick()
        compose.onNodeWithText(context.getString(R.string.home_my_wave)).assertIsDisplayed()
        compose.onNodeWithTag("home-close-wave").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, starts) }
    }

    @Test fun selectedWheelDiscPlaysAndUnavailableDiscExplainsWhyItCannotPlay() {
        val order = mutableStateOf(listOf("rock", "focus", "sleep", "pop", "energy"))
        val rock = app.autplay.application.recommendation.HomeWheelMix("rock", "pack", setOf("a", "b"))
        val played = mutableListOf<app.autplay.application.recommendation.HomeWheelMix>()
        compose.setContent {
            AutPlayTheme { HomeWaveWheel(order.value, mapOf("rock" to rock), true, false) { played.add(it) } }
        }
        val label = context.getString(R.string.home_wheel_rock)
        compose.onNodeWithText(label).assertIsSelected()
        compose.onNodeWithText(label).performClick()
        compose.runOnIdle {
            assertEquals(listOf(rock), played)
            order.value = order.value.reversed()
        }
        val focus = context.getString(R.string.home_context_focus)
        compose.onNodeWithText(focus).performClick()
        compose.onNodeWithText(focus).assertIsSelected()
        compose.onNodeWithText(context.getString(R.string.home_wheel_unavailable)).assertIsDisplayed()
        compose.onNodeWithText(focus).performClick()
        compose.onNodeWithTag("home-wave-wheel").performTouchInput { swipeLeft() }
        compose.runOnIdle { assertEquals(1, played.size) }
    }

    @Test fun wheelExplainsOnlyTheCurrentMissingMixAndClearsTheMessageWhenItReturns() {
        val rock = app.autplay.application.recommendation.HomeWheelMix("rock", "pack", setOf("a", "b"))
        val mixes = mutableStateOf(mapOf("rock" to rock))
        val played = mutableListOf<app.autplay.application.recommendation.HomeWheelMix>()
        compose.setContent {
            AutPlayTheme {
                HomeWaveWheel(listOf("rock", "focus", "sleep"), mixes.value, true, false) { played.add(it) }
            }
        }
        val label = context.getString(R.string.home_wheel_rock)
        val unavailable = context.getString(R.string.home_wheel_unavailable)
        compose.onNodeWithText(label).assertIsSelected()
        compose.onNodeWithText(unavailable).assertDoesNotExist()
        compose.runOnIdle { mixes.value = emptyMap() }
        compose.onNodeWithText(unavailable).assertIsDisplayed()
        compose.onNodeWithText(label).performClick()
        compose.runOnIdle {
            assertTrue(played.isEmpty())
            mixes.value = mapOf("rock" to rock)
        }
        compose.onNodeWithText(unavailable).assertDoesNotExist()
        compose.onNodeWithText(label).performClick()
        compose.runOnIdle { assertEquals(listOf(rock), played) }
    }

    private fun render(allowed: Boolean, start: () -> Unit) {
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(
                    state = HomeScreenUiState(true, false, false, emptyList(), emptyList()),
                    contentPadding = PaddingValues(),
                    onStartMyWave = start, myWaveAllowed = allowed,
                )
            }
        }
    }
}
