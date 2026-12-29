package app.autplay.ui.playlist

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import app.autplay.application.library.CorePlaylistDetail
import app.autplay.application.library.CorePlaylistDetailEntry
import app.autplay.ui.AutPlayTheme
import app.autplay.ui.CoreProductDetailScreen
import app.autplay.ui.CoreProductDetailUiState
import app.autplay.ui.LocalInterfaceAnimationsEnabled
import app.autplay.ui.LocalSystemAnimationsEnabled
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PlaylistSwipeBackTest {
    @get:Rule val compose = createComposeRule()
    private var exits = 0
    private val played = mutableListOf<String>()
    private val moves = mutableListOf<String>()

    private fun show(count: Int, appMotion: Boolean = true, systemMotion: Boolean = true, fontScale: Float = 1f) {
        val detail = CorePlaylistDetail("list", "Playlist", null, "MANUAL", List(count) {
            CorePlaylistDetailEntry("item-$it", "ref-$it", "Song $it", "Artist", null, false)
        })
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp))) {
                AutPlayTheme {
                    CompositionLocalProvider(
                        LocalDensity provides Density(LocalDensity.current.density, fontScale),
                        LocalInterfaceAnimationsEnabled provides appMotion,
                        LocalSystemAnimationsEnabled provides systemMotion,
                    ) {
                        CoreProductDetailScreen(CoreProductDetailUiState(target = null, playlist = detail),
                            onPlayPlaylistEntry = { played += it },
                            manualPlaylistActions = ManualPlaylistActions(moveEntryBefore = { id, _ -> moves += id }),
                            onPlaylistBack = { exits++ })
                    }
                }
            }
        }
    }

    @Test fun scrollingEvenASlightlyOffsetHeaderToTheTopNeedsAnotherSwipe() {
        show(60)
        val list = compose.onNodeWithTag("collection-details")
        fun position() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 60f) }
        assertTrue(position() > 0f)
        list.performTouchInput { swipeDown() }
        assertEquals(0f, position(), 0.01f)
        compose.runOnIdle { assertEquals(0, exits) }
        list.performTouchInput { swipeDown() }
        compose.runOnIdle { assertEquals(1, exits) }
    }

    @Test fun shortPlaylistRespondsOnBlankSpaceAndCancelsWithoutPlaying() {
        show(1, appMotion = false)
        val list = compose.onNodeWithTag("collection-details")
        assertEquals(0f, list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 0f)
        list.performTouchInput {
            down(center)
            moveBy(Offset(0f, height * .2f))
            moveTo(center)
            up()
        }
        list.performTouchInput { swipeLeft() }
        list.performTouchInput {
            down(center)
            moveBy(Offset(0f, height * .2f))
            cancel()
        }
        compose.runOnIdle { assertEquals(0, exits) }
        list.performTouchInput { swipeDown(startY = height * .77f, endY = height * .96f) }
        compose.runOnIdle { assertEquals(1, exits); assertTrue(played.isEmpty()) }
    }

    @Test fun largeTextAndReorderingKeepIndependentActionsWhenSystemMotionIsOff() {
        show(2, systemMotion = false, fontScale = 2f)
        compose.onNodeWithTag("playlist-entry-item-0").assertHasClickAction().performClick()
        compose.onNodeWithTag("playlist-actions").performClick()
        compose.onNodeWithTag("playlist-toggle-edit").performClick()
        val grip = compose.onNodeWithTag("playlist-drag-item-0")
        grip.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        assertTrue(grip.fetchSemanticsNode().config[SemanticsActions.CustomActions].isNotEmpty())
        val next = compose.onNodeWithTag("playlist-drag-item-1")
        val distance = next.fetchSemanticsNode().boundsInRoot.center.y - grip.fetchSemanticsNode().boundsInRoot.center.y
        grip.performTouchInput {
            down(center)
            moveBy(Offset(0f, distance + 12f))
            up()
        }
        val list = compose.onNodeWithTag("collection-details")
        list.performTouchInput { swipeDown() }
        compose.runOnIdle {
            assertEquals(listOf("item-0"), played)
            assertEquals(listOf("item-0"), moves)
            assertEquals(0, exits)
        }
        compose.onNodeWithTag("playlist-toggle-edit").performClick()
        list.performTouchInput { swipeDown() }
        compose.runOnIdle { assertEquals(1, exits) }
    }
}
