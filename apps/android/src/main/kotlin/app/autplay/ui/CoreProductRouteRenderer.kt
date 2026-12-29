package app.autplay.ui

import app.autplay.application.recommendation.HomeWheelMix

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.PlaybackRuntimeState
import app.autplay.playback.PlaybackSessionOwner
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.application.artist.ArtistSummary
import app.autplay.ui.core.DetailTarget
import app.autplay.application.search.LibrarySearchKind
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.LibraryFilter
import app.autplay.ui.core.LibrarySection
import app.autplay.ui.core.LibrarySort
import app.autplay.ui.core.ListAnchor
import app.autplay.ui.playlist.ManualPlaylistActions
import app.autplay.ui.playlist.ManualPlaylistUi

internal data class CoreProductRouteActions(
    val resumeHomeQueue: (String) -> Unit,
    val continueHomeQueue: () -> Unit = {},
    val changeQuery: (String) -> Unit,
    val submitSearch: () -> Unit,
    val moreVaultResults: () -> Unit = {},
    val playSearchResult: (String) -> Unit,
    val playlistVaultTarget: suspend (String) -> String? = { null },
    val playVaultSearchResult: (String) -> Unit = {},
    val changeVaultScope: (Boolean) -> Unit,
    val changeSearchAnchor: (ListAnchor) -> Unit,
    val addLocal: () -> Unit,
    val selectTrack: (String) -> Unit,
    val removeOrRestore: (String) -> Unit,
    val likeTrack: (String) -> Unit,
    val changeLibrarySection: (LibrarySection) -> Unit,
    val changeLibrarySort: (LibrarySort) -> Unit,
    val changeLibraryFilter: (LibraryFilter) -> Unit,
    val openCollection: (LibrarySection, String) -> Unit,
    val openDetail: (DetailTarget) -> Unit,
    val openSearchArtist: (String) -> Unit = { openDetail(DetailTarget(DetailKind.Artist, it)) },
    val openReview: () -> Unit,
    val changeLibraryAnchor: (ListAnchor) -> Unit,
    val playTrack: (String) -> Unit,
    val playPlaylistEntry: (String) -> Unit,
    val downloadTrack: (String) -> Unit,
    val repairAccess: () -> Unit,
    val playNext: (String) -> Unit = {},
    val addToQueue: (String) -> Unit = {},
    val manualPlaylists: List<ManualPlaylistUi> = emptyList(),
    val manualPlaylistActions: ManualPlaylistActions = ManualPlaylistActions(),
    val changeSearchKind: (LibrarySearchKind) -> Unit = {},
    val searchCategory: LibrarySearchCategory = LibrarySearchCategory.Track,
    val changeSearchCategory: (LibrarySearchCategory) -> Unit = {},
    val playWheelMix: (HomeWheelMix) -> Unit = {},
    val waveQuestion: (@Composable () -> Unit)? = null,
    val startMyWave: () -> Unit = {},
    val startUnfamiliarWave: (() -> Unit)? = null,
    val unfamiliarWaveStarting: Boolean = false,
    val startLibraryWave: () -> Unit = {},
    val libraryWaveStarting: Boolean = false,
    val myWaveAllowed: Boolean = true,
    val myWaveStarting: Boolean = false,
    val firstWaveGuide: Boolean = false,
    val firstWaveSyncing: Boolean = false,
    val searchPersonal: ((LibrarySection, LibraryFilter, String) -> kotlinx.coroutines.flow.Flow<LibraryScreenUiState>)? = null,
    val openHeroArtist: (() -> Unit)? = null,
    val playReleaseEntry: ((String) -> Unit)? = null,
    val seekHome: (PlaybackPresentationState, Long) -> Unit = { _, _ -> },
    val observeHomeTimeline: (Boolean) -> Unit = {},
    val heroArtists: List<ArtistSummary> = emptyList(),
    val playFavorite: (String) -> Unit = playTrack,
    val onlinePlaybackOwner: PlaybackSessionOwner? = null,
    val likeLibraryTrack: (String) -> Unit = likeTrack,
)

