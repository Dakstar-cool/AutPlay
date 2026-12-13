package app.autplay.ui

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.playback.presentation.PlaybackControlGate
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.ui.player.MarqueeTrackTitle
import kotlin.math.ceil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class HomePlaybackHeroTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test fun ringsOrbitBetweenBeatsAndStopOnPauseOrReducedMotion() {
        org.junit.Assume.assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        val source = Any()
        val rhythm = app.autplay.playback.HomePlaybackRhythm
        val playing = mutableStateOf(true)
        val animations = mutableStateOf(true)
        composeRule.mainClock.autoAdvance = false
        rhythm.start(source)
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalInterfaceAnimationsEnabled provides animations.value) {
                    Box(Modifier.size(220.dp).background(Color.Black).testTag("orbit")
                        .waveArtworkContour(Color.Magenta, Color.Cyan, playing.value))
                }
            }
            val rings = composeRule.onNodeWithTag("orbit")
            fun assertMotion(expected: Boolean) {
                composeRule.mainClock.advanceTimeBy(600)
                val first = rings.captureToImage().asAndroidBitmap()
                composeRule.mainClock.advanceTimeBy(500)
                val second = rings.captureToImage().asAndroidBitmap()
                assertEquals(expected, !first.sameAs(second))
                assertEquals(expected, rhythm.isObserved)
            }
            composeRule.waitUntil(5_000) {
                composeRule.mainClock.advanceTimeByFrame()
                rhythm.isObserved
            }
            assertMotion(true)
            composeRule.runOnIdle { rhythm.publish(source, app.autplay.playback.PlaybackPulse(level = .9f)) }
            assertMotion(true)
            composeRule.runOnIdle { playing.value = false }
            assertMotion(false)
            composeRule.runOnIdle {
                animations.value = false
                playing.value = true
            }
            assertMotion(false)
            composeRule.runOnIdle { animations.value = true }
            assertMotion(true)
        } finally {
            rhythm.stop(source)
        }
    }

    @Test fun louderPassagesRevealAdditionalContoursAndQuietPassagesReturnToMinimum() {
        org.junit.Assume.assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        val source = Any()
        val rhythm = app.autplay.playback.HomePlaybackRhythm
        rhythm.start(source)
        try {
            composeRule.setContent {
                Box(Modifier.size(220.dp).background(Color.Black).testTag("level-rings")
                    .waveArtworkContour(Color.Magenta, Color.Cyan, playing = true))
            }
            composeRule.waitUntil(5_000) { rhythm.isObserved }
            fun litPixels(level: Float, expected: Int): Int {
                assertEquals(expected, (0 until MaxCoverRings).count { coverRingOpacity(it, level) > 0f })
                composeRule.runOnIdle { rhythm.publish(source, app.autplay.playback.PlaybackPulse(level = level)) }
                composeRule.mainClock.advanceTimeBy(800)
                val bitmap = composeRule.onNodeWithTag("level-rings").captureToImage().asAndroidBitmap()
                var lit = 0
                val hues = mutableSetOf<Int>()
                val hsv = FloatArray(3)
                for (y in 0 until bitmap.height step 2) for (x in 0 until bitmap.width step 2) {
                    android.graphics.Color.colorToHSV(bitmap.getPixel(x, y), hsv)
                    if (hsv[2] > .08f) lit++
                    if (expected == MinCoverRings && hsv[1] > .45f && hsv[2] > .22f) {
                        hues.add(hsv[0].toInt() / 30)
                    }
                }
                if (expected == MinCoverRings) assertTrue("Several hues should be visible even at minimum level", hues.size >= 5)
                return lit
            }
            val quiet = litPixels(0f, MinCoverRings)
            var previous = quiet
            for (count in MinCoverRings + 1..MaxCoverRings) {
                val level = .12f + .55f * (count - MinCoverRings - .25f) / (MaxCoverRings - MinCoverRings)
                val pixels = litPixels(level, count)
                assertTrue("The next contour should illuminate more of the cover surround", pixels > previous)
                previous = pixels
            }
            assertEquals(quiet, litPixels(0f, MinCoverRings))
        } finally {
            rhythm.stop(source)
        }
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun activeHeroKeepsPlayerTransportArtworkAndLikeInteractiveAtCompactWidth() {
        var artistOpens = 0
        var playerOpens = 0
        var toggles = 0
        var likedTrack: String? = null
        var sought: Long? = null
        composeRule.setContent {
            Box(Modifier.width(320.dp)) {
                AutPlayTheme {
                    HomePlaybackHero(
                        state = HomePlaybackHeroUiState(
                            trackId = "track",
                            title = "A deliberately long active track title",
                            artist = "Current artist",
                            isPlaying = true,
                            hasActivePlayback = true,
                            liked = false,
                        ),
                        localMode = true,
                        onOpenPlayer = { playerOpens += 1 },
                        onOpenArtist = { artistOpens += 1 },
                        onPlayTrack = {},
                        onTogglePlayPause = { toggles += 1 },
                        onLike = { likedTrack = it },
                        playerState = PlaybackPresentationState(
                            mediaId = "entry",
                            durationMs = 120_000,
                            isSeekable = true,
                            seekEnabled = true,
                            controls = PlaybackControlGate.Allowed,
                        ),
                        onSeek = { sought = it },
                    )
                }
            }
        }

        val artist = composeRule.onNodeWithTag("hero-open-artist")
        val cover = composeRule.onNodeWithTag("home-cover-0").getUnclippedBoundsInRoot()
        val art = composeRule.onNodeWithTag("home-current-artwork", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val ring = composeRule.onNodeWithTag("home-artwork-ring", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(ring.left < art.left && ring.right > art.right && ring.top < art.top && ring.bottom > art.bottom)
        assertTrue(kotlin.math.abs((ring.left + ring.right - art.left - art.right).value) <= 2f)
        assertTrue(kotlin.math.abs((ring.top + ring.bottom - art.top - art.bottom).value) <= 2f)
        val title = composeRule.onNodeWithTag("home-track-title").getUnclippedBoundsInRoot()
        val artistBounds = artist.getUnclippedBoundsInRoot()
        composeRule.onNodeWithTag("hero-artist-avatar", useUnmergedTree = true).assertDoesNotExist()
        assertTrue(cover.bottom <= artistBounds.top)
        assertTrue(artistBounds.bottom <= title.top)
        artist.performClick()
        composeRule.onNodeWithTag("home-track-title")
            .performTouchInput { click(center) }
        composeRule.onNodeWithTag("home-playback-hero").assertIsDisplayed()
        composeRule.onNodeWithTag("artwork-placeholder", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_pause))
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_like))
            .assertIsDisplayed().performClick()
        composeRule.onNodeWithContentDescription(context.getString(R.string.home_hero_open_player))
            .assertIsDisplayed().performClick()

        composeRule.runOnIdle {
            assertEquals(1, artistOpens)
            assertEquals(60_000f, checkNotNull(sought).toFloat(), 1_000f)
            assertEquals(1, toggles)
            assertEquals("track", likedTrack)
            assertEquals(1, playerOpens)
        }
    }

    @Test
    fun pausedProgressFillsTheEntireClippedTransport() {
        val position = mutableLongStateOf(0L)
        val duration = 120_000L
        composeRule.setContent {
            AutPlayTheme {
                HomePlaybackHero(
                    state = HomePlaybackHeroUiState(
                        trackId = "track", title = "Paused song", artist = "Artist",
                        isPlaying = false, hasActivePlayback = true, liked = false,
                    ),
                    localMode = true,
                    onOpenPlayer = {}, onPlayTrack = {}, onTogglePlayPause = {}, onLike = {},
                    playerState = PlaybackPresentationState(
                        mediaId = "entry", positionMs = position.longValue, durationMs = duration,
                    ),
                )
            }
        }
        val transport = composeRule.onNodeWithTag("home-paused-transport")
        val empty = transport.captureToImage().asAndroidBitmap()
        val start = empty.width / 12
        val end = empty.width - 1 - start
        val row = empty.height / 4
        composeRule.runOnIdle { position.longValue = duration / 4 }
        val quarter = transport.captureToImage().asAndroidBitmap()
        assertNotEquals(empty.getPixel(start, row), quarter.getPixel(start, row))
        assertEquals(empty.getPixel(end, row), quarter.getPixel(end, row))

        composeRule.runOnIdle { position.longValue = duration }
        val full = transport.captureToImage().asAndroidBitmap()
        assertNotEquals(empty.getPixel(end, row), full.getPixel(end, row))
        assertEquals(empty.getPixel(0, 0), full.getPixel(0, 0))
    }

    @Test
    fun onlyOverflowingTitleScrollsAndPausesAtTheStartOfEachCycle() {
        val longTitle = "Нарисованный роман"
        var travelMillis = 0L
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            AutPlayTheme {
                val density = LocalDensity.current
                val style = androidx.compose.material3.MaterialTheme.typography.titleLarge
                val titleWidth = rememberTextMeasurer().measure(longTitle, style, softWrap = false, maxLines = 1).size.width
                travelMillis = with(density) { ceil((titleWidth + 24.dp.roundToPx()) / 32.dp.toPx() * 1000).toLong() }
                Column {
                    MarqueeTrackTitle(longTitle, Modifier.width(140.dp).testTag("long-title"), animations = true)
                    MarqueeTrackTitle("Старт", Modifier.width(140.dp).testTag("short-title"), animations = true)
                }
            }
        }
        val longPill = composeRule.onNodeWithTag("long-title")
        val shortPill = composeRule.onNodeWithTag("short-title")
        composeRule.mainClock.advanceTimeBy(96)
        composeRule.onNodeWithText(longTitle).assertIsDisplayed()
        assertEquals(shortPill.getUnclippedBoundsInRoot().height, longPill.getUnclippedBoundsInRoot().height)
        val atStart = longPill.captureToImage().asAndroidBitmap()
        val shortTitle = shortPill.captureToImage().asAndroidBitmap()
        composeRule.mainClock.advanceTimeBy(800)
        val scrolling = longPill.captureToImage().asAndroidBitmap()
        assertFalse(atStart.sameAs(scrolling))

        // At the next wrap, the title stays at its starting offset for 500 ms.
        composeRule.mainClock.advanceTimeBy(travelMillis - 240)
        assertTrue(atStart.sameAs(longPill.captureToImage().asAndroidBitmap()))
        composeRule.mainClock.advanceTimeBy(320)
        assertTrue(atStart.sameAs(longPill.captureToImage().asAndroidBitmap()))
        composeRule.mainClock.advanceTimeBy(240)
        assertFalse(atStart.sameAs(longPill.captureToImage().asAndroidBitmap()))
        assertTrue(shortTitle.sameAs(shortPill.captureToImage().asAndroidBitmap()))
    }

    @Test
    fun resumableFallbackStartsItsTrackBeforeAPlayerExists() {
        var requestedTrack: String? = null
        var playerOpens = 0
        composeRule.setContent {
            AutPlayTheme {
                HomePlaybackHero(
                    state = HomePlaybackHeroUiState(
                        trackId = "resume-track",
                        title = "Resume me",
                        artist = "Local artist",
                        isPlaying = false,
                        hasActivePlayback = false,
                        liked = false,
                    ),
                    localMode = true,
                    onOpenPlayer = { playerOpens += 1 },
                    onPlayTrack = { requestedTrack = it },
                    onTogglePlayPause = {},
                    onLike = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription(context.getString(R.string.home_hero_open_player))
            .performClick()

        composeRule.runOnIdle {
            assertEquals("resume-track", requestedTrack)
            assertEquals(0, playerOpens)
        }
    }

    @Test
    fun restoredPlaybackWithoutLocalTrackMappingStillOpensAndToggles() {
        var playerOpens = 0
        var toggles = 0
        composeRule.setContent {
            AutPlayTheme {
                HomePlaybackHero(
                    state = HomePlaybackHeroUiState(
                        trackId = null,
                        title = "Restored track",
                        artist = "Current artist",
                        isPlaying = true,
                        hasActivePlayback = true,
                        liked = false,
                    ),
                    localMode = true,
                    onOpenPlayer = { playerOpens += 1 },
                    onPlayTrack = {},
                    onTogglePlayPause = { toggles += 1 },
                    onLike = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription(context.getString(R.string.action_pause)).performClick()
        composeRule.onNodeWithContentDescription(context.getString(R.string.home_hero_open_player)).performClick()
        composeRule.runOnIdle {
            assertEquals(1, toggles)
            assertEquals(1, playerOpens)
        }
    }

    @Test
    fun lockedPlaybackKeepsDirectPauseDisabled() {
        composeRule.setContent {
            AutPlayTheme {
                HomePlaybackHero(
                    state = HomePlaybackHeroUiState(
                        trackId = "wave-track",
                        title = "Wave track",
                        artist = "Room artist",
                        isPlaying = true,
                        hasActivePlayback = true,
                        liked = false,
                        playPauseEnabled = false,
                    ),
                    localMode = false,
                    onOpenPlayer = {},
                    onPlayTrack = {},
                    onTogglePlayPause = {},
                    onLike = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription(context.getString(R.string.action_pause))
            .assertIsDisplayed().assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    }

    @Test
    fun fallbackHeroKeepsItsArtworkDecorativeInsteadOfClaimingPausedPlayback() {
        composeRule.setContent {
            AutPlayTheme {
                HomePlaybackHero(
                    state = HomePlaybackHeroUiState(
                        trackId = "paused-track",
                        title = "Paused track",
                        artist = "Local artist",
                        isPlaying = false,
                        hasActivePlayback = false,
                        liked = false,
                    ),
                    localMode = true,
                    onOpenPlayer = {},
                    onPlayTrack = {},
                    onTogglePlayPause = {},
                    onLike = {},
                )
            }
        }

        val artwork = composeRule.onNodeWithTag("artwork-placeholder", useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode()
        assertTrue(!artwork.config.contains(SemanticsProperties.ContentDescription))
    }

    @Test
    fun russianHeroActionsStayAccessibleAtTwoHundredPercentFontScale() {
        var toggles = 0
        val configuration = Configuration(context.resources.configuration).apply {
            setLocale(java.util.Locale.forLanguageTag("ru"))
        }
        val localizedContext = context.createConfigurationContext(configuration)
        val density = Density(context.resources.displayMetrics.density, fontScale = 2f)
        composeRule.setContent {
            CompositionLocalProvider(
                LocalContext provides localizedContext,
                LocalConfiguration provides configuration,
                LocalResources provides localizedContext.resources,
                LocalDensity provides density,
            ) {
                Box(Modifier.width(320.dp)) {
                    AutPlayTheme {
                        AutPlayAdaptiveShell(UiDestination.Home, {}) { _, padding, _ ->
                            Box(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
                                HomePlaybackHero(
                                    state = HomePlaybackHeroUiState(
                                        trackId = "track",
                                        title = "Quiet Signals",
                                        artist = "Mara Lin",
                                        isPlaying = false,
                                        hasActivePlayback = true,
                                        liked = false,
                                    ),
                                    localMode = false,
                                    onOpenPlayer = {},
                                    onPlayTrack = {},
                                    onTogglePlayPause = { toggles += 1 },
                                    onLike = {},
                                )
                            }
                        }
                    }
                }
            }
        }

        composeRule.onNodeWithTag("home-hero-heading").assertDoesNotExist()
        composeRule.onNodeWithTag("open-profile-settings").assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        composeRule.onNodeWithContentDescription(localizedContext.getString(R.string.action_open_profile_settings))
            .assertIsDisplayed()
        composeRule.onNodeWithContentDescription(localizedContext.getString(R.string.action_play))
            .performScrollTo().assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, toggles) }
    }
}
