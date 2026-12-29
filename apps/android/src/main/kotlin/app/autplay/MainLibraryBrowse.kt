package app.autplay

import app.autplay.data.local.withDatabaseTimeoutOrNull
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.autplay.ui.CoreCollectionUiItem
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.application.artist.ArtistDetail
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.artist.artistScope
import app.autplay.application.library.CoreHomePlaylistSummary
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.CollectionPreferenceEvent
import app.autplay.ui.ArtistBrowseUiState
import app.autplay.ui.LibraryScreenUiState
import app.autplay.ui.core.CoreProductUiState
import app.autplay.ui.core.CoreTrackSummary
import app.autplay.ui.core.LibraryFilter
import app.autplay.ui.core.LibrarySection
import app.autplay.ui.core.buildLibraryScreenUiState
import app.autplay.ui.core.buildLibraryTrackSummaries
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import app.autplay.application.statistics.OwnerTopArtist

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
    artistCatalog: RoomArtistCatalogPort,
    owner: ClientEventBinding?,
    accountId: String?,
): LibraryScreenUiState {
    val section = state.librarySection
    val sort = state.librarySort
    val filter = state.libraryFilter
    val monthlyArtistRanking = section == LibrarySection.FavoriteArtists
    val context = LocalContext.current
    val momentLists = if (overviewVisible && section == LibrarySection.Overview) key(profile) {
        val summaries by remember(context, profile) {
            AutPlayRuntime.database(context).momentDao().summaries(profile ?: "legacy-unscoped")
        }.collectAsStateWithLifecycle(initialValue = emptyList())
        remember(summaries) {
            summaries.take(2).map {
                CoreCollectionUiItem(it.playlist.id, it.playlist.name, null, artworkTrackId = it.artworkRef)
            }
        }
    } else emptyList()
    val mostListenedArtists = if (overviewVisible && (section == LibrarySection.Overview || monthlyArtistRanking)) {
        key(library, profile, accountId, monthlyArtistRanking) {
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            produceState<List<OwnerTopArtist>?>(initialValue = null, lifecycle) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    val clock = flow {
                        while (true) {
                            emit(System.currentTimeMillis())
                            delay(60_000L)
                        }
                    }
                    library.mostListenedArtists(profile, accountId, clock, monthly = monthlyArtistRanking)
                        .collect { value = it }
                }
            }.value
        }
    } else null
    val listenedArtists = rememberListenedArtistPages(library, artistCatalog, owner, profile, mostListenedArtists
        ?.mapNotNull { row -> row.artistName?.let { it to row.representativeTrackId } }?.toMap())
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
        lastImportedTitle, error, favorites, mostListenedArtists, listenedArtists, momentLists) {
        val screen = buildLibraryScreenUiState(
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
            listenedArtistSummaries = listenedArtists.orEmpty(),
        ).withSavedCollections(favorites, likedAlbumsOnly = true)
        if (momentLists.isEmpty()) screen else screen.copy(overview = screen.overview.copy(momentLists = momentLists))
    }
}

@Composable
private fun rememberListenedArtistPages(
    library: CoreProductRepository,
    catalog: RoomArtistCatalogPort,
    owner: ClientEventBinding?,
    profile: String?,
    trackByArtist: Map<String, String?>?,
): Map<String, ArtistSummary>? {
    val context = LocalContext.current.applicationContext
    val cache = remember(context) { AutPlayRuntime.artistPages(context) }
    var summaries by remember(catalog, owner, profile, trackByArtist) {
        mutableStateOf<Map<String, ArtistSummary>?>(null)
    }
    LaunchedEffect(cache, library, catalog, owner, profile, trackByArtist) {
        if (trackByArtist == null) return@LaunchedEffect
        if (trackByArtist.isEmpty()) {
            summaries = emptyMap()
            return@LaunchedEffect
        }
        val previews = try {
            withDatabaseTimeoutOrNull(8_000L) { catalog.listenedArtistPreviews(artistScope(profile), trackByArtist) }.orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyMap()
        }
        for (preview in previews.values) {
            cache.rememberListenedArtist(owner, CachedArtistPage(ArtistDetail(preview.summary, emptyList()), listOfNotNull(preview.track)))
        }
        summaries = previews.mapValues { it.value.summary }
        for (artist in previews.values.distinctBy { it.summary.key }) {
            try {
                cache.load(library, catalog, owner, artist.summary.key, profile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The preview remains available and opening the page can try again.
            }
        }
    }
    return summaries
}
