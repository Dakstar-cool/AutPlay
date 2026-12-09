package app.autplay.ui

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.library.CoreAlbumTrackIdentity
import app.autplay.application.library.CoreReleaseDetail
import app.autplay.application.library.CoreReleaseDetailTrack
import app.autplay.application.server.*
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AlbumTracklistScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun centersRequestedTrackAndUpdatesPlayingRowWithoutScrolling() {
        val tracks = List(36) { index ->
            CoreReleaseDetailTrack("row-$index", "rec-$index", 1, index + 1, null,
                "Track $index", "Artist", 180_000, "track-$index")
        }
        val album = CoreReleaseDetail("album", null, "Album", "Artist", null, null, null, tracks)
        var current by mutableStateOf(CoreAlbumTrackIdentity("track-19"))
        var focus by mutableStateOf<CoreAlbumTrackIdentity?>(current)
        val focused = { index: Int -> compose.onNodeWithTag("album-track-row-$index") }
        val list = compose.onNodeWithTag("collection-details")
        val currentLabel = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.album_current_track)
        val active = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, currentLabel)
        compose.setContent {
            AutPlayTheme {
                CoreProductDetailScreen(
                    CoreProductDetailUiState(DetailTarget(DetailKind.Release, "album"), release = album,
                        playingAlbumTrack = current, albumFocusTrack = focus),
                    onPlayReleaseEntry = { row ->
                        focus = null
                        current = CoreAlbumTrackIdentity(requireNotNull(tracks.single { it.localReleaseTrackId == row }.localUserTrackRefId))
                    },
                )
            }
        }
        fun assertCentered(index: Int) {
            val row = focused(index)
            row.assertIsDisplayed()
            val viewport = list.getUnclippedBoundsInRoot()
            val bounds = row.getUnclippedBoundsInRoot()
            val middle = (viewport.top.value + viewport.bottom.value) / 2f
            val rowCenter = (bounds.top.value + bounds.bottom.value) / 2f
            assertTrue("Expected track $index near $middle but found $rowCenter", kotlin.math.abs(rowCenter - middle) <= 8f)
        }
        assertCentered(19)
        focused(19).assert(active)
        val position = focused(20).getUnclippedBoundsInRoot()
        focused(20).performClick()
        list.assertIsDisplayed()
        focused(19).assert(!active)
        focused(20).assert(active)
        assertEquals(position, focused(20).getUnclippedBoundsInRoot())

        compose.runOnIdle { focus = CoreAlbumTrackIdentity("track-35") }
        assertCentered(35)
        compose.runOnIdle { focus = CoreAlbumTrackIdentity("track-0") }
        assertCentered(0)
    }

    @Test fun showsThePrintedTrackNumberUnderTheSecondDiscHeading() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val edition = AlbumTracklist(AlbumEditionChoice("musicbrainz", "example", ""), listOf(
            AlbumPosition("1", 1, "First", null, null, null, true),
            AlbumPosition("1", 2, "Second", null, null, null, null)))
        compose.setContent { AutPlayTheme {
            LazyColumn { albumTracklistItems(AlbumTracklistState(result = edition), emptyMap(),
                "Album artist", {}, {}) }
        } }
        compose.onNodeWithText(context.getString(R.string.album_disc_heading, 2)).assertIsDisplayed()
        val number = compose.onNode(
            hasContentDescription(context.getString(R.string.album_printed_position, "1")) and
                hasAnyAncestor(hasTestTag("edition-position-1")),
            useUnmergedTree = true,
        )
        number.assertIsDisplayed()
        val title = compose.onNodeWithText("Second", useUnmergedTree = true)
        org.junit.Assert.assertTrue(number.fetchSemanticsNode().boundsInRoot.right <= title.fetchSemanticsNode().boundsInRoot.left)
    }

    @Test fun fullEditionShowsMissingTrackAndKeepsLocalPlayback() {
        val edition = AlbumTracklist(AlbumEditionChoice("discogs", "123", ""), listOf(
            AlbumPosition("A1", null, "Song", "Artist", 180000, "recording", true),
            AlbumPosition("B1", null, "Bonus", "Guest", null, null, null)))
        val local = CoreReleaseDetail("album", null, "Album", "Artist", null, null, null, listOf(
            CoreReleaseDetailTrack("first", "rec", 1, 1, "A1", "Song", "Artist", 180000, "local", "recording")))
        var played: String? = null
        compose.setContent { AutPlayTheme {
            CoreProductDetailScreen(CoreProductDetailUiState(DetailTarget(DetailKind.Release, "album"),
                release = local, albumTracklist = AlbumTracklistState(result = edition), collectionLiked = false), onPlayTrack = { played = it })
        } }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val playLabel = context.getString(R.string.detail_collection_listen)
        val likeLabel = context.getString(R.string.action_like)
        compose.onNodeWithContentDescription(playLabel).assertHasClickAction()
        compose.onNodeWithContentDescription(likeLabel).assertHasClickAction()
        compose.onNodeWithText(playLabel).assertDoesNotExist()
        compose.onNodeWithText(likeLabel).assertDoesNotExist()
        val list = compose.onNodeWithTag("collection-details")
        list.performScrollToNode(hasTestTag("edition-position-0"))
        compose.onNodeWithTag("edition-position-0").performClick()
        compose.runOnIdle { assertEquals("local", played) }
        list.performScrollToNode(hasTestTag("edition-position-1"))
        compose.onNodeWithContentDescription(context.getString(R.string.album_printed_position, "B1"),
            useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.album_vault_unknown), useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Bonus", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("album-track-first").assertDoesNotExist()
    }
}
