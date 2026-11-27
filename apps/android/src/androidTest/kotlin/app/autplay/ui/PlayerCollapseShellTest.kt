package app.autplay.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.ui.player.NowPlayingScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PlayerCollapseShellTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun phonePanelReachesTheRealMiniPlayerBeforeNavigation() = verifyAlignment(390, UiWidthClass.Compact)
    @Test fun tabletPanelReachesTheRealMiniPlayerBeforeNavigation() = verifyAlignment(900, UiWidthClass.Expanded)

    private fun verifyAlignment(widthDp: Int, expectedWidthClass: UiWidthClass) {
        var miniTopPx = Float.NaN
        var density = 1f
        var current: UiDestination = UiDestination.NowPlaying
        var currentWidthClass: UiWidthClass? = null
        compose.setContent {
            var selected by remember { mutableStateOf<UiDestination>(UiDestination.NowPlaying) }
            current = selected
            // ForcedSize fits the full layout on a phone; requiredSize centers/clips an oversized child.
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(widthDp.dp, 600.dp))) {
                density = LocalDensity.current.density
                AutPlayTheme {
                    AutPlayAdaptiveShell(
                        modifier = Modifier.testTag("adaptive-shell"),
                        selectedDestination = selected,
                        onDestinationSelected = { selected = it },
                        playerReturnDestination = UiDestination.Library,
                        canNavigateBack = true,
                        onNavigateBack = { selected = UiDestination.Library },
                        nowPlayingBar = {
                            Box(Modifier.fillMaxWidth().height(80.dp).onGloballyPositioned {
                                miniTopPx = it.positionInRoot().y
                            }) { Text("mini-target") }
                        },
                    ) { destination, padding, widthClass ->
                        currentWidthClass = widthClass
                        if (destination == UiDestination.NowPlaying) {
                            NowPlayingScreen(
                                state = PlaybackPresentationState(mediaId = "fixture", title = "Fixture track"),
                                onTogglePlayPause = {}, onToggleShuffle = {}, onCycleRepeat = {},
                                onSeekBegin = {}, onSeekUpdate = {}, onSeekCommit = {},
                                onLike = {}, onDislike = {}, feedbackEnabled = true,
                                onObservingChanged = {}, modifier = Modifier.padding(padding),
                            )
                        } else Text("collapsed")
                    }
                }
            }
        }
        compose.waitForIdle()
        val stationaryBounds = compose.onNodeWithTag("now-playing-panel").getUnclippedBoundsInRoot()
        val shellBounds = compose.onNodeWithTag("adaptive-shell").getUnclippedBoundsInRoot()
        assertEquals(shellBounds.left, stationaryBounds.left)
        assertEquals(shellBounds.right, stationaryBounds.right)
        compose.runOnIdle { assertEquals(expectedWidthClass, currentWidthClass) }
        val stationaryTop = stationaryBounds.top.value * density
        val expectedMiniTop = miniTopPx
        assertTrue(expectedMiniTop > stationaryTop)
        compose.onNodeWithTag("player-collapse-header").performTouchInput {
            down(center)
            moveBy(Offset(0f, expectedMiniTop - stationaryTop + 100f), delayMillis = 500)
        }
        compose.waitForIdle()
        val heldTop = compose.onNodeWithTag("now-playing-panel").getUnclippedBoundsInRoot().top.value * density
        assertEquals(expectedMiniTop, heldTop, 2f)
        compose.runOnIdle { assertEquals(UiDestination.NowPlaying, current) }
        saveScreenshot("player-shell-held-$widthDp.png")
        compose.onNodeWithTag("player-collapse-header").performTouchInput { cancel() }
        compose.waitForIdle()
        compose.onNodeWithContentDescription(context.getString(R.string.player_collapse)).assertIsDisplayed().performClick()
        compose.onNodeWithText("collapsed").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(UiDestination.Library, current)
            assertEquals(expectedWidthClass, currentWidthClass)
            assertEquals(expectedMiniTop, miniTopPx, 2f)
        }
    }

    private fun saveScreenshot(name: String) {
        val screenshot = compose.onNodeWithTag("adaptive-shell").captureToImage().asAndroidBitmap()
        java.io.File(context.cacheDir, name).outputStream().use {
            check(screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }
}
