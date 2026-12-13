package app.autplay

import app.autplay.data.local.CollectionPreferenceEvent
import app.autplay.ui.CoreCollectionUiItem
import app.autplay.ui.CoreTrackUiItem
import app.autplay.ui.LibraryScreenUiState
import app.autplay.ui.core.LibrarySection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SavedAlbumsTest {
    private val library = LibraryScreenUiState(
        localMode = true,
        tracks = listOf(
            CoreTrackUiItem("liked", "Song", null, loved = true),
            CoreTrackUiItem("download", "Download", null, downloaded = true),
        ),
        albums = listOf(
            CoreCollectionUiItem("from-track", "Single", null, 1, "liked"),
            CoreCollectionUiItem("offline", "Downloaded", null, 1, "download"),
            CoreCollectionUiItem("local", "Favorite", null, 2, "cover", "release"),
        ),
    )
    private val like = CollectionPreferenceEvent(owner = "owner", kind = "album",
        target = "mb:release", liked = true, route = "catalog", label = "Favorite")

    @Test fun explicitAlbumLikeKeepsTheLocalRouteAndArtworkUntilRemoved() {
        val saved = library.withSavedCollections(listOf(like), likedAlbumsOnly = true)
        assertEquals(listOf(library.albums.last()), saved.albums)
        assertEquals("cover", saved.overview.sectionArtwork[LibrarySection.Albums])
        val removed = library.withSavedCollections(listOf(like.copy(liked = false)), likedAlbumsOnly = true)
        assertEquals(emptyList<CoreCollectionUiItem>(), removed.albums)
        assertNull(removed.overview.sectionArtwork[LibrarySection.Albums])
        assertEquals(library.albums, library.withSavedCollections(listOf(like)).albums)
    }

    @Test fun catalogOnlyLikeOpensByItsOwnRouteAndDoesNotBorrowOtherArtwork() {
        val saved = library.withSavedCollections(listOf(like.copy(target = "mb:other")), likedAlbumsOnly = true)
        assertEquals("catalog", saved.albums.single().id)
        assertNull(saved.overview.sectionArtwork[LibrarySection.Albums])
    }
}