@Composable
internal fun CoreProductRouteRenderer(
    destination: UiDestination,
    widthClass: UiWidthClass,
    contentPadding: PaddingValues,
    homeState: HomeScreenUiState,
    searchState: SearchScreenUiState,
    libraryState: LibraryScreenUiState,
    detailState: CoreProductDetailUiState,
    selectedDetail: DetailTarget?,
    searchListAnchor: ListAnchor?,
    libraryListAnchor: ListAnchor?,
    actions: CoreProductRouteActions,
    playerState: PlaybackPresentationState = PlaybackPresentationState(),
    currentTrackRefId: String? = null,
    currentTrackLiked: Boolean = false,
    onOpenNowPlaying: () -> Unit = {},
    onTogglePlayPause: () -> Unit = {},
    onPreviousTrack: () -> Unit = {},
    onNextTrack: () -> Unit = {},
    homeSwipeTargets: HomeSwipeTargets = HomeSwipeTargets(),
    onArtistCollapsed: (Boolean) -> Unit = {},
    onPlaylistBack: (() -> Unit)? = null,
) {
    val online by PlaybackRuntimeState.online.collectAsState()
    val playbackOwner = actions.onlinePlaybackOwner
    val scope = rememberCoroutineScope()
    LaunchedEffect(playbackOwner) { playbackOwner?.dispatch(PlaybackCommand.ObserveOnline) }
    val onlinePlayback = online.takeIf { actions.myWaveAllowed && playbackOwner != null }
    val showLibrarySearch = destination == UiDestination.Library && selectedDetail == null &&
        libraryState.section == LibrarySection.Overview
    val searchAlreadyStarted by rememberUpdatedState(searchState.loading || searchState.vaultLoading ||
        searchState.searched || searchState.vaultSearched)
    val collectionSearch = actions.searchPersonal
    val query = searchState.query.trim()
    val category = actions.searchCategory
    val vaultAuto = showLibrarySearch && category == LibrarySearchCategory.Auto && searchState.vaultAvailable
    val collectionSection = when (category) {
        LibrarySearchCategory.Album -> LibrarySection.Albums
        LibrarySearchCategory.Playlist -> LibrarySection.Playlists
        else -> null
    }
    val collections = if (showLibrarySearch && query.isNotEmpty() && collectionSearch != null && collectionSection != null) {
        key(collectionSearch, query, collectionSection) {
            remember { collectionSearch(collectionSection, LibraryFilter.All, query) }
                .collectAsState(initial = null).value
        }
    } else null
    val autoAlbums = if (vaultAuto && query.isNotEmpty() && collectionSearch != null) {
        key(collectionSearch) {
            rememberVaultMatches(query.takeIf { searchAlreadyStarted },
                { collectionSearch(LibrarySection.Albums, LibraryFilter.All, "").map { it.albums } }, ::vaultMatchingAlbums)
        }
    } else emptyList()
    if (showLibrarySearch && category.field != null) {
        LaunchedEffect(searchState.query, searchState.kind, searchState.vaultAvailable) {
            if (searchState.query.isNotBlank()) {
                delay(if ((vaultAuto || category == LibrarySearchCategory.Track) && query.length >= 3) 240L else 400L)
                if (!searchAlreadyStarted) actions.submitSearch()
            }
        }
    }
    val internet = if (destination == UiDestination.Library && libraryState.section == LibrarySection.Overview &&
        category in setOf(LibrarySearchCategory.Auto, LibrarySearchCategory.Track) &&
        searchState.kind in setOf(LibrarySearchKind.All, LibrarySearchKind.Track) &&
        searchState.vaultAvailable && query.isNotEmpty()) {
        rememberLibraryInternet(searchState, showLibrarySearch, actions)
    } else null
    val searchResults: @Composable (PaddingValues, Boolean) -> Unit = { padding, embedded ->
        SearchProductScreen(
            state = when {
                embedded && category == LibrarySearchCategory.Playlist ->
                    SearchScreenUiState(query, emptyList(), searched = collections != null, loading = collections == null)
                embedded && category == LibrarySearchCategory.Album ->
                    searchState.copy(results = emptyList(), vaultResults = emptyList(), vaultNextCursor = null)
                else -> searchState
            },
            contentPadding = padding,
            onQueryChange = actions.changeQuery,
            onSearchKindChange = actions.changeSearchKind,
            onOpenCatalog = actions.openDetail,
            onOpenArtist = actions.openSearchArtist,
            onSearch = actions.submitSearch,
            onPlay = actions.playSearchResult,
            onPlayVault = actions.playVaultSearchResult,
            playlistVaultTarget = actions.playlistVaultTarget,
            onMoreVault = actions.moreVaultResults,
            manualPlaylists = actions.manualPlaylists,
            manualPlaylistActions = actions.manualPlaylistActions,
            onPlayAcquired = actions.playTrack,
            onRetry = actions.submitSearch,
            onVaultScopeChange = actions.changeVaultScope,
            listAnchor = searchListAnchor,
            onListAnchorChange = actions.changeSearchAnchor,
            showQueryField = !embedded,
            automaticInternet = true,
            vaultAuto = embedded && vaultAuto,
            personalAlbums = if (vaultAuto) autoAlbums else collections?.albums.orEmpty(),
            personalPlaylists = collections?.playlists.orEmpty(),
            onOpenCollection = actions.openCollection,
        )
    }
    when (destination) {
        UiDestination.Home -> HomeProductScreen(
            state = homeState,
            contentPadding = contentPadding,
            onPlayTrack = actions.resumeHomeQueue,
            onContinueListening = actions.continueHomeQueue,
            onStartMyWave = actions.startMyWave,
            onStartUnfamiliarWave = actions.startUnfamiliarWave,
            unfamiliarWaveStarting = actions.unfamiliarWaveStarting,
            onPlayWheelMix = actions.playWheelMix,
            waveQuestion = actions.waveQuestion,
            onSeek = { target -> actions.seekHome(playerState, target) },
            onTimelineObserving = actions.observeHomeTimeline,
            myWaveAllowed = actions.myWaveAllowed,
            myWaveStarting = actions.myWaveStarting,
            firstWaveGuide = actions.firstWaveGuide,
            firstWaveSyncing = actions.firstWaveSyncing,
            onAddLocal = actions.addLocal,
            importingLocalTrack = libraryState.importingLocalTrack,
            playerState = playerState,
            currentTrackRefId = currentTrackRefId,
            currentTrackLiked = currentTrackLiked,
            onOpenPlayer = onOpenNowPlaying,
            onOpenHeroArtist = actions.openHeroArtist,
            heroArtists = actions.heroArtists,
            onTogglePlayPause = onTogglePlayPause,
            onLikeHeroTrack = if (playerState.mediaId == null) actions.likeLibraryTrack else actions.likeTrack,
            onPreviousTrack = onPreviousTrack,
            onNextTrack = onNextTrack,
            otherPlaybackDevice = onlinePlayback?.otherDevice,
            transferringOnlinePlayback = onlinePlayback?.transferring == true,
            onlinePlaybackError = onlinePlayback?.error,
            onTransferOnlinePlayback = { scope.launch { playbackOwner?.dispatch(PlaybackCommand.TransferOnline) } },
            swipeTargets = homeSwipeTargets,
            onOpenRelease = { id ->
                val release = homeState.releases.firstOrNull { it.id == id && !it.catalogueOnly }
                    ?: homeState.lastRelease?.takeIf { it.id == id && !it.catalogueOnly }
                release?.let { actions.openDetail(it.detailTarget()) }
            },
        )
        UiDestination.Search -> searchResults(contentPadding, false)
        UiDestination.Library -> if (widthClass != UiWidthClass.Expanded &&
            selectedDetail != null && selectedDetail.kind != DetailKind.Track
        ) {
            CoreProductDetailScreen(
                state = detailState,
                contentPadding = contentPadding,
                onPlayTrack = actions.playTrack,
                onPlayPlaylistEntry = actions.playPlaylistEntry,
                onPlayReleaseEntry = actions.playReleaseEntry,
                onPlayNext = actions.playNext,
                onAddToQueue = actions.addToQueue,
                manualPlaylists = actions.manualPlaylists,
                manualPlaylistActions = actions.manualPlaylistActions,
                onRemoveOrRestore = actions.removeOrRestore,
                onLike = actions.likeTrack,
                onDownload = actions.downloadTrack,
                onRepairAccess = actions.repairAccess,
                onOpenReview = actions.openReview,
                onArtistCollapsed = onArtistCollapsed,
                onPlaylistBack = onPlaylistBack,
                onOpenDetail = { target ->
                    if (target.kind == DetailKind.Track) actions.playTrack(target.stableId)
                    else actions.openDetail(target)
                },
            )
        } else {
            LibraryProductScreen(
                searchPersonal = actions.searchPersonal,
                state = libraryState.copy(tracks = remember(libraryState.tracks, currentTrackRefId) {
                    libraryState.tracks.map { track ->
                        val selected = track.id == currentTrackRefId
                        if (selected == track.selected) track else track.copy(selected = selected)
                    }
                }),
                contentPadding = contentPadding,
                onAddLocal = actions.addLocal,
                onSelect = if (libraryState.section == LibrarySection.Tracks && libraryState.filter == LibraryFilter.Loved) {
                    actions.playFavorite
                } else actions.playTrack,
                onRemoveOrRestore = actions.removeOrRestore,
                onLike = if (libraryState.filter == LibraryFilter.Removed) actions.likeTrack else actions.likeLibraryTrack,
                onSectionChange = actions.changeLibrarySection,
                onSortChange = actions.changeLibrarySort,
                onFilterChange = actions.changeLibraryFilter,
                onOpenCollection = actions.openCollection,
                onOpenReview = actions.openReview,
                listAnchor = libraryListAnchor,
                onListAnchorChange = actions.changeLibraryAnchor,
                onStartLibraryWave = actions.startLibraryWave,
                onPlayFavorites = actions.playFavorite,
                libraryWaveStarting = actions.libraryWaveStarting,
                libraryWaveAllowed = actions.myWaveAllowed,
                onPlayNext = actions.playNext,
                onAddToQueue = actions.addToQueue,
                onDownload = actions.downloadTrack,
                onRepairAccess = actions.repairAccess,
                manualPlaylists = actions.manualPlaylists,
                manualPlaylistActions = actions.manualPlaylistActions,
                unifiedSearchBar = {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = AutPlayTokens.dimensions.screenPadding),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LibrarySearchField(searchState.query, actions.changeQuery,
                            { if (category.field != null) actions.submitSearch() }, Modifier.weight(1f),
                            category, actions.changeSearchCategory, searchState.vaultAvailable)
                        LibraryImportAction(libraryState.importingLocalTrack, actions.addLocal, actions.repairAccess,
                            actions.openReview)
                    }
                },
                unifiedSearchResults = when {
                    !showLibrarySearch -> null
                    category == LibrarySearchCategory.Wave -> { padding ->
                        WaveSearchResults(query, homeState.wheelMixes, actions.myWaveAllowed, padding, actions.playWheelMix)
                    }
                    query.isBlank() -> null
                    else -> { padding ->
                        CompositionLocalProvider(LocalLibraryInternet provides internet) { searchResults(padding, true) }
                    }
                },
            )
        }
        else -> error("CORE_PRODUCT_DESTINATION_REQUIRED")
    }
}
