package app.autplay.ui.player

import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import app.autplay.ui.queue.QueueEditorUiEntry
import app.autplay.ui.queue.QueueEditorUiState
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.swipeDown
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AlbumRouteFocus
import app.autplay.PlayingAlbum
import app.autplay.R
import app.autplay.rememberOpenPlayingAlbum
import app.autplay.application.artist.ArtistId
import app.autplay.application.artist.ArtistKey
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.library.CoreAlbumTrackIdentity
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.domain.ServerProfileId
import app.autplay.playback.presentation.PlaybackControlGate
import app.autplay.playback.presentation.PlaybackControlLockReason
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.playback.presentation.PlaybackStatus
import app.autplay.playback.presentation.PlaybackSourcePresentation
import app.autplay.playback.presentation.RepeatModePresentation
import app.autplay.ui.AutPlayTheme
import app.autplay.ui.HomeSwipeTarget
import app.autplay.ui.HomeSwipeTargets
import app.autplay.ui.UiDestination
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import app.autplay.ui.rememberAutPlayNavigationState
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PlaybackPlayerSurfacesTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun timelineMovesItsThumbBelowTrackMetadata() {
        val position = androidx.compose.runtime.mutableLongStateOf(42_000L)
        val artists = listOf(fixtureArtist("Primary Artist"), fixtureArtist("Guest Artist"))
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(ordinaryState().copy(positionMs = position.longValue, artist = "Primary Artist, Guest Artist"),
                {}, {}, {}, {}, {}, {}, {}, {}, true, {}, artists = artists)
        } }
        val slider = composeRule.onNodeWithContentDescription(context.getString(R.string.player_seek_description))
        val title = composeRule.onNodeWithTag("player-track-title").getUnclippedBoundsInRoot()
        val artist = composeRule.onNodeWithTag("player-open-artist").getUnclippedBoundsInRoot()
        val avatar = composeRule.onNodeWithTag("player-artist-avatar").getUnclippedBoundsInRoot()
        val track = composeRule.onNodeWithTag("player-seek-track", useUnmergedTree = true)
        val thumb = composeRule.onNodeWithTag("player-seek-thumb", useUnmergedTree = true)
        val cover = composeRule.onNodeWithTag("player-cover").getUnclippedBoundsInRoot()
        assertEquals(16f, (avatar.top - cover.bottom).value, 1f)
        assertTrue(title.bottom <= artist.top)
        assertTrue(avatar.right < title.left)
        assertTrue(artist.bottom < track.getUnclippedBoundsInRoot().top)
        assertEquals(72f, avatar.width.value, 1f)
        for (fraction in listOf(.25f, .5f, .75f)) {
            composeRule.runOnIdle { position.longValue = (180_000 * fraction).toLong() }
            slider.performScrollTo()
            val rail = track.getUnclippedBoundsInRoot()
            val handle = thumb.getUnclippedBoundsInRoot()
            val center = handle.left + handle.width / 2
            assertEquals((rail.left + rail.width * fraction).value, center.value, 2f)
            assertEquals((rail.top + rail.height / 2).value, (handle.top + handle.height / 2).value, .01f)
            assertEquals(12f, handle.width.value, 1f)
            assertEquals(handle.width.value, handle.height.value, 1f)
        }
        if (InstrumentationRegistry.getArguments().getString("capturePlayer") == "true") {
            context.openFileOutput("verified-player.png", 0).use {
                composeRule.onRoot().captureToImage().asAndroidBitmap()
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }

    @Test fun localDragSurvivesPlaybackTicksAndCommitsOnlyOnRelease() {
        val state = androidx.compose.runtime.mutableStateOf(ordinaryState().copy(source = PlaybackSourcePresentation.Local))
        var begins = 0
        var cancellations = 0
        val commits = mutableListOf<Long>()
        composeRule.setContent { AutPlayTheme {
            val current = state.value
            PlaybackTimeline(
                state = current,
                onSeekBegin = { begins++ },
                onSeekCancel = { if (current.mediaId == "entry-1") cancellations++ },
            ) { commits.add(it) }
        } }
        val slider = composeRule.onNodeWithContentDescription(context.getString(R.string.player_seek_description))
        val rail = composeRule.onNodeWithTag("player-seek-track", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val start = rail.left - slider.fetchSemanticsNode().boundsInRoot.left
        fun x(fraction: Float) = start + rail.width * fraction
        slider.performTouchInput {
            down(Offset(x(.24f), centerY))
            moveTo(Offset(x(.60f), centerY))
        }
        composeRule.runOnIdle { state.value = state.value.copy(positionMs = 42_400L) }
        slider.performTouchInput {
            moveTo(Offset(x(.35f), centerY))
            moveTo(Offset(x(.85f), centerY))
        }
        composeRule.runOnIdle {
            assertEquals(1, begins)
            assertEquals(0, cancellations)
            assertTrue(commits.isEmpty())
        }
        slider.performTouchInput { up() }
        composeRule.runOnIdle { assertEquals(153_000.0, commits.single().toDouble(), 500.0) }
        slider.performTouchInput { swipe(Offset(x(.85f), centerY), Offset(x(.2f), centerY), 70L) }
        composeRule.runOnIdle {
            assertEquals(2, begins)
            assertEquals(2, commits.size)
            assertEquals(36_000.0, commits.last().toDouble(), 500.0)
        }
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(60_000f) }
        composeRule.runOnIdle {
            assertEquals(3, commits.size)
            assertEquals(60_000L, commits.last())
        }
    }

    @Test fun bufferingDoesNotMoveTheSeekBarOrCover() {
        val status = androidx.compose.runtime.mutableStateOf(PlaybackStatus.Ready)
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(ordinaryState().copy(playbackStatus = status.value, source = PlaybackSourcePresentation.Download),
                {}, {}, {}, {}, {}, {}, {}, {}, true, {})
        } }
        fun positions() = listOf("player-cover", "player-seek-track", "player-transport-controls").map {
            composeRule.onNodeWithTag(it, useUnmergedTree = true).getUnclippedBoundsInRoot()
        }
        val ready = positions()
        composeRule.runOnIdle { status.value = PlaybackStatus.Buffering }
        composeRule.onNodeWithText(context.getString(R.string.player_buffering)).assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        assertEquals(ready, positions())
        composeRule.runOnIdle { status.value = PlaybackStatus.Ready }
        assertEquals(ready, positions())
    }

    @Test fun downloadedTimelineKeepsTheCommittedTimeOnCancelledVerticalScrollWithoutMotion() {
        val state = androidx.compose.runtime.mutableStateOf(ordinaryState().copy(
            source = PlaybackSourcePresentation.Download, seekPreviewPositionMs = 95_000L,
            playbackStatus = PlaybackStatus.Buffering,
        ))
        var cancels = 0
        val commits = mutableListOf<Long>()
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                AutPlayTheme(interfaceAnimationsEnabled = false) {
                    Box(Modifier.width(280.dp)) {
                        PlaybackTimeline(state.value, onSeekCancel = { cancels++ }, buffering = true) { commits += it }
                    }
                }
            }
        }
        val slider = composeRule.onNodeWithContentDescription(context.getString(R.string.player_seek_description))
        val description = context.getString(R.string.player_progress_description, "1:35", "3:00")
        val time = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, description)
        slider.assert(time).performTouchInput {
            down(Offset(width * .2f, centerY))
            moveBy(Offset(0f, 64.dp.toPx()))
            up()
        }
        composeRule.runOnIdle {
            assertEquals(1, cancels)
            assertTrue(commits.isEmpty())
            state.value = state.value.copy(positionMs = 42_400L)
        }
        slider.assert(time)
        composeRule.onNodeWithText("1:35").assertIsDisplayed()
        composeRule.onNodeWithText("3:00").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.player_buffering)).assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(60_000f) }
        composeRule.runOnIdle { assertEquals(listOf(60_000L), commits) }
    }

    @Test fun cancelledDragReturnsToLivePositionWithoutSeeking() {
        interruptTimelineDrag(DragInterruption.Cancel)
    }

    @Test fun removingPlayerDuringDragClearsPreviewBeforeItReopens() {
        interruptTimelineDrag(DragInterruption.Close)
    }

    @Test fun changingTrackWithTheSameDurationDoesNotTransferTheDrag() {
        interruptTimelineDrag(DragInterruption.NewTrack)
    }

    private enum class DragInterruption { Cancel, Close, NewTrack }

    private fun interruptTimelineDrag(reason: DragInterruption) {
        val visible = androidx.compose.runtime.mutableStateOf(true)
        val state = androidx.compose.runtime.mutableStateOf(ordinaryState())
        var begins = 0
        var cancellations = 0
        val commits = mutableListOf<Long>()
        val cancelSeek = {
            cancellations++
            state.value = state.value.copy(seekPreviewPositionMs = null)
        }
        composeRule.setContent {
            AutPlayTheme {
                Box(Modifier.width(280.dp)) {
                    if (visible.value) {
                        PlaybackTimeline(
                            state = state.value,
                            onSeekBegin = {
                                begins++
                                state.value = state.value.copy(seekPreviewPositionMs = it)
                            },
                            onSeekUpdate = { state.value = state.value.copy(seekPreviewPositionMs = it) },
                            onSeekCancel = cancelSeek,
                            onSeekCommit = { commits.add(it) },
                        )
                    }
                }
            }
        }
        val slider = composeRule.onNodeWithContentDescription(context.getString(R.string.player_seek_description))
        slider.performTouchInput {
            down(Offset(width * .24f, centerY))
            moveTo(Offset(width * .56f, centerY))
            moveTo(Offset(width * .82f, centerY))
        }
        composeRule.runOnIdle {
            assertEquals(1, begins)
            assertTrue(requireNotNull(state.value.seekPreviewPositionMs) > 90_000L)
            state.value = state.value.copy(positionMs = 67_000L)
        }
        composeRule.runOnIdle {
            assertEquals(0, cancellations)
            assertTrue(commits.isEmpty())
            when (reason) {
                DragInterruption.Close -> visible.value = false
                DragInterruption.NewTrack -> state.value = state.value.copy(
                    mediaId = "entry-2",
                    context = ActiveQueueContext.Loaded("queue", "entry-2", "USER"),
                    seekPreviewPositionMs = null,
                )
                DragInterruption.Cancel -> Unit
            }
        }
        when (reason) {
            DragInterruption.Close -> {
                slider.assertDoesNotExist()
                composeRule.onRoot().performTouchInput { up() }
                composeRule.runOnIdle { visible.value = true }
            }
            DragInterruption.NewTrack -> slider.performTouchInput {
                moveTo(Offset(width * .36f, centerY))
                up()
            }
            DragInterruption.Cancel -> slider.performTouchInput { cancel() }
        }
        composeRule.onNodeWithText("1:07").assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(1, cancellations)
            assertTrue(state.value.seekPreviewPositionMs == null)
            assertTrue(commits.isEmpty())
        }
        slider.performTouchInput { click(center) }
        composeRule.runOnIdle {
            assertEquals(2, begins)
            assertEquals(1, cancellations)
            assertTrue(commits.single() in 85_000L..95_000L)
        }
    }

    @Test fun unknownDurationShowsAdvancingElapsedTimeUntilTheSeekRangeArrives() {
        val state = androidx.compose.runtime.mutableStateOf(ordinaryState().copy(
            durationMs = null, positionMs = 134_000L, isSeekable = false, seekEnabled = false,
        ))
        composeRule.setContent { AutPlayTheme { PlaybackTimeline(state.value) {} } }
        val slider = composeRule.onNodeWithContentDescription(context.getString(R.string.player_seek_description))
        val unknown = composeRule.onNodeWithText(context.getString(R.string.player_timeline_unknown))
        unknown.assertIsDisplayed()
        composeRule.onNodeWithText("2:14").assertIsDisplayed()
        slider.assertDoesNotExist()
        composeRule.runOnIdle { state.value = state.value.copy(positionMs = 137_000L) }
        composeRule.onNodeWithText("2:17").assertIsDisplayed()
        composeRule.runOnIdle { state.value = ordinaryState().copy(positionMs = 137_000L) }
        unknown.assertDoesNotExist()
        slider.assertIsEnabled()
        composeRule.onNodeWithText("2:17").assertIsDisplayed()
    }

    @Test fun timelineThumbAndRailShareAPixelCenterAtFractionalDensity() {
        composeRule.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalDensity provides Density(1.1f)) {
                    PlaybackTimeline(ordinaryState()) {}
                }
            }
        }
        val rail = composeRule.onNodeWithTag("player-seek-track", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val thumb = composeRule.onNodeWithTag("player-seek-thumb", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals((rail.top + rail.height / 2).value, (thumb.top + thumb.height / 2).value, .01f)
    }

    @Test fun miniPlayerOnlyCoverOpensAlbumAndOnlyStreamsShowBufferedProgress() {
        val calls = mutableListOf<String>()
        val source = androidx.compose.runtime.mutableStateOf(PlaybackSourcePresentation.Local)
        composeRule.setContent { AutPlayTheme {
            PlaybackMiniPlayer(ordinaryState().copy(source = source.value, bufferedPositionMs = 130_000L),
                { calls += "player" }, {}, {}, onOpenAlbum = { calls += "album" })
        } }
        // Sample before tapping. Surface's platform ripple also covers the progress bar
        // and runs independently of the Compose clock on Android.
        fun distinguishable(a: Int, b: Int) = listOf(0, 8, 16).any { shift ->
            kotlin.math.abs(((a shr shift) and 255) - ((b shr shift) and 255)) > 4
        }
        for (kind in PlaybackSourcePresentation.entries) {
            composeRule.runOnIdle { source.value = kind }
            val image = composeRule.onNodeWithTag("mini-player-progress", useUnmergedTree = true)
                .captureToImage().asAndroidBitmap()
            val played = image.getPixel(image.width / 10, image.height / 2)
            val middle = image.getPixel(image.width / 2, image.height / 2)
            val end = image.getPixel(image.width * 9 / 10, image.height / 2)
            val colors = "$kind: ${played.toUInt().toString(16)}, ${middle.toUInt().toString(16)}, ${end.toUInt().toString(16)}"
            assertTrue(colors, distinguishable(played, middle))
            assertEquals(colors, kind == PlaybackSourcePresentation.Vault, distinguishable(middle, end))
        }
        composeRule.onNodeWithText("Fixture artist", useUnmergedTree = true).performTouchInput { click() }
        composeRule.onNodeWithText("Fixture track", useUnmergedTree = true).performTouchInput { click() }
        composeRule.onNodeWithTag("mini-player-open-album").assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp).performTouchInput { click() }
        composeRule.runOnIdle { assertEquals(listOf("player", "player", "album"), calls) }
    }

    @Test fun albumLookupIsBoundToTheCurrentLibraryCardAndDoesNotBlockTheNextOne() {
        val detail = androidx.compose.runtime.mutableStateOf(DetailTarget(DetailKind.Artist, "first"))
        val focus = AlbumRouteFocus()
        val delayed = CompletableDeferred<PlayingAlbum?>()
        val album = PlayingAlbum("release", CoreAlbumTrackIdentity("track"))
        val opened = mutableListOf<DetailTarget>()
        var attempts = 0
        var unavailable = 0
        composeRule.setContent { AutPlayTheme(interfaceAnimationsEnabled = false) {
            val player = ordinaryState()
            val action = rememberOpenPlayingAlbum(
                rememberAutPlayNavigationState(UiDestination.Library), player, "owner", focus,
                selectedDetail = { detail.value },
                findAlbum = { if (++attempts == 1) delayed.await() else album },
                openDetail = { opened += it },
                reportUnavailable = { unavailable++ },
            )
            PlaybackMiniPlayer(player, {}, {}, {}, onOpenAlbum = action)
        } }
        val cover = composeRule.onNodeWithContentDescription(context.getString(R.string.player_open_track_album))
        cover.performClick()
        cover.performClick()
        composeRule.runOnIdle {
            assertEquals(1, attempts)
            detail.value = DetailTarget(DetailKind.Artist, "second")
        }
        cover.performClick()
        composeRule.runOnIdle {
            assertEquals(2, attempts)
            delayed.complete(PlayingAlbum("stale", CoreAlbumTrackIdentity("old-track")))
        }
        composeRule.runOnIdle {
            assertEquals(listOf(DetailTarget(DetailKind.Release, "release")), opened)
            assertEquals(album.track, focus.trackFor("release"))
            assertEquals(0, unavailable)
        }
    }

    @Test fun miniPlayerRespectsSystemMotionForAnOverflowingTitle() {
        val title = "A long track title that does not fit beside the mini-player controls"
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            AutPlayTheme {
                Box(Modifier.width(280.dp)) {
                    PlaybackMiniPlayer(ordinaryState().copy(title = title), {}, {}, {})
                }
            }
        }
        val label = composeRule.onNodeWithText(title, useUnmergedTree = true)
        composeRule.mainClock.advanceTimeBy(96)
        val atStart = label.captureToImage().asAndroidBitmap()
        composeRule.mainClock.advanceTimeBy(800)
        val moved = !atStart.sameAs(label.captureToImage().asAndroidBitmap())
        assertEquals("Overflowing title motion", android.animation.ValueAnimator.areAnimatorsEnabled(), moved)
        label.assertIsDisplayed()
    }

    @Test fun artistAvatarOpensOneArtistDirectlyAndOffersPortraitsForSeveral() {
        val primary = fixtureArtist("Primary Artist")
        val guest = fixtureArtist("Guest Artist")
        val artists = androidx.compose.runtime.mutableStateOf(listOf(primary))
        var opened: String? = null
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(ordinaryState(), {}, {}, {}, {}, {}, {}, {}, {}, true, {},
                artists = artists.value, onOpenArtist = { opened = it })
        } }
        val avatar = composeRule.onNodeWithTag("player-artist-avatar")
        avatar.performClick()
        composeRule.runOnIdle {
            assertEquals(primary.key.artistId.value, opened)
            artists.value = listOf(primary, guest)
        }
        val front = composeRule.onNodeWithTag("player-primary-avatar", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val back = composeRule.onNodeWithTag("player-secondary-avatar", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals((front.width / 2).value, (back.left - front.left).value, 1f)
        avatar.performClick()
        composeRule.onNodeWithTag("player-artist-picker").assertIsDisplayed()
        val guestId = guest.key.artistId.value
        composeRule.onNodeWithTag("player-artist-avatar-$guestId", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("player-artist-$guestId").performClick()
        composeRule.runOnIdle { assertEquals(guestId, opened) }
    }

    @Test fun artistAvatarUsesTheCataloguePortraitCachedForTheArtistPage() {
        val artist = fixtureArtist("Ocean Jet")
        val profile = artist.key.profileId
        val user = app.autplay.domain.UserId(java.util.UUID.randomUUID().toString())
        val settings = app.autplay.data.settings.NonSecretSettings(
            activeServerProfileId = profile,
            activeUserId = user,
            deviceId = app.autplay.domain.DeviceId(java.util.UUID.randomUUID().toString()),
        )
        val mbid = java.util.UUID.randomUUID().toString()
        val cacheKey = "ranking-v2:${user.value}:${artist.key.artistId.value}"
        val dao = app.autplay.AutPlayRuntime.database(context).catalogProjectionDao()
        val file = java.io.File(context.cacheDir, "catalog-art/artist-$mbid")
        file.parentFile?.mkdirs()
        val color = android.graphics.Color.rgb(12, 161, 96)
        val bitmap = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        kotlinx.coroutines.runBlocking {
            dao.putCatalogPage(app.autplay.data.local.entity.CatalogPage(
                profile.value, cacheKey, """{"artist_mbid":"$mbid"}""", System.currentTimeMillis(),
            ))
        }
        try {
            composeRule.setContent {
                AutPlayTheme(artworkSettings = settings) {
                    NowPlayingScreen(ordinaryState().copy(artist = artist.name),
                        {}, {}, {}, {}, {}, {}, {}, {}, true, {}, artists = listOf(artist))
                }
            }
            val avatar = composeRule.onNodeWithTag("player-primary-avatar", useUnmergedTree = true)
            composeRule.waitUntil(timeoutMillis = 5_000) {
                val rendered = avatar.captureToImage().asAndroidBitmap()
                rendered.getPixel(rendered.width / 2, rendered.height / 2) == color
            }
        } finally {
            kotlinx.coroutines.runBlocking { dao.deleteCatalogPage(profile.value, cacheKey) }
            file.delete()
        }
    }

    @Test fun missingAudioKeepsNavigationAndShowsDirectDownloadWithoutATimeline() {
        val calls = mutableListOf<String>()
        val recovery = androidx.compose.runtime.mutableStateOf<String?>(null)
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(
                ordinaryState().copy(audioMissing = true, durationMs = null, isSeekable = false, seekEnabled = false,
                    previousMediaId = "before", nextMediaId = "after",
                    controls = PlaybackControlGate.Locked(PlaybackControlLockReason.SOURCE_UNAVAILABLE)),
                {}, {}, {}, {}, {}, {}, {}, {}, true, {},
                onPrevious = { calls += "previous" }, onNext = { calls += "next" },
                onRecoverAudio = { calls += "download" },
                downloadState = recovery.value,
            )
        } }
        composeRule.onNodeWithText(context.getString(R.string.player_timeline_unknown)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.player_audio_missing)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_play)).assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_previous)).assertIsEnabled().performClick()
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_next)).assertIsEnabled().performClick()
        composeRule.onNodeWithTag("player-recover-audio").performClick()
        for ((state, label) in listOf(
            "QUEUED" to R.string.download_state_queued,
            "DOWNLOADING" to R.string.download_state_downloading,
            "PAUSED" to R.string.download_state_paused,
        )) {
            composeRule.runOnIdle { recovery.value = state }
            composeRule.onNodeWithText(context.getString(label)).assertIsNotEnabled()
        }
        composeRule.runOnIdle { assertEquals(listOf("previous", "next", "download"), calls) }
    }

    @Test fun restoringQueueShowsPreparationBeforeCurrentItemArrives() {
        val state = androidx.compose.runtime.mutableStateOf(ordinaryState().copy(mediaId = null,
            connection = app.autplay.playback.presentation.PlaybackConnectionState.Connected))
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(state.value, {}, {}, {}, {}, {}, {}, {}, {}, true, {})
        } }
        composeRule.onNodeWithText(context.getString(R.string.player_preparing)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.state_playback_unavailable_title)).assertDoesNotExist()
        composeRule.runOnIdle { state.value = state.value.copy(context = ActiveQueueContext.Absent) }
        composeRule.onNodeWithText(context.getString(R.string.player_nothing_playing)).assertIsDisplayed()
    }

    @Test fun miniPlayerDownwardSwipeDismissesWithoutOpeningOrTogglingPlayback() {
        var dismissCalls = 0
        var openCalls = 0
        var toggleCalls = 0
        composeRule.setContent { AutPlayTheme {
            PlaybackMiniPlayer(ordinaryState().copy(
                playbackStatus = PlaybackStatus.Buffering,
                source = PlaybackSourcePresentation.Unknown,
                controls = PlaybackControlGate.Locked(PlaybackControlLockReason.SOURCE_UNAVAILABLE),
                dismissEnabled = true,
            ), { openCalls++ }, { toggleCalls++ }, {},
                onDismiss = { dismissCalls++ })
        } }
        val dragDistance = 100f * context.resources.displayMetrics.density
        composeRule.onNodeWithTag("persistent-mini-player").performTouchInput {
            swipeDown(startY = centerY, endY = centerY + dragDistance, durationMillis = 300L)
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(1, dismissCalls)
            assertEquals(0, openCalls)
            assertEquals(0, toggleCalls)
        }
    }

    @Test fun miniPlayerSlidesWithTheFingerAndCommitsOnlyAvailablePlaylistNeighbors() {
        org.junit.Assume.assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        val index = androidx.compose.runtime.mutableIntStateOf(0)
        val calls = mutableListOf<String>()
        val entries = listOf("First", "Last")
        fun neighbor(i: Int) = entries.getOrNull(i)?.let { HomeSwipeTarget(it, it, it, "Artist", it) }
        composeRule.setContent { AutPlayTheme {
            val current = index.intValue
            val previous = neighbor(current - 1)
            val next = neighbor(current + 1)
            Box(Modifier.width(320.dp)) {
                PlaybackMiniPlayer(
                    ordinaryState().copy(
                        mediaId = entries[current], title = entries[current],
                        context = ActiveQueueContext.Loaded("queue", entries[current], "PLAYLIST"),
                        previousMediaId = previous?.key, nextMediaId = next?.key,
                    ),
                    { calls += "open" }, { calls += "toggle" }, {},
                    swipeTargets = HomeSwipeTargets(previous, next),
                    onPrevious = { calls += "previous"; index.intValue = 0 },
                    onNext = { calls += "next"; index.intValue = 1 },
                )
            }
        } }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        val mini = composeRule.onNodeWithTag("persistent-mini-player")
        val track = composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true)
        val like = composeRule.onNodeWithTag("mini-player-like", useUnmergedTree = true)
        fun trackLeft() = track.getUnclippedBoundsInRoot().left.value
        val origin = trackLeft()
        val likeLeft = like.getUnclippedBoundsInRoot().left
        fun drag(dp: Int, available: Boolean, cancelGesture: Boolean = false) {
            val count = calls.size
            mini.performTouchInput {
                down(center)
                moveBy(Offset(dp.dp.toPx(), 0f), delayMillis = 100L)
            }
            composeRule.mainClock.advanceTimeBy(32)
            val travel = trackLeft() - origin
            if (available) assertEquals(dp.toFloat(), travel, 1f)
            else assertTrue(kotlin.math.abs(travel) < 20f)
            assertEquals(likeLeft, like.getUnclippedBoundsInRoot().left)
            assertEquals(count, calls.size)
            mini.performTouchInput { if (cancelGesture) cancel() else up() }
            if (available && !cancelGesture && kotlin.math.abs(dp) == 100) {
                assertEquals("Command must not wait for a frame", count + 1, calls.size)
            }
            composeRule.mainClock.advanceTimeBy(480)
            assertEquals(origin, trackLeft(), 1f)
        }
        drag(100, available = false)
        drag(-28, available = true)
        drag(-100, available = true, cancelGesture = true)
        assertTrue(calls.isEmpty())
        drag(-100, available = true)
        drag(-100, available = false)
        assertEquals(listOf("next"), calls)
        drag(100, available = true)
        assertEquals(listOf("next", "previous"), calls)
    }

    @Test fun miniPlayerReducedMotionSkipsOnceWithoutSliding() {
        var next = 0
        composeRule.setContent { AutPlayTheme {
            CompositionLocalProvider(app.autplay.ui.LocalInterfaceAnimationsEnabled provides false) {
                PlaybackMiniPlayer(ordinaryState().copy(nextMediaId = "next"), {}, {}, {},
                    onNext = { next++ },
                    swipeTargets = HomeSwipeTargets(next = HomeSwipeTarget("next", "next", "Next", "Artist")),
                )
            }
        } }
        val mini = composeRule.onNodeWithTag("persistent-mini-player")
        val track = composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true)
        val original = track.getUnclippedBoundsInRoot()
        mini.performTouchInput {
            down(center)
            moveBy(Offset(-100.dp.toPx(), 0f), delayMillis = 100L)
        }
        assertEquals(original, track.getUnclippedBoundsInRoot())
        assertEquals(0, next)
        mini.performTouchInput { up() }
        composeRule.runOnIdle { assertEquals(1, next) }
    }

    @Test fun miniPlayerClaimsHorizontalDragsOverButtonsAndKeepsShortDragsFromSkipping() {
        val calls = mutableListOf<String>()
        val state = androidx.compose.runtime.mutableStateOf(ordinaryState().copy(previousMediaId = "before", nextMediaId = "after"))
        composeRule.setContent { AutPlayTheme {
            PlaybackMiniPlayer(state.value, { calls += "open" }, { calls += "toggle" }, {},
                likeEnabled = true, onLike = { calls += "like" }, onDismiss = { calls += "dismiss" },
                onPrevious = { calls += "previous" }, onNext = { calls += "next" },
                swipeTargets = HomeSwipeTargets(
                    previous = HomeSwipeTarget("library-previous", "library-previous", "Previous", "Artist"),
                    next = HomeSwipeTarget("library-next", "library-next", "Next", "Artist"),
                ),
            )
        } }
        val mini = composeRule.onNodeWithTag("persistent-mini-player")
        val like = composeRule.onNodeWithTag("mini-player-like")
        like.performTouchInput { swipeLeft(startX = centerX, endX = centerX - 100.dp.toPx()) }
        mini.performTouchInput { swipeRight() }
        mini.performTouchInput { swipeLeft(startX = centerX, endX = centerX - 32.dp.toPx()) }
        mini.performTouchInput {
            down(center)
            moveTo(center.copy(x = centerX - 100.dp.toPx()))
            cancel()
        }
        like.performTouchInput { click() }
        composeRule.runOnIdle { assertEquals(listOf("next", "previous", "like"), calls) }

        composeRule.runOnIdle { state.value = state.value.copy(nextMediaId = null, previousMediaId = state.value.mediaId) }
        mini.performTouchInput { swipeLeft() }
        mini.performTouchInput { swipeRight() }
        composeRule.runOnIdle { state.value = state.value.copy(nextMediaId = "after", previousMediaId = "before",
            controls = PlaybackControlGate.Locked(PlaybackControlLockReason.WAVE_QUEUE)) }
        mini.performTouchInput { swipeLeft() }
        mini.performTouchInput { swipeRight() }
        mini.performTouchInput { click(center.copy(x = width * .25f)) }
        composeRule.runOnIdle { assertEquals(listOf("next", "previous", "like", "open"), calls) }

        composeRule.runOnIdle {
            state.value = ordinaryState().copy(nextMediaId = null, previousMediaId = null)
        }
        mini.performTouchInput { swipeLeft() }
        mini.performTouchInput { swipeRight() }
        composeRule.runOnIdle { assertEquals(listOf("next", "previous", "like", "open", "next", "previous"), calls) }
    }

    @Test fun fullPlayerUsesActualNeighboursEvenAtLinearQueueBoundary() {
        val state = androidx.compose.runtime.mutableStateOf(ordinaryState().copy(previousMediaId = "last", nextMediaId = "first"))
        var previousCalls = 0
        var nextCalls = 0
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(state.value, {}, {}, {}, {}, {}, {}, {}, {}, true, {},
                onPrevious = { previousCalls++ }, onNext = { nextCalls++ },
                queueState = app.autplay.ui.queue.QueueEditorUiState(canPrevious = false, canNext = false))
        } }
        val previous = composeRule.onNodeWithContentDescription(context.getString(R.string.action_previous))
        val next = composeRule.onNodeWithContentDescription(context.getString(R.string.action_next))
        previous.assertIsDisplayed().assertIsEnabled().performClick()
        next.assertIsEnabled().performClick()
        assertEquals(1, previousCalls)
        assertEquals(1, nextCalls)
        composeRule.runOnIdle { state.value = state.value.copy(previousMediaId = null, nextMediaId = null) }
        previous.assertIsNotEnabled()
        next.assertIsNotEnabled()
    }

    @Test fun fullPlayerSwipesToLibraryNeighbourWhenTheQueueHasNoNextEntry() {
        var nextCalls = 0
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(
                state = ordinaryState().copy(previousMediaId = null, nextMediaId = null),
                onTogglePlayPause = {}, onToggleShuffle = {}, onCycleRepeat = {},
                onSeekBegin = {}, onSeekUpdate = {}, onSeekCommit = {},
                onLike = {}, onDislike = {}, feedbackEnabled = true,
                onObservingChanged = {}, onNext = { nextCalls++ },
                swipeTargets = HomeSwipeTargets(
                    next = HomeSwipeTarget("next-library", "next-library", "Next song", "Artist"),
                ),
            )
        } }

        composeRule.onNodeWithContentDescription(context.getString(R.string.action_next)).assertIsEnabled()
        composeRule.onNodeWithTag("player-cover").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        assertEquals(1, nextCalls)
    }

    @Test
    fun fullPlayerCoverSwipesInBothDirectionsWithoutCollapsing() {
        val state = androidx.compose.runtime.mutableStateOf(ordinaryState())
        var previousCalls = 0
        var nextCalls = 0
        var collapseCalls = 0
        composeRule.setContent { AutPlayTheme {
            CompositionLocalProvider(LocalPlayerCollapse provides { collapseCalls++ }) {
                NowPlayingScreen(
                    state = state.value,
                    onTogglePlayPause = {}, onToggleShuffle = {}, onCycleRepeat = {},
                    onSeekBegin = {}, onSeekUpdate = {}, onSeekCommit = {},
                    onLike = {}, onDislike = {}, feedbackEnabled = true, onObservingChanged = {},
                    onPrevious = { previousCalls++; state.value = state.value.copy(mediaId = "previous-entry") },
                    onNext = { nextCalls++; state.value = state.value.copy(mediaId = "next-entry") },
                    swipeTargets = HomeSwipeTargets(
                        previous = HomeSwipeTarget("previous", "previous", "Previous song", "Artist"),
                        next = HomeSwipeTarget("next", "next", "Next song", "Artist"),
                    ),
                )
            }
        } }
        composeRule.onNodeWithTag("player-cover").performTouchInput { swipeLeft() }
        composeRule.runOnIdle { assertEquals(1, nextCalls) }
        composeRule.onNodeWithTag("player-cover").performTouchInput { swipeRight() }
        composeRule.runOnIdle {
            assertEquals(1, previousCalls)
            assertEquals(0, collapseCalls)
        }
    }

    @Test
    fun fullPlayerSwipesFromTrackInfoAndTransportWhileTimelineSeeks() {
        val state = androidx.compose.runtime.mutableStateOf(ordinaryState())
        val calls = mutableListOf<String>()
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(
                state = state.value,
                onTogglePlayPause = { calls += "toggle" }, onToggleShuffle = {}, onCycleRepeat = {},
                onSeekBegin = {}, onSeekUpdate = {}, onSeekCommit = { calls += "seek" },
                onLike = {}, onDislike = {}, feedbackEnabled = true, onObservingChanged = {},
                onPrevious = { calls += "previous"; state.value = state.value.copy(mediaId = "previous-entry") },
                onNext = { calls += "next"; state.value = state.value.copy(mediaId = "next-entry") },
                swipeTargets = HomeSwipeTargets(
                    previous = HomeSwipeTarget("previous", "previous", "Previous song", "Artist"),
                    next = HomeSwipeTarget("next", "next", "Next song", "Artist"),
                ),
                onOpenFallbackArtist = { calls += "artist" },
            )
        } }

        val title = composeRule.onNodeWithTag("player-track-title").getUnclippedBoundsInRoot()
        val panel = composeRule.onNodeWithTag("now-playing-panel")
        val panelBounds = panel.getUnclippedBoundsInRoot()
        panel.performTouchInput {
            val titleY = (title.top + title.height / 2 - panelBounds.top).toPx()
            swipe(Offset((title.right - panelBounds.left - 4.dp).toPx(), titleY), Offset(width * .05f, titleY))
        }
        composeRule.runOnIdle { assertEquals(listOf("next"), calls) }
        composeRule.onNodeWithTag("player-transport-controls").performTouchInput { swipeRight(startX = centerX) }
        composeRule.runOnIdle { assertEquals(listOf("next", "previous"), calls) }
        composeRule.onNodeWithTag("player-seek-track", useUnmergedTree = true)
            .performTouchInput { swipeLeft() }
        composeRule.onNodeWithTag("player-open-artist").performTouchInput { click() }
        composeRule.runOnIdle { assertEquals(listOf("next", "previous", "seek", "artist"), calls) }
    }

    @Test
    fun lockedPlayerCoverCannotChangeTracks() {
        var transportCalls = 0
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(
                state = ordinaryState().copy(controls = PlaybackControlGate.Locked(PlaybackControlLockReason.WAVE_QUEUE)),
                onTogglePlayPause = {}, onToggleShuffle = {}, onCycleRepeat = {},
                onSeekBegin = {}, onSeekUpdate = {}, onSeekCommit = {},
                onLike = {}, onDislike = {}, feedbackEnabled = false, onObservingChanged = {},
                onPrevious = { transportCalls++ }, onNext = { transportCalls++ },
                swipeTargets = HomeSwipeTargets(
                    previous = HomeSwipeTarget("previous", "previous", "Previous song", "Artist"),
                    next = HomeSwipeTarget("next", "next", "Next song", "Artist"),
                ),
            )
        } }
        composeRule.onNodeWithTag("player-cover").performTouchInput { swipeLeft() }
        composeRule.onNodeWithTag("player-cover").performTouchInput { swipeRight() }
        composeRule.runOnIdle { assertEquals(0, transportCalls) }
    }

    @Test
    fun compactMiniPlayerGivesLongTitlesRoomAndGrowsWithLargeText() {
        val fontScale = androidx.compose.runtime.mutableFloatStateOf(1f)
        val title = "Midnight Train Along the Coast and Beyond the Observatory"
        val artist = "A long artist credit that also needs to stay on one line"
        composeRule.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale.floatValue)) {
                AutPlayTheme {
                    Box(Modifier.width(320.dp).testTag("mini-slot")) {
                        PlaybackMiniPlayer(ordinaryState().copy(title = title, artist = artist), {}, {}, {})
                    }
                }
            }
        }
        val slot = composeRule.onNodeWithTag("mini-slot")
        val titleNode = composeRule.onNodeWithText(title, useUnmergedTree = true)
        val artistNode = composeRule.onNodeWithText(artist, useUnmergedTree = true)
        val normalHeight = slot.getUnclippedBoundsInRoot().height
        org.junit.Assert.assertTrue("Mini-player height: $normalHeight", normalHeight <= 55.dp)
        org.junit.Assert.assertTrue(titleNode.getUnclippedBoundsInRoot().width >= 150.dp)
        val buttons = listOf(
            composeRule.onNodeWithTag("mini-player-like"),
            composeRule.onNodeWithContentDescription(context.getString(R.string.action_play)),
        )
        for (button in buttons) {
            button.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        }
        composeRule.runOnIdle { fontScale.floatValue = 2f }
        val expanded = slot.getUnclippedBoundsInRoot()
        val firstLine = titleNode.assertIsDisplayed().getUnclippedBoundsInRoot()
        val secondLine = artistNode.assertIsDisplayed().getUnclippedBoundsInRoot()
        org.junit.Assert.assertTrue(expanded.height > normalHeight)
        org.junit.Assert.assertTrue(firstLine.top >= expanded.top && firstLine.bottom <= secondLine.top &&
            secondLine.bottom <= expanded.bottom)
    }

    @Test
    fun ordinaryMiniPlayerShowsMetadataAndEnabledTransport() {
        composeRule.setContent {
            AutPlayTheme {
                PlaybackMiniPlayer(
                    state = ordinaryState(),
                    onOpen = {},
                    onTogglePlayPause = {},
                    onObservingChanged = {},
                )
            }
        }

        composeRule.onNodeWithText("Fixture track").assertIsDisplayed()
        composeRule.onNodeWithText("Fixture artist").assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_play)).assertIsEnabled()
    }

    @Test
    fun nowPlayingKeepsArtworkAndTransportWithoutFace() {
        composeRule.setContent {
            AutPlayTheme {
                NowPlayingScreen(
                    state = ordinaryState(),
                    onTogglePlayPause = {},
                    onToggleShuffle = {},
                    onCycleRepeat = {},
                    onSeekBegin = {},
                    onSeekUpdate = {},
                    onSeekCommit = {},
                    onLike = {},
                    onDislike = {},
                    feedbackEnabled = true,
                    onObservingChanged = {},
                )
            }
        }

        composeRule.onNodeWithTag("autplay-face").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Fixture track").assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_play)).assertIsEnabled()
    }

    @Test
    fun endedMediaKeepsArtworkAndPlayControl() {
        composeRule.setContent {
            AutPlayTheme {
                NowPlayingScreen(
                    state = ordinaryState().copy(playbackStatus = PlaybackStatus.Ended),
                    onTogglePlayPause = {},
                    onToggleShuffle = {},
                    onCycleRepeat = {},
                    onSeekBegin = {},
                    onSeekUpdate = {},
                    onSeekCommit = {},
                    onLike = {},
                    onDislike = {},
                    feedbackEnabled = true,
                    onObservingChanged = {},
                )
            }
        }

        composeRule.onNodeWithTag("player-cover").assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_play)).assertIsEnabled()
    }

    @Test
    fun waveTimelineAndDirectTransportFailClosed() {
        composeRule.setContent {
            AutPlayTheme {
                NowPlayingScreen(
                    state = ordinaryState().copy(
                        context = ActiveQueueContext.Loaded("wave", "entry-1", "WAVE"),
                        controls = PlaybackControlGate.Locked(PlaybackControlLockReason.WAVE_QUEUE),
                        seekEnabled = false,
                        shuffleEnabled = false,
                        repeatEnabled = false,
                    ),
                    onTogglePlayPause = {},
                    onToggleShuffle = {},
                    onCycleRepeat = {},
                    onSeekBegin = {},
                    onSeekUpdate = {},
                    onSeekCommit = {},
                    onLike = {},
                    onDislike = {},
                    feedbackEnabled = false,
                    onObservingChanged = {},
                )
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.player_timeline_locked_wave))
            .performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_play)).assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(context.getString(R.string.player_seek_description)).assertIsNotEnabled()
        composeRule.onNodeWithTag("player-wave-by-track").assertDoesNotExist()
    }

    @Test
    fun selectedFeedbackCanReturnToNeutralAndTimerUsesMinuteDial() {
        var cleared = false
        var scheduledDurationMs: Long? = null
        composeRule.setContent {
            AutPlayTheme {
                NowPlayingScreen(
                    state = ordinaryState(),
                    onTogglePlayPause = {},
                    onToggleShuffle = {},
                    onCycleRepeat = {},
                    onSeekBegin = {},
                    onSeekUpdate = {},
                    onSeekCommit = {},
                    onLike = {},
                    onDislike = {},
                    feedbackEnabled = true,
                    onObservingChanged = {},
                    preference = PlaybackPreferenceUiState.Liked,
                    onClearPreference = { cleared = true },
                    onSetSleepTimer = { scheduledDurationMs = it },
                )
            }
        }

        composeRule.onNodeWithContentDescription(context.getString(R.string.action_like)).performClick()
        composeRule.runOnIdle { check(cleared) }

        composeRule.onNodeWithTag("player-sleep-timer").performClick()
        composeRule.onNodeWithTag("sleep-timer-dial")
            .performSemanticsAction(SemanticsActions.SetProgress) { action -> action(37f) }
        composeRule.onNodeWithTag("sleep-timer-confirm").performClick()
        composeRule.runOnIdle { check(scheduledDurationMs == 37L * 60_000L) }
    }

    @Test
    fun timerCanStopAfterCurrentTrack() {
        var stopAfterTrack = false
        composeRule.setContent {
            AutPlayTheme {
                NowPlayingScreen(
                    state = ordinaryState(),
                    onTogglePlayPause = {},
                    onToggleShuffle = {},
                    onCycleRepeat = {},
                    onSeekBegin = {},
                    onSeekUpdate = {},
                    onSeekCommit = {},
                    onLike = {},
                    onDislike = {},
                    feedbackEnabled = true,
                    onObservingChanged = {},
                    onStopAfterCurrentTrack = { stopAfterTrack = true },
                )
            }
        }

        composeRule.onNodeWithTag("player-sleep-timer").performClick()
        composeRule.onNodeWithTag("sleep-timer-after-track").performClick()
        composeRule.onNodeWithTag("sleep-timer-confirm").performClick()
        composeRule.runOnIdle { check(stopAfterTrack) }
    }

    @Test
    fun playerMetadataSharesAndAddsCurrentTrackWithSeparateActions() {
        var addRequests = 0
        var shareRequests = 0
        composeRule.setContent {
            AutPlayTheme {
                NowPlayingScreen(
                    state = ordinaryState(),
                    onTogglePlayPause = {},
                    onToggleShuffle = {},
                    onCycleRepeat = {},
                    onSeekBegin = {},
                    onSeekUpdate = {},
                    onSeekCommit = {},
                    onLike = {},
                    onDislike = {},
                    feedbackEnabled = true,
                    onObservingChanged = {},
                    onAddToPlaylist = { addRequests++ },
                    onShareTrack = { shareRequests++ },
                )
            }
        }

        composeRule.onNodeWithTag("player-more").assertDoesNotExist()
        composeRule.onNodeWithTag("player-recommendations").assertDoesNotExist()
        val add = composeRule.onNodeWithContentDescription(context.getString(R.string.playlist_add_selected))
            .assertIsDisplayed()
        val share = composeRule.onNodeWithContentDescription(context.getString(R.string.track_share))
            .assertIsDisplayed()
        val addBounds = add.getUnclippedBoundsInRoot()
        val shareBounds = share.getUnclippedBoundsInRoot()
        assertEquals(addBounds.top, shareBounds.top)
        assertTrue(addBounds.left >= shareBounds.right)
        val metadata = composeRule.onNodeWithTag("player-track-title").getUnclippedBoundsInRoot()
        assertTrue(metadata.right <= shareBounds.left && metadata.top < shareBounds.bottom)
        add.performClick()
        share.performClick()
        composeRule.runOnIdle {
            assertEquals(1, addRequests)
            assertEquals(1, shareRequests)
        }
    }

    @Test
    fun downwardCoverSwipeCollapsesWithoutChangingPlayback() {
        var collapseCalls = 0
        var transportCalls = 0
        composeRule.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalPlayerCollapse provides { collapseCalls++ }) {
                    NowPlayingScreen(
                        state = ordinaryState().copy(isPlaying = true),
                        onTogglePlayPause = { transportCalls++ }, onToggleShuffle = {}, onCycleRepeat = {},
                        onSeekBegin = {}, onSeekUpdate = {}, onSeekCommit = {},
                        onLike = {}, onDislike = {}, feedbackEnabled = true, onObservingChanged = {},
                    )
                }
            }
        }
        val collapseDistance = 130f * context.resources.displayMetrics.density
        composeRule.onNodeWithTag("player-cover").performTouchInput {
            swipeDown(startY = height * 0.1f, endY = height * 0.1f + collapseDistance, durationMillis = 500L)
        }
        composeRule.runOnIdle {
            assertEquals(1, collapseCalls)
            assertEquals(0, transportCalls)
        }
        composeRule.onNodeWithTag("player-collapse-header").performTouchInput {
            swipeDown(startY = centerY, endY = centerY + collapseDistance, durationMillis = 500L)
        }
        composeRule.runOnIdle {
            assertEquals(2, collapseCalls)
            assertEquals(0, transportCalls)
        }
    }

    @Test
    fun upwardCoverSwipeKeepsThePlayerOpen() {
        var collapseCalls = 0
        composeRule.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalPlayerCollapse provides { collapseCalls++ }) {
                    NowPlayingScreen(
                        state = ordinaryState(),
                        onTogglePlayPause = {}, onToggleShuffle = {}, onCycleRepeat = {},
                        onSeekBegin = {}, onSeekUpdate = {}, onSeekCommit = {},
                        onLike = {}, onDislike = {}, feedbackEnabled = true, onObservingChanged = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("player-cover").performTouchInput { swipeUp() }
        composeRule.runOnIdle { assertEquals(0, collapseCalls) }
    }

    @Test
    fun shortDownwardDragKeepsThePlayerOpen() {
        var collapseCalls = 0
        composeRule.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalPlayerCollapse provides { collapseCalls++ }) {
                    NowPlayingScreen(
                        state = ordinaryState(),
                        onTogglePlayPause = {}, onToggleShuffle = {}, onCycleRepeat = {},
                        onSeekBegin = {}, onSeekUpdate = {}, onSeekCommit = {},
                        onLike = {}, onDislike = {}, feedbackEnabled = true, onObservingChanged = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("player-cover").performTouchInput {
            swipeDown(startY = centerY, endY = centerY + 24f, durationMillis = 300L)
        }
        composeRule.runOnIdle { assertEquals(0, collapseCalls) }
    }

    @Test
    fun vaultPlayerFitsArtworkDownloadAndQueueInTheViewport() {
        composeRule.setContent {
            AutPlayTheme {
                app.autplay.ui.AutPlayAdaptiveShell(
                    selectedDestination = app.autplay.ui.UiDestination.NowPlaying,
                    onDestinationSelected = {},
                ) { _, contentPadding, _ ->
                    NowPlayingScreen(
                        state = ordinaryState().copy(
                            title = "Halfway Back Home", artist = "Owen Coleman",
                            source = PlaybackSourcePresentation.Vault, isPlaying = true,
                        ),
                        onTogglePlayPause = {}, onToggleShuffle = {}, onCycleRepeat = {},
                        onSeekBegin = {}, onSeekUpdate = {}, onSeekCommit = {},
                        onLike = {}, onDislike = {}, feedbackEnabled = true, onObservingChanged = {},
                        modifier = Modifier.padding(contentPadding),
                        serverConnection = PlayerServerConnection.Connected,
                    )
                }
            }
        }
        val cover = composeRule.onNodeWithTag("player-cover").getUnclippedBoundsInRoot()
        val panel = composeRule.onNodeWithTag("now-playing-panel").getUnclippedBoundsInRoot()
        org.junit.Assert.assertTrue(cover.width > 0.dp && cover.width <= panel.width * 0.78f)
        assertEquals((panel.left + panel.width / 2).value, (cover.left + cover.width / 2).value, 1f)
        assertEquals(cover.width.value, cover.height.value, 1f)
        composeRule.onNodeWithTag("autplay-face").assertDoesNotExist()
        assertPlayerFits()
        composeRule.onNodeWithTag("player-download-track").assertIsDisplayed()
        composeRule.onNodeWithTag("player-sleep-timer").assertIsDisplayed()
        app.autplay.saveUiScreenshot("player-connected")
        composeRule.onNodeWithTag("player-add-to-playlist").assertDoesNotExist()
        composeRule.onNodeWithTag("player-open-queue").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("queue-editor").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.queue_editor_empty)).assertIsDisplayed()
    }

    @Test fun queueCentersCurrentAndKeepsUserScrollWithinWindow() {
        val currentIndex = androidx.compose.runtime.mutableIntStateOf(142)
        var openedHistory = false
        composeRule.setContent {
            val current = currentIndex.intValue
            AutPlayTheme {
                NowPlayingScreen(state = ordinaryState(), onTogglePlayPause = {}, onToggleShuffle = {}, onCycleRepeat = {},
                    onSeekBegin = {}, onSeekUpdate = {}, onSeekCommit = {}, onLike = {}, onDislike = {},
                    feedbackEnabled = true, onObservingChanged = {}, onOpenHistory = { openedHistory = true },
                    queueState = QueueEditorUiState(entries = (0..180).map {
                        QueueEditorUiEntry("entry-$it", "Same title", "Artist", it == current, it > current)
                    }))
            }
        }
        composeRule.onNodeWithTag("player-open-queue").performClick()
        val listNode = composeRule.onNodeWithTag("queue-list")
        val list = listNode.getUnclippedBoundsInRoot()
        val row = composeRule.onNodeWithTag("queue-entry-entry-142").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals((list.top + list.height / 2).value, (row.top + row.height / 2).value, 2f)
        listNode.performScrollToIndex(5)
        composeRule.runOnIdle { currentIndex.intValue++ }
        composeRule.onNodeWithTag("queue-entry-entry-137").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.nav_history)).performClick()
        composeRule.runOnIdle { org.junit.Assert.assertTrue(openedHistory) }
    }

    @Test fun heartsFlankPlayAndConnectionSwitchesOnlyTheMiddleUtility() {
        val connection = androidx.compose.runtime.mutableStateOf(PlayerServerConnection.Checking)
        val preference = androidx.compose.runtime.mutableStateOf(PlaybackPreferenceUiState.Neutral)
        val calls = mutableListOf<String>()
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(state = ordinaryState().copy(source = PlaybackSourcePresentation.Vault),
                onTogglePlayPause = {}, onToggleShuffle = { calls += "shuffle" }, onCycleRepeat = {},
                onSeekBegin = {}, onSeekUpdate = {}, onSeekCommit = {},
                onLike = { preference.value = PlaybackPreferenceUiState.Liked },
                onDislike = { preference.value = PlaybackPreferenceUiState.Disliked },
                onClearPreference = { preference.value = PlaybackPreferenceUiState.Neutral },
                preference = preference.value, feedbackEnabled = true, onObservingChanged = {},
                onDownload = { calls += "download" }, serverConnection = connection.value)
        } }
        fun action(id: Int) = composeRule.onNodeWithContentDescription(context.getString(id))
        val dislike = action(R.string.action_dislike)
        val like = action(R.string.action_like)
        fun hasSelectedFill(button: androidx.compose.ui.test.SemanticsNodeInteraction): Boolean {
            val image = button.captureToImage().asAndroidBitmap()
            val selectedColor = android.graphics.Color.rgb(255, 163, 163)
            return (0 until image.height).any { y ->
                (0 until image.width).any { x -> image.getPixel(x, y) == selectedColor }
            }
        }
        val transport = listOf(dislike, action(R.string.action_previous), action(R.string.action_play),
            action(R.string.action_next), like).map { it.getUnclippedBoundsInRoot() }
        for ((a, b) in transport.zipWithNext()) {
            org.junit.Assert.assertTrue(a.right <= b.left)
            assertEquals((a.top + a.height / 2).value, (b.top + b.height / 2).value, 1f)
        }
        assertTrue(!hasSelectedFill(dislike))
        assertTrue(!hasSelectedFill(like))
        dislike.performSemanticsAction(SemanticsActions.OnClick).assertIsSelected()
        assertTrue(hasSelectedFill(dislike))
        like.performSemanticsAction(SemanticsActions.OnClick).assertIsSelected()
        assertTrue(hasSelectedFill(like))
        assertTrue(!hasSelectedFill(dislike))
        dislike.assertIsNotSelected()
        like.performClick().assertIsNotSelected()
        val download = composeRule.onNodeWithTag("player-download-track")
        download.assertIsNotEnabled()
        composeRule.onNodeWithTag("player-shuffle").assertDoesNotExist()
        composeRule.runOnIdle { connection.value = PlayerServerConnection.Connected }
        download.assertIsEnabled()
        val middle = download.getUnclippedBoundsInRoot()
        val repeat = composeRule.onNodeWithTag("player-repeat").getUnclippedBoundsInRoot()
        val timer = composeRule.onNodeWithTag("player-sleep-timer").getUnclippedBoundsInRoot()
        org.junit.Assert.assertTrue(transport[2].bottom <= middle.top && repeat.right <= middle.left && middle.right <= timer.left)
        composeRule.onNodeWithText(context.getString(R.string.music_download_track)).assertDoesNotExist()
        composeRule.onNodeWithTag("player-shuffle").assertDoesNotExist()
        download.performClick()
        composeRule.runOnIdle { connection.value = PlayerServerConnection.Offline }
        download.assertDoesNotExist()
        val shuffle = composeRule.onNodeWithTag("player-shuffle")
        assertEquals(middle, shuffle.getUnclippedBoundsInRoot())
        shuffle.performClick()
        composeRule.runOnIdle { assertEquals(listOf("download", "shuffle"), calls) }
    }

    @Test fun repeatAndShuffleExposeConfirmedStateAndKeepDisabledState() {
        val state = androidx.compose.runtime.mutableStateOf(ordinaryState())
        var shuffleCalls = 0
        var repeatCalls = 0
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(state.value, {}, { shuffleCalls++ }, { repeatCalls++ }, {}, {}, {}, {}, {}, true, {})
        } }
        val shuffle = composeRule.onNodeWithTag("player-shuffle")
        val repeat = composeRule.onNodeWithTag("player-repeat")
        shuffle.assertIsNotSelected().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, context.getString(R.string.player_surface_shuffle_off)))
        repeat.assertIsNotSelected()
        shuffle.performClick()
        repeat.performClick()
        composeRule.runOnIdle {
            assertEquals(1, shuffleCalls)
            assertEquals(1, repeatCalls)
            state.value = state.value.copy(shuffleModeEnabled = true, repeatMode = RepeatModePresentation.One, repeatOnce = true)
        }
        shuffle.assertIsSelected().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, context.getString(R.string.player_surface_shuffle_on)))
        repeat.assertIsSelected().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, context.getString(R.string.player_repeat_once)))
        composeRule.onNodeWithText("1").assertIsDisplayed()
        composeRule.runOnIdle { state.value = state.value.copy(repeatOnce = false) }
        repeat.assertIsSelected().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, context.getString(R.string.player_repeat_one)))
        composeRule.onNodeWithText("1").assertDoesNotExist()
        composeRule.runOnIdle { state.value = state.value.copy(repeatMode = RepeatModePresentation.All) }
        repeat.assertIsSelected().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, context.getString(R.string.player_repeat_all)))
        composeRule.onNodeWithText("1").assertDoesNotExist()
        composeRule.runOnIdle { state.value = state.value.copy(shuffleEnabled = false, repeatEnabled = false) }
        shuffle.assertIsSelected().assertIsNotEnabled()
        repeat.assertIsSelected().assertIsNotEnabled()
        for (button in listOf(shuffle, repeat)) {
            val bounds = button.getUnclippedBoundsInRoot()
            org.junit.Assert.assertTrue(bounds.width >= 48.dp && bounds.height >= 48.dp)
        }
    }

    @Test fun shortScreenFitsArtworkSeekAndTransportWithLongMetadata() {
        composeRule.setContent { AutPlayTheme {
            Box(Modifier.size(320.dp, 400.dp)) {
                NowPlayingScreen(
                    state = ordinaryState().copy(title = "A long track title repeated twice A long track title repeated twice", artist = "A very long artist name"),
                    onTogglePlayPause = {}, onToggleShuffle = {}, onCycleRepeat = {},
                    onSeekBegin = {}, onSeekUpdate = {}, onSeekCommit = {},
                    onLike = {}, onDislike = {}, feedbackEnabled = true, onObservingChanged = {},
                )
            }
        } }
        val cover = composeRule.onNodeWithTag("player-cover").getUnclippedBoundsInRoot()
        org.junit.Assert.assertTrue(cover.width > 0.dp && cover.width < 320.dp)
        assertEquals(cover.width.value, cover.height.value, 1f)
        assertPlayerFits()
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_play)).assertIsDisplayed()
        composeRule.onNodeWithTag("player-shuffle").assertIsDisplayed()
        composeRule.onNodeWithTag("player-repeat").assertIsDisplayed()
    }

    @Test fun openingArtworkKeepsThePlayerCoverUntilTheDialogStartsMoving() {
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(ordinaryState(), {}, {}, {}, {}, {}, {}, {}, {}, true, {})
        } }
        val cover = composeRule.onNodeWithTag("player-cover")
        val original = cover.captureToImage().asAndroidBitmap()
        composeRule.mainClock.autoAdvance = false
        try {
            cover.performSemanticsAction(SemanticsActions.OnClick)
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.onNodeWithTag("fullscreen-artwork").assertExists()
            // Read the player's own window, before the dialog has advanced its animation.
            assertTrue(original.sameAs(cover.captureToImage().asAndroidBitmap()))
        } finally { composeRule.mainClock.autoAdvance = true }
        composeRule.onNodeWithContentDescription(context.getString(R.string.player_close_artwork)).performClick()
        composeRule.onNodeWithTag("fullscreen-artwork").assertDoesNotExist()
        assertTrue(original.sameAs(cover.captureToImage().asAndroidBitmap()))
    }

    @Test fun fullscreenArtworkInterpolatesCoverBoundsInBothDirections() {
        val opened = androidx.compose.runtime.mutableStateOf(false)
        val painter = object : Painter() {
            override val intrinsicSize = Size(600f, 300f)
            override fun DrawScope.onDraw() { drawRect(Color.Gray) }
        }
        composeRule.setContent { AutPlayTheme {
            if (opened.value) FullscreenPlayerArtwork("Landscape cover", painter,
                androidx.compose.ui.geometry.Rect(24f, 80f, 224f, 180f), animations = true, onClosed = { opened.value = false })
        } }
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.runOnIdle { opened.value = true }
            composeRule.mainClock.advanceTimeByFrame()
            val image = composeRule.onNodeWithTag("fullscreen-artwork-image")
            val frame = composeRule.onNodeWithTag("fullscreen-artwork").fetchSemanticsNode().boundsInRoot
            val targetWidth = minOf(frame.width, frame.height * 2f)
            fun awaitIntermediateWidth() = composeRule.waitUntil(5_000) {
                // Android lays out the dialog window independently of the Compose animation clock.
                composeRule.mainClock.advanceTimeByFrame()
                val width = image.fetchSemanticsNode().boundsInRoot.width
                width > 201f && width < targetWidth - 1f
            }
            awaitIntermediateWidth()
            composeRule.mainClock.advanceTimeBy(400)
            val full = image.fetchSemanticsNode().boundsInRoot
            assertEquals(targetWidth, full.width, 1f)
            assertEquals(2f, full.width / full.height, .01f)

            composeRule.onNodeWithContentDescription(context.getString(R.string.player_close_artwork)).performClick()
            awaitIntermediateWidth()
            composeRule.mainClock.advanceTimeBy(300)
            image.assertDoesNotExist()
        } finally { composeRule.mainClock.autoAdvance = true }
    }

    @Test fun draggingACoverWithoutNeighboursKeepsTheArtworkViewerClosed() {
        composeRule.setContent { AutPlayTheme {
            NowPlayingScreen(ordinaryState(), {}, {}, {}, {}, {}, {}, {}, {}, true, {})
        } }
        val cover = composeRule.onNodeWithTag("player-cover")
        cover.performTouchInput { swipeLeft(startX = width * .8f, endX = width * .2f) }
        cover.performTouchInput { swipeUp(startY = height * .7f, endY = height * .3f) }
        composeRule.onNodeWithTag("fullscreen-artwork").assertDoesNotExist()
        cover.performTouchInput { click() }
        composeRule.onNodeWithTag("fullscreen-artwork").assertIsDisplayed()
    }

    @Test fun fullscreenPortraitArtworkFitsImmediatelyWithMotionDisabled() {
        val painter = object : Painter() {
            override val intrinsicSize = Size(300f, 900f)
            override fun DrawScope.onDraw() { drawRect(Color.Gray) }
        }
        val opened = androidx.compose.runtime.mutableStateOf(true)
        composeRule.setContent { AutPlayTheme {
            if (opened.value) FullscreenPlayerArtwork("Portrait cover", painter,
                androidx.compose.ui.geometry.Rect.Zero, animations = false, onClosed = { opened.value = false })
        } }
        val frame = composeRule.onNodeWithTag("fullscreen-artwork").fetchSemanticsNode().boundsInRoot
        val image = composeRule.onNodeWithTag("fullscreen-artwork-image")
        val art = image.fetchSemanticsNode().boundsInRoot
        assertEquals(3f, art.height / art.width, .01f)
        assertEquals(minOf(frame.height, frame.width * 3f), art.height, 1f)
        image.performTouchInput { click() }
        image.assertDoesNotExist()
    }

    @Test fun nonSquareArtworkKeepsFullWidthAndOriginalProportions() {
        val intrinsic = androidx.compose.runtime.mutableStateOf(Size(600f, 300f))
        composeRule.setContent { AutPlayTheme {
            val artworkSize = intrinsic.value
            val painter = androidx.compose.runtime.remember(artworkSize) {
                object : Painter() {
                    override val intrinsicSize = artworkSize
                    override fun DrawScope.onDraw() { drawRect(Color.Gray) }
                }
            }
            Box(Modifier.width(320.dp)) { PlayerArtwork("Complete artwork", painter = painter) }
        } }
        var artwork = composeRule.onNodeWithContentDescription("Complete artwork").getUnclippedBoundsInRoot()
        assertEquals(320f, artwork.width.value, 1f)
        assertEquals(160f, artwork.height.value, 1f)
        composeRule.runOnIdle { intrinsic.value = Size(300f, 450f) }
        artwork = composeRule.onNodeWithContentDescription("Complete artwork").getUnclippedBoundsInRoot()
        assertEquals(320f, artwork.width.value, 1f)
        assertEquals(480f, artwork.height.value, 1f)
    }

    private fun assertPlayerFits() {
        val range = composeRule.onNodeWithTag("now-playing-scroll").fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(0f, range.maxValue(), 0f)
        composeRule.onNodeWithContentDescription(context.getString(R.string.player_seek_description)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_like)).assertIsDisplayed()
        composeRule.onNodeWithTag("player-transport-controls").assertIsDisplayed()
        composeRule.onNodeWithTag("player-open-queue").assertIsDisplayed()
    }

    private fun fixtureArtist(name: String) = ArtistSummary(
        ArtistKey(ServerProfileId("22179e30-7af4-47c8-b9fc-32e8521295e9"), ArtistId(java.util.UUID.randomUUID().toString())),
        name, null, null, null, null, null,
    )

    private fun ordinaryState() = PlaybackPresentationState(
        mediaId = "entry-1",
        title = "Fixture track",
        artist = "Fixture artist",
        positionMs = 42_000,
        bufferedPositionMs = 75_000,
        durationMs = 180_000,
        isSeekable = true,
        context = ActiveQueueContext.Loaded("queue", "entry-1", "USER"),
        controls = PlaybackControlGate.Allowed,
        seekEnabled = true,
        shuffleEnabled = true,
        repeatEnabled = true,
        playbackStatus = PlaybackStatus.Ready,
    )
}
