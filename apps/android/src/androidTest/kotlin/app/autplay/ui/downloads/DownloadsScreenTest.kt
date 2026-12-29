package app.autplay.ui.downloads

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import app.autplay.application.download.DownloadIntentPresentation
import app.autplay.download.ArtistDownloadTarget
import app.autplay.ui.AutPlayTheme
import app.autplay.work.CatalogDownloadProgress
import app.autplay.R
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DownloadsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun inlineStatusMatchesTheTransferAndUnknownSizeCanStayStatic() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = mutableStateOf("REQUESTED")
        compose.setContent {
            AutPlayTheme(interfaceAnimationsEnabled = false) {
                CompositionLocalProvider(LocalTrackDownloads provides mapOf(
                    "song" to DownloadIntentPresentation("transfer", "song", state.value)
                )) {
                    InlineTrackDownload("song", savedLocally = false) { error("Already pending") }
                }
            }
        }
        for ((phase, label) in listOf(
            "REQUESTED" to R.string.download_state_requested,
            "QUEUED" to R.string.download_state_queued,
            "DOWNLOADING" to R.string.download_state_downloading,
            "PAUSED" to R.string.download_state_paused,
            "COMPLETED" to R.string.music_saved_offline,
        )) {
            compose.runOnIdle { state.value = phase }
            val button = compose.onNodeWithContentDescription(context.getString(label))
            button.assertIsNotEnabled()
            val range = SemanticsProperties.ProgressBarRangeInfo
            if (phase == "DOWNLOADING") {
                compose.onNode(
                    SemanticsMatcher.expectValue(range, ProgressBarRangeInfo.Indeterminate),
                    useUnmergedTree = true,
                ).assertExists()
            } else {
                compose.onNode(SemanticsMatcher.keyIsDefined(range), useUnmergedTree = true).assertDoesNotExist()
            }
            val first = button.captureToImage().asAndroidBitmap()
            compose.mainClock.advanceTimeBy(300)
            org.junit.Assert.assertTrue(first.sameAs(button.captureToImage().asAndroidBitmap()))
        }
        compose.runOnIdle { state.value = "FAILED" }
        compose.onNodeWithContentDescription(context.getString(R.string.download_retry_inline)).assertExists()
    }

    @Test fun downloadArcRespectsSystemMotionBetweenMeasuredUpdates() {
        val measured = mutableDoubleStateOf(.25)
        compose.mainClock.autoAdvance = false
        compose.setContent { AutPlayTheme {
            DownloadProgressRing(measured.doubleValue, Modifier.size(100.dp).testTag("ring"), showPercent = false)
        } }
        fun checkArc(filled: List<Double>, empty: List<Double>) {
            val pixels = compose.onNodeWithTag("ring").captureToImage().toPixelMap()
            fun sample(position: Double): androidx.compose.ui.graphics.Color {
                val angle = position * 2 * Math.PI
                val radius = pixels.width * .485
                return pixels[(pixels.width / 2.0 + radius * Math.sin(angle)).toInt(),
                    (pixels.height / 2.0 - radius * Math.cos(angle)).toInt()]
            }
            val fill = sample(.05)
            val track = sample(.94)
            org.junit.Assert.assertNotEquals(fill, track)
            filled.forEach { assertEquals("Gap at $it", fill, sample(it)) }
            empty.forEach { assertEquals("Fill beyond the measured arc at $it", track, sample(it)) }
        }
        checkArc(listOf(.10, .20), listOf(.30, .60))
        compose.runOnIdle { measured.doubleValue = .75 }
        compose.mainClock.advanceTimeBy(200)
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            checkArc(listOf(.10, .20, .35), listOf(.60, .70))
        } else {
            // With system motion disabled the first update must already show all received bytes.
            checkArc((1..7).map { it / 10.0 }, listOf(.80, .90))
        }
        compose.mainClock.advanceTimeBy(450)
        checkArc((1..7).map { it / 10.0 }, listOf(.80, .90))
    }

    @Test fun allCoarseStatesRenderTogetherAndActionsUseIntentIdentity() {
        var action: String? = null
        val downloads = listOf(
            row("requested", "REQUESTED"),
            row("queued", "QUEUED"),
            row("downloading", "DOWNLOADING"),
            row("paused", "PAUSED"),
            row("completed", "COMPLETED"),
            row("failed", "FAILED", "NETWORK"),
            row("cancelled", "CANCELLED"),
        )
        compose.setContent {
            AutPlayTheme {
                DownloadsScreen(
                    downloads = downloads,
                    pendingIntentId = null,
                    canDownloadSelected = false,
                    actions = DownloadsUiActions(
                        play = { action = "play:${it.stableId}" },
                        cancel = { action = "cancel:${it.stableId}" },
                        retry = { action = "retry:${it.stableId}" },
                    ),
                    contentPadding = PaddingValues(),
                )
            }
        }

        downloads.forEach { download ->
            compose.onNodeWithTag("downloads-list")
                .performScrollToNode(hasTestTag("download-${download.stableId}"))
            compose.onNodeWithTag("download-${download.stableId}").assertExists()
        }
        compose.onNodeWithTag("downloads-list")
            .performScrollToNode(hasTestTag("download-play-completed"))
        compose.onNodeWithTag("download-play-completed").performClick()
        compose.runOnIdle { assertEquals("play:completed", action) }
        compose.onNodeWithTag("downloads-list")
            .performScrollToNode(hasTestTag("download-retry-failed"))
        compose.onNodeWithTag("download-retry-failed").performClick()
        compose.runOnIdle { assertEquals("retry:failed", action) }
        compose.onNodeWithTag("downloads-list")
            .performScrollToNode(hasTestTag("download-cancel-downloading"))
        compose.onNodeWithTag("download-cancel-downloading").performClick()
        compose.runOnIdle { assertEquals("cancel:downloading", action) }
    }

    @Test fun compactTrackKeepsActionBesideTextAtNormalAndLargeFontSizes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val large = mutableStateOf(false)
        val selected = mutableStateOf(false)
        val download = row("one", "PAUSED")
        var saved = false
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, if (large.value) 2f else 1f)) {
                AutPlayTheme(interfaceAnimationsEnabled = false) {
                    Box(Modifier.width(320.dp)) {
                        DownloadsScreen(
                            downloads = listOf(download), pendingIntentId = download.stableId,
                            canDownloadSelected = selected.value, actions = DownloadsUiActions(downloadSelected = { saved = true }),
                            contentPadding = PaddingValues(),
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag("download-selected").assertDoesNotExist()
        for (enlarged in listOf(false, true)) {
            compose.runOnIdle { large.value = enlarged }
            val bounds = compose.onNodeWithTag("download-one").getUnclippedBoundsInRoot()
            val cancel = compose.onNodeWithTag("download-cancel-one")
            cancel.assertIsDisplayed().assertIsNotEnabled().assertContentDescriptionEquals(context.getString(R.string.action_cancel))
                .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            val action = cancel.getUnclippedBoundsInRoot()
            val title = compose.onNodeWithText("Track one").getUnclippedBoundsInRoot()
            val status = compose.onNodeWithText(context.getString(R.string.download_state_paused)).getUnclippedBoundsInRoot()
            assertTrue(action.left >= title.right && action.left >= status.right && action.right <= bounds.right)
            assertTrue(action.top < status.bottom && action.bottom > title.top)
            if (!enlarged) assertTrue(bounds.height <= 110.dp)
        }
        compose.runOnIdle { selected.value = true }
        compose.onNodeWithTag("download-selected").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(saved) }
    }

    @Test fun artistDownloadPauseResumeAndCancelUseTheSameOperation() {
        val target = ArtistDownloadTarget("discography-operation", "artist-id", "Test Artist", true, paused = false)
        val running = ActiveArtistDownload(target, false, CatalogDownloadProgress("downloading", 12, 3, 5, 1),
            waitReason = "music_search_rate_limit")
        val active = mutableStateOf<ActiveArtistDownload?>(running)
        val actions = mutableListOf<Pair<String, ArtistDownloadCommand>>()
        compose.setContent {
            AutPlayTheme {
                DownloadsScreen(
                    downloads = emptyList(), pendingIntentId = null, canDownloadSelected = false,
                    actions = DownloadsUiActions(controlArtist = { selected, command ->
                        actions += selected.operationId to command
                        active.value = when (command) {
                            ArtistDownloadCommand.Pause -> running.copy(target = target.copy(paused = true), running = false)
                            ArtistDownloadCommand.Resume -> running
                            ArtistDownloadCommand.Cancel -> null
                        }
                    }), contentPadding = PaddingValues(), activeArtistDownloads = listOfNotNull(active.value),
                )
            }
        }

        val waitingLabel = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.download_catalog_wait_limit)
        compose.onNodeWithText(waitingLabel).assertExists()
        compose.onNodeWithTag("discography-pause-${target.operationId}").performClick()
        compose.onNodeWithText(waitingLabel).assertDoesNotExist()
        compose.onNodeWithTag("discography-resume-${target.operationId}").performClick()
        compose.onNodeWithTag("discography-cancel-${target.operationId}").performClick()
        compose.onNodeWithTag("discography-cancel-${target.operationId}").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(ArtistDownloadCommand.Pause, ArtistDownloadCommand.Resume, ArtistDownloadCommand.Cancel)
                .map { target.operationId to it }, actions)
        }
    }

    private fun row(id: String, state: String, failure: String? = null) = DownloadIntentPresentation(
        stableId = id,
        localUserTrackRefId = "track-$id",
        state = state,
        title = "Track $id",
        artist = "Artist",
        failureCode = failure,
    )
}
