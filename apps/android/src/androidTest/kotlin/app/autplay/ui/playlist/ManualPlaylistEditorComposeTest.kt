package app.autplay.ui.playlist

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.library.CorePlaylistDetail
import app.autplay.application.library.CorePlaylistDetailEntry
import app.autplay.ui.AutPlayTheme
import app.autplay.ui.CoreProductDetailScreen
import app.autplay.ui.CoreProductDetailUiState
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ManualPlaylistEditorComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun chooserMarksOnlyContainingPlaylistsAndMakesRepeatingExplicit() {
        val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
        val membership = MutableStateFlow(setOf("already"))
        val additions = mutableListOf<Pair<String, String>>()
        val text = ManualPlaylistText(add = "Add track")
        val actions = ManualPlaylistActions(
            containingPlaylists = { membership },
            trackTitle = { "Current track" },
            addTrack = { playlistId, trackId -> additions += playlistId to trackId },
        )
        composeRule.setContent {
            AutPlayTheme {
                AddTrackToPlaylistDialog(
                    "track", listOf(ManualPlaylistUi("already", "First"), ManualPlaylistUi("new", "Second")),
                    actions, onDismiss = {}, text = text,
                )
            }
        }
        val marked = hasText(resources.getString(R.string.playlist_already_contains_track))
        val first = hasTestTag("playlist-target-already")
        val second = hasTestTag("playlist-target-new")
        composeRule.onNodeWithText("Current track").assertIsDisplayed()
        composeRule.onNode(marked and hasAnyAncestor(first), useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNode(marked and hasAnyAncestor(second), useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNode(second).performClick()
        composeRule.onNodeWithText(text.add).assertIsEnabled()
        composeRule.runOnIdle { membership.value = setOf("already", "new") }
        val addAgain = composeRule.onNodeWithText(resources.getString(R.string.playlist_add_again))
        addAgain.assertIsEnabled().performClick()
        addAgain.assertIsNotEnabled()
        composeRule.runOnIdle { assertEquals(listOf("new" to "track"), additions) }
    }

    @Test
    fun hubOpensExactExistingPlaylistFromBoundedList() {
        val opened = AtomicReference<String?>()
        val playlists = (0 until 200).map { index ->
            ManualPlaylistUi("playlist-$index", "Playlist $index")
        }
        composeRule.setContent {
            AutPlayTheme {
                ManualPlaylistHub(
                    playlists = playlists,
                    selectedTrackRefId = null,
                    actions = ManualPlaylistActions(),
                    onOpenPlaylist = opened::set,
                )
            }
        }

        composeRule.onNodeWithTag("playlist-hub-list")
            .performScrollToNode(hasTestTag("playlist-open-playlist-199"))
        composeRule.onNodeWithTag("playlist-open-playlist-199").performClick()
        assertEquals("playlist-199", opened.get())
    }

    @Test
    fun overflowDeletionNamesThePlaylistAndRequiresConfirmation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val deleted = mutableListOf<String>()
        composeRule.setContent {
            AutPlayTheme {
                CoreProductDetailScreen(CoreProductDetailUiState(target = null,
                    playlist = CorePlaylistDetail("mine", "Night drive", null, "MANUAL", emptyList())),
                    manualPlaylistActions = ManualPlaylistActions(delete = { deleted.add(it) }))
            }
        }
        fun openConfirmation() {
            composeRule.onNodeWithTag("playlist-actions").performClick()
            composeRule.onNodeWithTag("playlist-delete").performClick()
            composeRule.onNode(hasText("Night drive") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        }
        openConfirmation()
        composeRule.onNodeWithText(context.getString(R.string.action_cancel)).performClick()
        composeRule.runOnIdle { assertEquals(emptyList<String>(), deleted) }
        openConfirmation()
        composeRule.onNode(hasText(context.getString(R.string.playlist_delete)) and hasAnyAncestor(isDialog())).performClick()
        composeRule.runOnIdle { assertEquals(listOf("mine"), deleted) }
    }

    @Test
    fun lazilyEditsTheExactEntryAcrossPagesIncludingDuplicates() {
        val entries = (0 until 105).map { index ->
            CorePlaylistDetailEntry("entry-$index", "repeat-${index % 2}", "Track $index", "Artist", null, false)
        }
        val moved = AtomicReference<Pair<String, String?>?>()
        composeRule.setContent {
            val scope = rememberCoroutineScope()
            var rows by remember { mutableStateOf(entries) }
            val removals = remember { PendingPlaylistRemovals(scope, commit = { id ->
                rows = rows.filterNot { it.localPlaylistEntryId == id }
            }, onError = { error("Removal failed") }) }
            AutPlayTheme {
                CoreProductDetailScreen(CoreProductDetailUiState(target = null,
                    playlist = CorePlaylistDetail("large", "Large", null, "MANUAL", rows),
                    pendingPlaylistRemovals = removals),
                    manualPlaylistActions = ManualPlaylistActions(moveEntryBefore = { id, before -> moved.set(id to before) }))
            }
        }

        val list = composeRule.onNodeWithTag("collection-details")
        composeRule.onNodeWithTag("playlist-actions").performClick()
        composeRule.onNodeWithTag("playlist-toggle-edit").performClick()
        list.performScrollToIndex(62)
        composeRule.onNodeWithTag("playlist-entry-entry-63").assertIsDisplayed()
        composeRule.onNodeWithTag("playlist-remove-entry-63").performClick()
        composeRule.onNodeWithTag("playlist-entry-entry-63").assertDoesNotExist()
        composeRule.onNodeWithTag("playlist-entry-entry-65").assertIsDisplayed()
        composeRule.onNodeWithTag("playlist-remove-undo").onChildren().filterToOne(hasClickAction()).performClick()
        composeRule.onNodeWithTag("playlist-entry-entry-63").assertIsDisplayed()

        val handle = composeRule.onNodeWithTag("playlist-drag-entry-63")
        val third = composeRule.onNodeWithTag("playlist-drag-entry-65").fetchSemanticsNode()
        val delta = third.boundsInRoot.center.y - handle.fetchSemanticsNode().boundsInRoot.center.y
        handle.performTouchInput {
            down(center)
            moveBy(Offset(0f, delta + 12f), delayMillis = 16)
            up()
        }
        composeRule.runOnIdle { assertEquals("entry-63" to "entry-66", moved.get()) }
    }
    @Test
    fun savedTrackShowsDownloadStateAndAllowsIndependentLikes() {
        val title = "Long title from the selected playlist track"
        val preference = MutableStateFlow<String?>(null)
        val plays = mutableListOf<String>()
        val likes = mutableListOf<String>()
        val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
        composeRule.setContent {
            AutPlayTheme {
                CoreProductDetailScreen(
                    state = CoreProductDetailUiState(target = null,
                        playlist = CorePlaylistDetail("one", "Playlist", null, "MANUAL",
                            listOf(CorePlaylistDetailEntry("entry", "ref", title, "Artist", null, false))),
                        playlistTrackPreference = { preference },
                        playlistOnDevice = setOf("ref")),
                    onPlayPlaylistEntry = { plays += it },
                    onLike = { id ->
                        likes += id
                        preference.value = if (preference.value == "LIKED") "NEUTRAL" else "LIKED"
                    },
                )
            }
        }
        val playlistRow = hasTestTag("playlist-entry-entry")
        composeRule.onNodeWithTag("collection-details").performScrollToNode(playlistRow)
        composeRule.onNode(hasContentDescription(resources.getString(R.string.music_saved_offline))).assertIsNotEnabled()
        val like = composeRule.onNodeWithTag("playlist-like-entry")
        like.assertIsNotSelected().performClick()
        like.assertIsSelected().performClick()
        like.assertIsNotSelected()
        composeRule.onNode(playlistRow).performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("entry"), plays)
            assertEquals(listOf("ref", "ref"), likes)
        }
    }

    @Test
    fun keepsVisibleEntryAndOffsetWhenSyncInsertsBeforeIt() {
        fun row(index: Int) = CorePlaylistDetailEntry("entry-$index", "repeat", "Track $index", "Artist", null, false)
        val rows = mutableStateOf((0 until 155).map(::row))
        composeRule.setContent {
            AutPlayTheme {
                CoreProductDetailScreen(CoreProductDetailUiState(target = null,
                    playlist = CorePlaylistDetail("sync", "Sync", null, "MANUAL", rows.value)))
            }
        }
        composeRule.onNodeWithTag("collection-details").performScrollToIndex(80)
        val anchor = composeRule.onNodeWithTag("playlist-entry-entry-79")
        val distanceFromTop = anchor.fetchSemanticsNode().boundsInRoot.top
        composeRule.runOnIdle { rows.value = (-4 until 0).map(::row) + rows.value }
        anchor.assertIsDisplayed()
        assertEquals(distanceFromTop, anchor.fetchSemanticsNode().boundsInRoot.top, 1f)
    }
}
