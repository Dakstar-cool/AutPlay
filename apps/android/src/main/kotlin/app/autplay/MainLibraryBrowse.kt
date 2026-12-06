package app.autplay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import app.autplay.application.library.CoreHomePlaylistSummary
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.data.local.CollectionPreferenceEvent
import app.autplay.ui.ArtistBrowseUiState
import app.autplay.ui.LibraryScreenUiState
import app.autplay.ui.core.CoreProductUiState
import app.autplay.ui.core.CoreTrackSummary
import app.autplay.ui.core.LibraryFilter
import app.autplay.ui.core.LibrarySection
import app.autplay.ui.core.buildLibraryScreenUiState
import app.autplay.ui.core.buildLibraryTrackSummaries

@Composable
internal fun rememberLibraryBrowseState(
    library: CoreProductRepository,
    profile: String?,
    untitledTrack: String,
    tracks: List<CoreTrackSummary>,
    state: CoreProductUiState,
    selectedTrackRefId: String?,
    playlists: List<CoreHomePlaylistSummary>,
    releases: List<CoreReleaseSummary>,
    repositorySnapshot: OfflineRepositorySnapshot,
    reviewCount: Int,
    importing: Boolean,
    lastImportedTitle: String?,
    error: Boolean,
    favorites: List<CollectionPreferenceEvent>,
    overviewVisible: Boolean,
): LibraryScreenUiState {
    val section = state.librarySection
    val sort = state.librarySort
    val filter = state.libraryFilter
    val mostListenedArtists = if (overviewVisible && section == LibrarySection.Overview) {
        key(library, profile) {
            remember { library.mostListenedArtists(profile) }.collectAsState(initial = null).value
        }
    } else null
    val visibleTracks = if (section == LibrarySection.Tracks && filter == LibraryFilter.Removed) {
        val entries by key(library, profile) {
            remember { library.removedLibraryEntries(profile) }.collectAsState(initial = emptyList())
        }
        remember(entries, untitledTrack) {
            buildLibraryTrackSummaries(entries, emptyList(), emptySet(), false, untitledTrack, removedOnly = true)
        }
    } else tracks
    return remember(profile, visibleTracks, section, sort, filter, selectedTrackRefId, playlists, releases,
        repositorySnapshot.artists, repositorySnapshot.artistBrowseStatus, reviewCount, importing,
        lastImportedTitle, error, favorites, mostListenedArtists) {
        buildLibraryScreenUiState(
            localMode = profile == null,
            tracks = visibleTracks,
            section = section,
            sort = sort,
            filter = filter,
            selectedTrackRefId = selectedTrackRefId,
            playlists = playlists,
            releases = releases,
            artists = repositorySnapshot.artists,
            artistBrowseState = when (repositorySnapshot.artistBrowseStatus) {
                OfflineArtistBrowseStatus.Unavailable -> ArtistBrowseUiState.Unavailable
                OfflineArtistBrowseStatus.Loading -> ArtistBrowseUiState.Loading
                OfflineArtistBrowseStatus.Ready -> ArtistBrowseUiState.Ready
                OfflineArtistBrowseStatus.Error -> ArtistBrowseUiState.Error
            },
            reviewCount = reviewCount,
            importingLocalTrack = importing,
            lastImportedTitle = lastImportedTitle,
            error = error,
            mostListenedArtists = mostListenedArtists,
        ).withSavedCollections(favorites)
    }
}
