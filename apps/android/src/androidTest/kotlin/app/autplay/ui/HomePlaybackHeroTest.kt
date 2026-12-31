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
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.semantics.SemanticsActions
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

    @Test fun auraMovesBetweenBeatsAndStopsOnPauseOrReducedMotion() {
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

    @Test fun louderPassagesExpandTheSoftFieldAndDifferentBandsChangeItsShape() {
        val mesh = CoverRingMesh(220f, 220f, true, false, false)
        val palette = app.autplay.ui.player.ArtworkPalette(Color.Magenta, Color.Cyan)
        fun render(bands: FloatArray): android.graphics.Bitmap {
            val bitmap = android.graphics.Bitmap.createBitmap(220, 220, android.graphics.Bitmap.Config.ARGB_8888)
            mesh.draw(android.graphics.Canvas(bitmap), PulseFrame(bands = bands), palette)
            return bitmap
        }
        fun lit(bitmap: android.graphics.Bitmap): Int {
            var count = 0
            for (y in 0 until 220) for (x in 0 until 220) {
                if (android.graphics.Color.alpha(bitmap.getPixel(x, y)) > 60) count++
            }
            return count
        }
        val quiet = render(FloatArray(7))
        assertTrue(lit(render(FloatArray(7) { .9f })) > lit(quiet))
        val shapes = List(7) { band -> render(FloatArray(7) { if (it == band) .85f else 0f }) }
        for (i in shapes.indices) {
            assertFalse(quiet.sameAs(shapes[i]))
            for (j in 0 until i) assertFalse(shapes[i].sameAs(shapes[j]))
        }
        assertTrue(quiet.sameAs(render(FloatArray(7))))
    }

    @Test fun paletteIgnoresTransparentBordersAndUsesBothCoverColors() {
        val image = android.graphics.Bitmap.createBitmap(96, 48, android.graphics.Bitmap.Config.ARGB_8888)
        assertEquals(null, app.autplay.ui.player.artworkPalette(image))
        val canvas = android.graphics.Canvas(image)
        canvas.drawColor(android.graphics.Color.GREEN)
        val paint = android.graphics.Paint().apply { color = android.graphics.Color.BLUE }
        canvas.drawRect(24f, 0f, 58f, 48f, paint)
        paint.color = android.graphics.Color.RED
        canvas.drawRect(58f, 0f, 72f, 48f, paint)
        val palette = checkNotNull(app.autplay.ui.player.artworkPalette(image))
        assertTrue(palette.dominant.blue > palette.dominant.green)
        val accent = checkNotNull(palette.accent)
        assertTrue(accent.red > accent.green)
        assertFalse(image.isRecycled)
    }

    @Test fun pulseMatrixParsesAndUsesOnlyConfirmedCombinations() {
        var signs = emptyMap<String, PulseSign>()
        composeRule.setContent { signs = rememberPulseSigns() }
        composeRule.waitUntil(5000) { signs.isNotEmpty() }
        assertEquals(342, signs.size)
        assertEquals(82, signs.keys.count { '+' !in it })
        assertEquals(161, signs.keys.count { it.count { c -> c == '+' } == 2 })
        assertEquals(99, signs.keys.count { it.count { c -> c == '+' } == 1 })
        val twoTone = signs.values.filter { it.accent != null && it.detail != null }
        val electronicPairs = setOf("aggressive+genre:electronic", "calm+genre:electronic")
        assertEquals(130, twoTone.size)
        assertEquals(128, twoTone.count { it.key.count { c -> c == '+' } == 2 })
        assertEquals(electronicPairs, twoTone.filter { it.key.count { c -> c == '+' } == 1 }.map { it.key }.toSet())
        val otherGenres = setOf("other:ambient", "other:country", "other:latin", "other:metal", "other:reggae")
        assertEquals(otherGenres, signs.keys.filter { it.startsWith("other:") && '+' !in it }.toSet())
        for (sign in signs.values) for (path in listOfNotNull(sign.path, sign.detail)) {
            assertFalse(androidx.compose.ui.graphics.vector.PathParser().parsePathString(path).toPath().isEmpty)
        }
        val mix = app.autplay.application.recommendation.HomeWheelMix("hip_hop", null, setOf("a", "b"), durationMs = 3_600_000L)
        assertEquals("genre:hip_hop", signs.signFor("hip_hop", mix)?.key)
        val electronic = mix.copy(genre = "electronic", pulseKeys = electronicPairs)
        assertEquals("genre:electronic", signs.signFor("electronic", electronic)?.key)
        for (pair in electronicPairs) {
            assertEquals(pair, signs.signFor("electronic", electronic.copy(pulseKeys = setOf(pair)))?.key)
        }
        val cards = listOf("energy", "running", "rock")
        val evidence = setOf("energy+running+genre:rock")
        val symbols = signs.wheelSymbols(cards, cards.associateWith { mix.copy(genre = it, pulseKeys = evidence) })
        assertEquals(3, symbols.values.toSet().size)
        assertEquals("energy+running+genre:rock", symbols["rock"]?.key)
        val triple = setOf("dreamy+meditation+genre:hip_hop")
        assertEquals("dreamy+meditation+genre:hip_hop", signs.signFor("hip_hop", mix.copy(pulseKeys = triple))?.key)
        assertEquals("calm+sleep", signs.signFor("sleep", mix.copy(genre = "sleep", pulseKeys = setOf("calm+sleep")))?.key)
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun pendingSkipAllowsPauseButKeepsTheOldTrackProtectedFromLikes() {
        var skips = 0
        var pauses = 0
        composeRule.setContent {
            AutPlayTheme {
                HomePlaybackHero(
                    state = HomePlaybackHeroUiState("first", "First", "Artist", true, true, false),
                    localMode = true, onOpenPlayer = {}, onPlayTrack = {},
                    onTogglePlayPause = { pauses++ }, onLike = { error("Stale like") },
                    swipeTargets = HomeSwipeTargets(next = HomeSwipeTarget("next", "next", "Next", "Artist")),
                    onNext = { skips++ },
                )
            }
        }
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("home-track-carousel").performTouchInput { swipeLeft() }
        composeRule.mainClock.advanceTimeBy(32)
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_like)).assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_pause)).performClick()
        composeRule.runOnIdle {
            assertEquals(1, skips)
            assertEquals(1, pauses)
        }
    }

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
    fun progressFillsOneStableTransportAcrossPlayAndPause() {
        val position = mutableLongStateOf(0L)
        val playing = mutableStateOf(false)
        val duration = 120_000L
        composeRule.setContent {
            AutPlayTheme(interfaceAnimationsEnabled = false) {
                HomePlaybackHero(
                    state = HomePlaybackHeroUiState(
                        trackId = "track", title = "A long song title that should keep its width", artist = "Artist",
                        isPlaying = playing.value, hasActivePlayback = true, liked = false,
                    ),
                    localMode = true,
                    onOpenPlayer = {}, onPlayTrack = {}, onTogglePlayPause = { playing.value = !playing.value }, onLike = {},
                    playerState = PlaybackPresentationState(
                        mediaId = "entry", positionMs = position.longValue, durationMs = duration,
                    ),
                )
            }
        }
        val transport = composeRule.onNodeWithTag("home-transport")
        val title = composeRule.onNodeWithTag("home-track-title")
        val titleBounds = title.getUnclippedBoundsInRoot()
        val empty = transport.captureToImage().asAndroidBitmap()
        // Between the 48 dp button and the title padding. A detached pill starts at 55 dp.
        val start = with(composeRule.density) { 51.dp.roundToPx() }
        val end = empty.width - 1 - start
        val row = empty.height / 4
        composeRule.runOnIdle { position.longValue = duration / 4 }
        val quarter = transport.captureToImage().asAndroidBitmap()
        assertNotEquals(empty.getPixel(start, row), quarter.getPixel(start, row))
        assertEquals(empty.getPixel(end, row), quarter.getPixel(end, row))

        // The native ripple is independent of the app's animation setting and the Compose clock.
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_play))
            .performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(titleBounds, title.getUnclippedBoundsInRoot())
        val playingQuarter = transport.captureToImage().asAndroidBitmap()
        assertEquals(quarter.getPixel(start, row), playingQuarter.getPixel(start, row))
        assertEquals(quarter.getPixel(end, row), playingQuarter.getPixel(end, row))
        composeRule.runOnIdle { position.longValue = duration }
        val full = transport.captureToImage().asAndroidBitmap()
        assertNotEquals(empty.getPixel(end, row), full.getPixel(end, row))
        assertEquals(empty.getPixel(0, 0), full.getPixel(0, 0))
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_pause)).performClick()
        assertEquals(titleBounds, title.getUnclippedBoundsInRoot())
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_play)).assertIsDisplayed()
    }

    @Test
    fun transportDropsSeparateAndReverseWithoutMovingTheControls() {
        org.junit.Assume.assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        val playing = mutableStateOf(false)
        val palette = mutableStateOf(app.autplay.ui.player.ArtworkPalette(Color.White, Color.White))
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            AutPlayTheme {
                Box(Modifier.width(290.dp).background(Color.Black)) {
                    HomeTransport(playing.value, .5f, palette) {
                        Box(Modifier.size(50.dp).testTag("fixed-target"))
                    }
                }
            }
        }
        val bar = composeRule.onNodeWithTag("home-transport")
        val target = composeRule.onNodeWithTag("fixed-target")
        val bounds = target.getUnclippedBoundsInRoot()
        fun frame() = bar.captureToImage().asAndroidBitmap()
        val paused = frame()
        val x = with(composeRule.density) { 20.dp.roundToPx() }
        val y = paused.height / 2
        composeRule.runOnIdle { playing.value = true }
        composeRule.mainClock.advanceTimeBy(300)
        val opening = frame()
        // The progress fill has moved inward while the left drop is still visible.
        assertNotEquals(paused.getPixel(x, y), opening.getPixel(x, y))
        assertNotEquals(android.graphics.Color.BLACK, opening.getPixel(x, y))
        assertEquals(bounds, target.getUnclippedBoundsInRoot())
        composeRule.runOnIdle { playing.value = false }
        composeRule.mainClock.advanceTimeBy(800)
        assertTrue(paused.sameAs(frame()))
        composeRule.runOnIdle { playing.value = true }
        composeRule.mainClock.advanceTimeBy(800)
        val detached = frame()
        assertEquals(android.graphics.Color.BLACK, detached.getPixel(x, y))
        assertNotEquals(android.graphics.Color.BLACK, detached.getPixel(paused.width / 3, y))
        assertEquals(bounds, target.getUnclippedBoundsInRoot())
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
