package app.autplay.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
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
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.playback.ArtistPlayback
import app.autplay.application.recommendation.AlbumWave
import app.autplay.application.recommendation.HomeWheelMix
import app.autplay.application.recommendation.PlaylistThemes
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.playback.presentation.PlaybackControlGate
import app.autplay.playback.presentation.PlaybackControlLockReason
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

    @Test fun unfamiliarWheelItemWaitsForPlaybackAndOnlyTheHeadingClosesIt() {
        val session = PersonalWaveSession.start("GENERAL").copy(unfamiliarOnly = true)
        val queue = ActiveQueueContext.Loaded(session.id.value, "entry", "USER", session.queueContext(null))
        val player = mutableStateOf(PlaybackPresentationState())
        val pending = mutableStateOf(false)
        val local = mutableStateOf(true)
        val allowed = mutableStateOf(true)
        var starts = 0
        var returns = 0
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                AutPlayTheme(interfaceAnimationsEnabled = false) {
                    HomeProductScreen(
                        HomeScreenUiState(local.value, false, false, emptyList(), emptyList(), wheelOrder = emptyList()),
                        PaddingValues(), playerState = player.value, myWaveAllowed = allowed.value,
                        myWaveStarting = pending.value, unfamiliarWaveStarting = pending.value,
                        onStartUnfamiliarWave = { starts++; pending.value = true }, onStartMyWave = { returns++ },
                    )
                }
            }
        }
        val chip = compose.onNodeWithTag("home-unfamiliar-wave")
        chip.assertDoesNotExist()
        compose.runOnIdle { local.value = false; allowed.value = false }
        chip.performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { allowed.value = true }
        chip.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).assertIsNotSelected().performClick()
        chip.assertIsNotEnabled().assertIsNotSelected().performClick()
        compose.onNodeWithText(context.getString(R.string.home_unfamiliar_wave_loading)).assertExists()
        compose.runOnIdle {
            assertEquals(1, starts)
            pending.value = false
        }
        chip.assertIsEnabled().assertIsNotSelected().performClick()
        compose.runOnIdle {
            assertEquals(2, starts)
            pending.value = false
            player.value = PlaybackPresentationState(mediaId = "previous", title = "Paused",
                controls = PlaybackControlGate.Allowed, context = queue)
        }
        chip.assertIsNotEnabled().assertIsNotSelected()
        compose.runOnIdle { player.value = player.value.copy(mediaId = "entry") }
        chip.performScrollTo().assertIsSelected().assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(0, returns); assertEquals(2, starts) }
        val heading = hasAnyAncestor(hasTestTag("home-wave-heading"))
        compose.onNode(heading and hasText(context.getString(R.string.home_unfamiliar_wave)))
            .performScrollTo().assertIsDisplayed()
        compose.onNode(heading and hasTestTag("home-return-my-wave"))
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertEquals(1, returns) }
    }

    @Test fun unfamiliarStaysInTheWheelThroughRefinementsAndSwipesWhileATopicPlays() {
        val pair = "mue:aggressive+genre:rock"
        val triple = "mue:aggressive+running+genre:rock"
        val order = listOf("rock", "pop", "sleep")
        val mixes = (order + pair + triple).associateWith {
            HomeWheelMix(it, null, setOf("a", "b"), durationMs = 3_600_000L)
        }
        val played = mutableListOf<HomeWheelMix>()
        var starts = 0
        val player = mutableStateOf(PlaybackPresentationState())
        compose.setContent {
            AutPlayTheme(interfaceAnimationsEnabled = false) {
                HomeProductScreen(
                    HomeScreenUiState(false, false, false, emptyList(), emptyList(), wheelOrder = order,
                        wheelMixes = mixes, releaseStatus = HomeReleaseStatus.Empty),
                    PaddingValues(), playerState = player.value, onStartUnfamiliarWave = { starts++ },
                    onPlayWheelMix = { mix ->
                        played += mix
                        val wave = PersonalWaveSession.start("GENERAL", genre = mix.genre)
                        player.value = PlaybackPresentationState(mediaId = "entry", title = "Song",
                            isPlaying = true, controls = PlaybackControlGate.Allowed,
                            context = ActiveQueueContext.Loaded(wave.id.value, "entry", "USER", wave.queueContext(null)))
                    },
                )
            }
        }
        val inWheel = hasAnyAncestor(hasTestTag("home-wave-wheel"))
        val chip = compose.onNode(inWheel and hasTestTag("home-unfamiliar-wave"))
        val list = compose.onNodeWithTag("home-product-list")
        val russian = context.resources.configuration.locales[0].language == "ru"
        for (id in listOf("rock", pair, triple)) {
            list.performScrollToNode(hasTestTag("home-wave-wheel"))
            chip.assertIsDisplayed().assertIsEnabled().assertIsNotSelected()
            val label = if (id == "rock") context.getString(R.string.home_wheel_rock)
                else requireNotNull(PlaylistThemes.label(id, russian))
            compose.onNode(inWheel and hasText(label)).assertIsDisplayed().performClick()
        }
        compose.onNodeWithTag("home-return-my-wave").assertExists()
        compose.onNodeWithTag("home-wave-wheel").performTouchInput { swipeLeft() }
        chip.assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, starts)
            assertEquals(listOf("rock", pair, triple), played.map { it.genre })
            assertEquals(listOf("rock", pair), played.last().ancestors)
        }
        list.performScrollToNode(hasTestTag("home-releases-section"))
        compose.onNodeWithText(context.getString(R.string.home_release_feed_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.home_empty_releases)).assertIsDisplayed()
    }

    @Test fun pinnedChoiceKeepsItsOwnTouchTargetAtLargeFontSizes() {
        val order = listOf("rock", "pop", "sleep")
        val mixes = order.associateWith { HomeWheelMix(it, null, setOf("a", "b"), durationMs = 3_600_000L) }
        val large = mutableStateOf(false)
        val ru = app.autplay.localizedAppContext(context, AppLanguage.Russian)
        compose.setContent {
            CompositionLocalProvider(
                LocalResources provides ru.resources, LocalConfiguration provides ru.resources.configuration,
                LocalDensity provides Density(LocalDensity.current.density, if (large.value) 2f else 1f),
            ) {
                AutPlayTheme {
                    Surface {
                        HomeWaveWheel(order, mixes, true, false,
                            unfamiliar = UnfamiliarWaveChoice(false, false, true) {}) {}
                    }
                }
            }
        }
        for (scaled in listOf(false, true)) {
            compose.runOnIdle { large.value = scaled }
            val chip = compose.onNodeWithText(ru.getString(R.string.home_unfamiliar_wave))
            val rock = compose.onNodeWithText(ru.getString(R.string.home_wheel_rock))
            chip.assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
            assertTrue(chip.fetchSemanticsNode().boundsInRoot.right <= rock.assertIsSelected().fetchSemanticsNode().boundsInRoot.left)
            if (InstrumentationRegistry.getArguments().getString("mixCapture") == "true") {
                val bitmap = compose.onNodeWithTag("home-wave-wheel").captureToImage().asAndroidBitmap()
                context.openFileOutput("home-wheel-$scaled.png", 0).use {
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        }
    }

    @Test fun unfamiliarWaveDistinguishesEmptyResultsFromFailedRequests() {
        val error = mutableStateOf("UNFAMILIAR_WAVE_EMPTY")
        compose.setContent { AutPlayTheme { CommandErrorBanner(error.value) {} } }
        compose.onNodeWithText(context.getString(R.string.home_unfamiliar_wave_empty)).assertIsDisplayed()
        compose.runOnIdle { error.value = "UNFAMILIAR_WAVE_UNAVAILABLE" }
        compose.onNodeWithText(context.getString(R.string.home_unfamiliar_wave_unavailable)).assertIsDisplayed()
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

    @Test fun unavailablePlaylistTrackStillAllowsStartingMyWave() {
        var starts = 0
        val player = PlaybackPresentationState(
            mediaId = "entry", title = "Offline",
            controls = PlaybackControlGate.Locked(PlaybackControlLockReason.SOURCE_UNAVAILABLE),
            context = ActiveQueueContext.Loaded("playlist", "entry", "PLAYLIST"),
        )
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(HomeScreenUiState(false, false, false, emptyList(), emptyList()),
                    PaddingValues(), playerState = player, onStartMyWave = { starts++ })
            }
        }
        compose.onNodeWithTag("home-return-my-wave").assertDoesNotExist()
        compose.onNodeWithTag("home-my-wave").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, starts) }
    }

    @Test fun closeBesideTheTitleStartsGeneralWaveAndShowsTheCurrentPerformer() {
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
        compose.onNodeWithText(context.getString(R.string.home_my_wave)).assertDoesNotExist()
        val heading = hasAnyAncestor(hasTestTag("home-wave-heading"))
        val back = compose.onNode(heading and hasTestTag("home-return-my-wave"))
            .performScrollTo().assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        val title = compose.onNode(heading and hasText(context.getString(R.string.home_wheel_rock)))
            .fetchSemanticsNode().boundsInRoot
        val close = back.fetchSemanticsNode().boundsInRoot
        assertTrue(title.center.y in close.top..close.bottom && title.right <= close.left)
        compose.onNodeWithContentDescription(context.getString(R.string.home_return_my_wave)).performClick()
        compose.onNodeWithText(context.getString(R.string.home_my_wave)).assertIsDisplayed()
        compose.onNodeWithTag("home-return-my-wave").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, starts) }
    }

    @Test fun pausedSourcesKeepOneReturnWithoutAWheelAndRetryAfterFailure() {
        fun wave(genre: String, album: AlbumWave? = null): ActiveQueueContext.Loaded {
            val session = PersonalWaveSession.start("GENERAL", genre = genre, album = album)
            return ActiveQueueContext.Loaded(session.id.value, "track", "USER", session.queueContext(null))
        }
        val sources = listOf(
            wave("sleep") to context.getString(R.string.home_wheel_sleep),
            wave("mix_reading_one") to context.getString(R.string.home_wheel_reading),
            wave("rock", AlbumWave("Record", "Group")) to context.getString(R.string.home_album_wave, "Record"),
            ActiveQueueContext.Loaded("library", "track", "LIBRARY", ArtistPlayback("id", "Group", false).source()) to
                context.getString(R.string.artist_popular_playing, "Group"),
            ActiveQueueContext.Loaded("catalog", "track", "LIBRARY", ArtistPlayback("id", "Group", true).source()) to
                context.getString(R.string.artist_popular_playing, "Group"),
        )
        val player = mutableStateOf(PlaybackPresentationState(mediaId = "track", title = "Paused",
            context = sources.first().first, controls = PlaybackControlGate.Allowed))
        val pending = mutableStateOf(false)
        val allowed = mutableStateOf(true)
        var starts = 0
        compose.setContent {
            AutPlayTheme(interfaceAnimationsEnabled = false) {
                HomeProductScreen(HomeScreenUiState(false, false, false, emptyList(), emptyList(), wheelOrder = emptyList()),
                    PaddingValues(), playerState = player.value, myWaveAllowed = allowed.value,
                    myWaveStarting = pending.value, onStartMyWave = { starts++; pending.value = true })
            }
        }
        val back = compose.onNodeWithContentDescription(context.getString(R.string.home_return_my_wave))
        for ((i, source) in sources.withIndex()) {
            compose.runOnIdle { player.value = player.value.copy(context = source.first) }
            compose.onNodeWithText(source.second).performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("home-wave-wheel").assertDoesNotExist()
            compose.onNodeWithTag("home-my-wave").assertDoesNotExist()
            back.performScrollTo().assertIsEnabled().performClick()
            back.assertIsNotEnabled().performClick()
            compose.runOnIdle {
                assertEquals(i * 2 + 1, starts)
                pending.value = false
            }
            compose.onNodeWithText(source.second).assertExists()
            back.assertIsEnabled().performClick()
            compose.runOnIdle {
                assertEquals(i * 2 + 2, starts)
                pending.value = false
            }
        }
        compose.runOnIdle { allowed.value = false }
        back.assertIsNotEnabled()
        compose.runOnIdle {
            allowed.value = true
            player.value = player.value.copy(context = ActiveQueueContext.Loaded("new", "other", "USER"))
        }
        back.assertDoesNotExist()
        compose.onNodeWithTag("home-my-wave").assertDoesNotExist()
    }

    @Test fun selectedWheelDiscPlaysAndUnavailableDiscsStayHiddenAfterReordering() {
        val order = mutableStateOf(listOf("rock", "focus", "sleep", "pop", "energy"))
        val rock = app.autplay.application.recommendation.HomeWheelMix("rock", "pack", setOf("a", "b"), durationMs = 3_600_000L)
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
        compose.onNodeWithText(focus).assertDoesNotExist()
        compose.onNodeWithText(label).assertIsSelected()
        compose.onNodeWithText(context.getString(R.string.home_wheel_unavailable)).assertDoesNotExist()
        compose.onNodeWithTag("home-wave-wheel").performTouchInput { swipeLeft() }
        compose.runOnIdle { assertEquals(1, played.size) }
    }

    @Test fun wheelHidesTheLastMixBelowThirtyMinutesAndRestoresItSilently() {
        val rock = app.autplay.application.recommendation.HomeWheelMix("rock", "pack", setOf("a", "b"), durationMs = 1_800_000L)
        val mixes = mutableStateOf(mapOf("rock" to rock))
        val played = mutableListOf<app.autplay.application.recommendation.HomeWheelMix>()
        compose.setContent {
            AutPlayTheme {
                HomeWaveWheel(listOf("rock", "focus", "sleep"), mixes.value, true, false) { played.add(it) }
            }
        }
        val label = context.getString(R.string.home_wheel_rock)
        val unavailable = context.getString(R.string.home_wheel_unavailable)
        for (hidden in listOf(rock.copy(recordingCount = 1), rock.copy(durationMs = 1_799_999L))) {
            compose.onNodeWithText(label).assertIsSelected()
            compose.onNodeWithText(unavailable).assertDoesNotExist()
            compose.runOnIdle { mixes.value = mapOf("rock" to hidden) }
            compose.onNodeWithText(unavailable).assertDoesNotExist()
            compose.onNodeWithText(label).assertDoesNotExist()
            compose.onNodeWithTag("home-wave-wheel").assertDoesNotExist()
            compose.runOnIdle {
                assertTrue(played.isEmpty())
                mixes.value = mapOf("rock" to rock)
            }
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
