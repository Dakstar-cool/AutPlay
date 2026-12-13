package app.autplay.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width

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

@androidx.compose.runtime.Composable
private fun AlbumTestSurface(content: @androidx.compose.runtime.Composable () -> Unit) {
    AutPlayTheme {
        androidx.compose.material3.Surface(androidx.compose.ui.Modifier.fillMaxSize(), content = content)
    }
}

// The center of a narrow row can be inside the trailing Add button.
internal fun SemanticsNodeInteractionsProvider.tapAlbumTrackCover(tag: String) {
    onNodeWithTag(tag).assertIsEnabled().assertHasClickAction()
    onNodeWithTag("$tag-cover", useUnmergedTree = true)
        .assertIsDisplayed().performTouchInput { click() }
}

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
            AlbumTestSurface {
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
        compose.tapAlbumTrackCover("album-track-row-20")
        list.assertIsDisplayed()
        focused(19).assert(!active)
        focused(20).assert(active)
        assertEquals(position, focused(20).getUnclippedBoundsInRoot())

        compose.runOnIdle { focus = CoreAlbumTrackIdentity("track-35") }
        assertCentered(35)
        compose.runOnIdle { focus = CoreAlbumTrackIdentity("track-0") }
        assertCentered(0)
    }

    @Test fun secondDiscKeepsAccessiblePositionOnCoverWithoutVisibleNumber() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val edition = AlbumTracklist(AlbumEditionChoice("musicbrainz", "example", ""), listOf(
            AlbumPosition("1", 1, "First", null, null, null, true),
            AlbumPosition("1", 2, "Second", null, null, null, null)))
        compose.setContent { AlbumTestSurface {
            CoreProductDetailScreen(CoreProductDetailUiState(
                DetailTarget(DetailKind.CatalogRelease, "example", "Album", "Album artist"),
                albumTracklist = AlbumTracklistState(result = edition)))
        } }
        compose.onNodeWithTag("collection-details").performScrollToNode(hasTestTag("edition-position-1"))
        compose.onNodeWithText(context.getString(R.string.album_disc_heading, 2)).assertIsDisplayed()
        compose.onNodeWithText("1", useUnmergedTree = true).assertDoesNotExist()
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
        compose.setContent { AlbumTestSurface {
            CoreProductDetailScreen(CoreProductDetailUiState(DetailTarget(DetailKind.Release, "album"),
                release = local, albumTracklist = AlbumTracklistState(result = edition), collectionLiked = false), onPlayTrack = { played = it })
        } }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val playLabel = context.getString(R.string.detail_collection_listen)
        val likeLabel = context.getString(R.string.action_like)
        compose.onNodeWithContentDescription(playLabel).assertHasClickAction()
        compose.onNodeWithTag("collection-like").assertContentDescriptionEquals(likeLabel).assertHasClickAction()
        compose.onNodeWithText(playLabel).assertDoesNotExist()
        compose.onNodeWithText(likeLabel).assertDoesNotExist()
        val list = compose.onNodeWithTag("collection-details")
        list.performScrollToNode(hasTestTag("edition-position-0"))
        compose.tapAlbumTrackCover("edition-position-0")
        compose.runOnIdle { assertEquals("local", played) }
        list.performScrollToNode(hasTestTag("edition-position-1"))
        compose.onNodeWithContentDescription(context.getString(R.string.album_printed_position, "B1"),
            useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.album_vault_unknown), useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Bonus", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("album-track-first").assertDoesNotExist()
    }

    @Test fun localAlbumKeepsCenteredHeaderArtworkAndTrackActionsWhenCatalogArrives() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val row = CoreReleaseDetailTrack("first", "rec", 1, 1, "1", "Полярный день", "Север", 192000, "local", "recording")
        val local = CoreReleaseDetail("album", null, "За горизонтом", "Север", "2024-06-08", null, null, listOf(row))
        val online = AlbumTracklist(AlbumEditionChoice("musicbrainz", "example", ""), listOf(
            AlbumPosition("1", 1, "Полярный день", null, 192000, "recording", true),
            AlbumPosition("2", 1, "Бонус", "Север", 196000, null, false),
        ))
        var tracklist by mutableStateOf(AlbumTracklistState(loading = true))
        var albumLiked by mutableStateOf(false)
        compose.setContent { AlbumTestSurface {
            CoreProductDetailScreen(CoreProductDetailUiState(DetailTarget(DetailKind.Release, "album"),
                release = local, albumTracklist = tracklist, collectionLiked = albumLiked,
                setCollectionLiked = { albumLiked = it }, playlistOnDevice = setOf("local")))
        } }
        val list = compose.onNodeWithTag("collection-details")
        val cover = compose.onNodeWithTag("collection-artwork")
        val artwork = cover.getUnclippedBoundsInRoot()
        val bounds = list.getUnclippedBoundsInRoot()
        assertTrue(kotlin.math.abs(artwork.left.value + artwork.right.value - bounds.left.value - bounds.right.value) <= 2f)
        assertTrue(artwork.width.value > 140f)
        assertEquals(artwork.width.value, artwork.height.value, 1f)
        assertTrue(compose.onNodeWithTag("album-actions").getUnclippedBoundsInRoot().left >= artwork.right)
        assertTrue(compose.onNodeWithText("За горизонтом").getUnclippedBoundsInRoot().top > artwork.bottom)
        compose.onNodeWithText("2024", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("collection-like").performClick().assertIsSelected()
        compose.onNodeWithText(context.getString(R.string.music_share_album)).assertDoesNotExist()
        fun verify(tag: String) {
            list.performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag("$tag-cover", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithTag("$tag-like").assertIsEnabled()
            compose.onNodeWithTag("$tag-add").assertIsEnabled()
            compose.onNodeWithText("3:12", useUnmergedTree = true).assertIsDisplayed()
            compose.onNode(hasText("Север") and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).assertIsDisplayed()
            compose.onNode(hasContentDescription(context.getString(R.string.music_saved_offline)) and
                hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).assertIsNotEnabled()
            list.performScrollToIndex(0)
            assertEquals(artwork, cover.getUnclippedBoundsInRoot())
        }
        verify("album-track-first")
        app.autplay.saveUiScreenshot("album-local-before")
        compose.runOnIdle { tracklist = AlbumTracklistState(result = online) }
        verify("edition-position-0")
        compose.onNodeWithTag("album-track-first").assertDoesNotExist()
        app.autplay.saveUiScreenshot("album-local-after")
        compose.onNodeWithTag("album-actions").performClick()
        compose.onNodeWithText(context.getString(R.string.music_share_album)).performClick()
        compose.onNodeWithText(context.getString(R.string.music_share_notice)).assertIsDisplayed()
    }

    @Test fun catalogEditionPlaysChosenDiscAndUsesExactTrackForDownloadAndLike() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val edition = AlbumTracklist(AlbumEditionChoice("musicbrainz", "edition", ""), listOf(
            AlbumPosition("1", 1, "До рассвета", null, 180000, "one", true),
            AlbumPosition("1", 2, "Свет", "Полюс", 210000, "two", true),
            AlbumPosition("2", 2, "Бонус", null, null, "missing", false),
        ))
        val preference = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
        val observe: (String) -> kotlinx.coroutines.flow.Flow<String?> = {
            if (it == "track-two") preference else kotlinx.coroutines.flow.flowOf(null)
        }
        var played: Int? = null
        var downloaded: String? = null
        var liked: String? = null
        var resolved: String? = null
        var refs by mutableStateOf(mapOf("two" to "track-two"))
        val playback = app.autplay.AlbumPlaybackActions({}, { played = it }) {
            resolved = it.recording
            refs = refs + ("one" to "track-one")
            "track-one"
        }
        compose.setContent { AlbumTestSurface {
            CoreProductDetailScreen(CoreProductDetailUiState(
                DetailTarget(DetailKind.CatalogRelease, "edition", "Солнцестояние", "Север", "2025-01"),
                albumTracklist = AlbumTracklistState(result = edition, recordingRefs = refs), albumPlayback = playback,
                playlistTrackPreference = observe, playlistCanDownload = true, collectionLiked = false,
                playingAlbumTrack = CoreAlbumTrackIdentity("track-two", serverRecordingId = "two")),
                onLike = { liked = it; preference.value = "LIKED" }, onDownload = { downloaded = it })
        } }
        val list = compose.onNodeWithTag("collection-details")
        compose.onNodeWithText("2025", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("collection-listen").assertIsEnabled()
        app.autplay.saveUiScreenshot("album-catalog")
        list.performScrollToNode(hasTestTag("edition-position-0"))
        compose.onNodeWithTag("edition-position-0-like").performClick()
        compose.runOnIdle {
            assertEquals("one", resolved)
            assertEquals("track-one", liked)
            preference.value = null
        }
        list.performScrollToNode(hasTestTag("edition-position-1"))
        val tag = "edition-position-1"
        compose.onNodeWithTag(tag).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
            context.getString(R.string.album_current_track)))
        compose.tapAlbumTrackCover(tag)
        compose.onNode(hasContentDescription(context.getString(R.string.action_download)) and
            hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).performClick()
        compose.onNodeWithTag("$tag-like").performClick().assertIsSelected()
        compose.runOnIdle {
            assertEquals(1, played)
            assertEquals("track-two", downloaded)
            assertEquals("track-two", liked)
        }
        list.performScrollToNode(hasTestTag("edition-position-2"))
        compose.onNodeWithTag("edition-position-2").assertIsNotEnabled()
        compose.onNodeWithTag("edition-position-2-like").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.album_vault_absent), useUnmergedTree = true).assertIsDisplayed()
        app.autplay.saveUiScreenshot("album-catalog-discs")
    }
}
