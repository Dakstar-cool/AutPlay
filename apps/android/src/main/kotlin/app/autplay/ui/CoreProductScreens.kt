package app.autplay.ui

import app.autplay.application.recommendation.HomeWheelMix

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalConfiguration
import java.time.ZoneId
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.artist.TrackTitleQuery
import app.autplay.application.search.LibrarySearchKind
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.application.artist.ArtistSummary
import app.autplay.ui.core.LibraryFilter
import app.autplay.ui.core.LibrarySection
import app.autplay.ui.core.LibrarySort
import app.autplay.ui.core.ListAnchor
import app.autplay.ui.core.browseSection
import app.autplay.ui.core.browseFilter
import app.autplay.ui.playlist.AddTrackToPlaylistDialog
import app.autplay.ui.playlist.ManualPlaylistActions
import app.autplay.ui.playlist.ManualPlaylistText
import app.autplay.ui.playlist.ManualPlaylistUi
import kotlinx.coroutines.flow.distinctUntilChanged

public data class CoreTrackUiItem(
    public val id: String,
    public val title: String,
    public val artist: String?,
    public val selected: Boolean = false,
    public val permissionRevoked: Boolean = false,
    public val downloaded: Boolean = false,
    public val loved: Boolean = false,
    public val canRemove: Boolean = true,
    public val likedAtMs: Long? = null,
    public val genre: String? = null,
    public val durationMs: Long? = null,
    public val recordingId: String? = null,
    public val recordingMbid: String? = null,
    public val serverTrackRefId: String? = null,
    public val localRecordingId: String? = null,
    public val album: String? = null,
)

public data class CoreCollectionUiItem(
    public val id: String,
    public val title: String,
    public val subtitle: String?,
    public val itemCount: Int? = null,
    public val artworkTrackId: String? = null,
    public val releaseMbid: String? = null,
    public val releaseDate: String? = null,
    public val releaseGroup: String? = null,
)

public data class CoreArtistUiItem(
    public val id: String,
    public val name: String,
    public val subtitle: String?,
    public val portraitTrackIds: List<String> = emptyList(),
    public val portraitArtistIds: List<String> = emptyList(),
    public val country: String? = null,
)

@Composable
private fun ArtistCard(artist: CoreArtistUiItem, onClick: () -> Unit) {
    AutPlayCard(onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val image = rememberArtistPortrait(artist.name, artist.portraitTrackIds, artist.portraitArtistIds, artist.id)
            ArtistAvatar(artist.name, image)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(artist.name, style = MaterialTheme.typography.titleMedium)
                artist.subtitle?.let { Text(it, color = AutPlayTokens.colors.mutedText) }
            }
        }
    }
}

public enum class ArtistBrowseUiState {
    Unavailable,
    Loading,
    Ready,
    Error,
}

public data class HomeReleaseUiItem(
    public val id: String,
    public val title: String,
    public val artist: String,
    public val dateText: String?,
    public val artworkTrackId: String? = null,
    public val inLibrary: Boolean = false,
    public val releaseMbid: String? = null,
    public val catalogueOnly: Boolean = false,
    public val fromSubscription: Boolean = false,
)

public data class HomeRecommendationUiItem(
    public val id: String,
    public val title: String,
    public val artist: String,
    public val section: String,
    public val feedbackEnabled: Boolean,
    public val artworkTrackId: String? = null,
)

public data class HomeTrackUiItem(
    public val id: String,
    public val title: String,
    public val artist: String?,
)

public data class HomeContinueUiItem(
    public val trackId: String,
    public val title: String,
    public val artist: String?,
    public val positionText: String,
)

public data class HomeProblemUiItem(
    public val id: String,
    public val message: String,
)

public data class HomeScreenUiState(
    public val localMode: Boolean,
    public val recommendationLoading: Boolean,
    public val offlineFallback: Boolean,
    public val releases: List<HomeReleaseUiItem>,
    public val recommendations: List<HomeRecommendationUiItem>,
    public val continueListening: HomeContinueUiItem? = null,
    public val recentlyPlayed: List<HomeTrackUiItem> = emptyList(),
    public val recentlyAdded: List<HomeTrackUiItem> = emptyList(),
    public val offlineReady: List<HomeTrackUiItem> = emptyList(),
    public val problems: List<HomeProblemUiItem> = emptyList(),
    public val recommendationError: Boolean = false,
    public val likedTrackIds: Set<String> = emptySet(),
    public val localLibraryEmpty: Boolean = false,
    public val wheelOrder: List<String> = app.autplay.application.recommendation.HomeWheelRanking.ring(java.time.LocalTime.now().hour),
    public val wheelOwner: String = "",
    public val wheelMixes: Map<String, HomeWheelMix> = emptyMap(),
    public val releaseStatus: HomeReleaseStatus = HomeReleaseStatus.Ready,
    public val lastRelease: HomeReleaseUiItem? = null,
)

public data class SearchScreenUiState(
    public val query: String,
    public val results: List<CoreTrackUiItem>,
    public val searched: Boolean,
    public val loading: Boolean = false,
    public val error: Boolean = false,
    public val vaultAvailable: Boolean = false,
    public val vaultSelected: Boolean = false,
    public val vaultLoading: Boolean = false,
    public val vaultResults: List<VaultSearchUiItem> = emptyList(),
    public val vaultSearched: Boolean = false,
    public val vaultError: Boolean = false,
    public val kind: LibrarySearchKind = LibrarySearchKind.All,
    public val offlineTrackIds: Set<String> = emptySet(),
    public val serverLinkedTrackIds: Set<String> = emptySet(),
    public val artistMatches: List<CoreArtistUiItem> = emptyList(),
    public val vaultNextCursor: String? = null,
    public val vaultPageError: Boolean = false,
) {
    internal val visibleVaultTracks get() = if (vaultAvailable) vaultResults else emptyList()
}

public data class VaultSearchUiItem(
    public val id: String,
    public val title: String?,
    public val artist: String?,
    public val source: String,
    public val availability: String,
    public val playable: Boolean,
    public val localTrackId: String? = null,
    public val durationMs: Long? = null,
    public val recordingId: String? = null,
    public val serverTrackRefId: String? = null,
    public val album: String? = null,
)

public data class LibraryScreenUiState(
    public val localMode: Boolean,
    public val tracks: List<CoreTrackUiItem>,
    public val section: LibrarySection = LibrarySection.Tracks,
    public val sort: LibrarySort = LibrarySort.RecentlyAdded,
    public val filter: LibraryFilter = LibraryFilter.All,
    public val albums: List<CoreCollectionUiItem> = emptyList(),
    public val artists: List<CoreArtistUiItem> = emptyList(),
    public val artistBrowseState: ArtistBrowseUiState = ArtistBrowseUiState.Unavailable,
    public val likedArtists: List<CoreArtistUiItem> = emptyList(),
    public val playlists: List<CoreCollectionUiItem> = emptyList(),
    public val reviewCount: Int = 0,
    public val importingLocalTrack: Boolean = false,
    public val lastImportedTitle: String? = null,
    public val error: Boolean = false,
    public val overview: LibraryOverviewUiState = LibraryOverviewUiState(),
    public val monthlyTopArtists: List<LibraryOverviewArtistUiItem>? = null,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
public fun HomeProductScreen(
    state: HomeScreenUiState,
    contentPadding: PaddingValues,
    onPlayTrack: (String) -> Unit = {},
    playerState: PlaybackPresentationState = PlaybackPresentationState(),
    currentTrackRefId: String? = null,
    currentTrackLiked: Boolean = false,
    onOpenPlayer: () -> Unit = {},
    onTogglePlayPause: () -> Unit = {},
    onLikeHeroTrack: (String) -> Unit = {},
    onOpenHeroArtist: (() -> Unit)? = null,
    onPreviousTrack: () -> Unit = {},
    onNextTrack: () -> Unit = {},
    swipeTargets: HomeSwipeTargets = HomeSwipeTargets(),
    onStartMyWave: () -> Unit = {},
    onStartUnfamiliarWave: (() -> Unit)? = null,
    unfamiliarWaveStarting: Boolean = false,
    onPlayWheelMix: (HomeWheelMix) -> Unit = {},
    myWaveAllowed: Boolean = true,
    myWaveStarting: Boolean = false,
    onOpenRelease: (String) -> Unit = {},
    onAddLocal: () -> Unit = {},
    importingLocalTrack: Boolean = false,
    onSeek: (Long) -> Unit = {},
    onTimelineObserving: (Boolean) -> Unit = {},
    onContinueListening: () -> Unit = {
        (state.continueListening?.trackId ?: state.recentlyPlayed.firstOrNull()?.id)?.let(onPlayTrack)
    },
    heroArtists: List<ArtistSummary> = emptyList(),
    firstWaveGuide: Boolean = false,
    firstWaveSyncing: Boolean = false,
    otherPlaybackDevice: String? = null,
    transferringOnlinePlayback: Boolean = false,
    onlinePlaybackError: String? = null,
    onTransferOnlinePlayback: () -> Unit = {},
    waveQuestion: (@Composable () -> Unit)? = null,
) {
    val heroState = buildHomePlaybackHeroUiState(
        homeState = state,
        playerState = playerState,
        currentTrackRefId = currentTrackRefId,
        currentTrackLiked = currentTrackLiked,
    )
    val showArtwork = heroState.hasActivePlayback && (heroState.isPlaying ||
        ((heroState.playPauseEnabled || heroState.offersWaveReturn) && !heroState.title.isNullOrBlank()))
    val myWaveTitle = stringResource(R.string.home_my_wave)
    val namedWaveTitle = heroState.albumWave?.let { stringResource(R.string.home_album_wave, it.title) }
        ?: heroState.waveGenre?.let { homeWaveGenreLabel(it) }
        ?: heroState.queueArtist?.let { stringResource(R.string.artist_popular_playing, it) }
    val returnToMyWave = onStartMyWave.takeIf { heroState.offersWaveReturn }
    val unfamiliar = onStartUnfamiliarWave?.takeIf { !state.localMode && returnToMyWave == null }
    // Room can already have replaced the queue while Media3 still displays the old item.
    val queue = playerState.context as? app.autplay.application.playback.ActiveQueueContext.Loaded
    val switching = queue != null && playerState.mediaId != null && queue.currentEntryId != playerState.mediaId
    val canStart = myWaveAllowed && !myWaveStarting && !switching
    val resumeActiveTrack = heroState.hasActivePlayback && heroState.playPauseEnabled
    val resumeSavedTrack = !heroState.hasActivePlayback && heroState.trackId != null
    val listState = rememberLazyListState()
    val showFirstTrack = state.localMode && state.localLibraryEmpty && heroState.trackId == null && !heroState.hasActivePlayback
    Box(Modifier.fillMaxWidth().padding(contentPadding)) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().testTag("home-product-list"),
            contentPadding = PaddingValues(
                start = 20.dp,
                top = 0.dp,
                end = 20.dp,
                bottom = 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item(key = "home:playback-hero") {
                Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    if (otherPlaybackDevice != null || transferringOnlinePlayback || onlinePlaybackError != null) {
                        val status = when {
                            transferringOnlinePlayback -> stringResource(R.string.online_playback_transferring)
                            onlinePlaybackError == "track" -> stringResource(R.string.online_playback_track_unavailable)
                            onlinePlaybackError == "connection" -> stringResource(R.string.online_playback_connection)
                            otherPlaybackDevice.isNullOrBlank() -> stringResource(R.string.online_playback_other_device)
                            else -> stringResource(R.string.online_playback_named_device, otherPlaybackDevice)
                        }
                        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(status, style = MaterialTheme.typography.bodyMedium)
                            if (otherPlaybackDevice != null || transferringOnlinePlayback) {
                                Button(
                                    onClick = onTransferOnlinePlayback,
                                    enabled = !transferringOnlinePlayback,
                                    modifier = Modifier.testTag("transfer-online-playback"),
                                ) { Text(stringResource(R.string.online_playback_transfer)) }
                            }
                        }
                    }
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        val heroModifier = Modifier.requiredWidth(maxWidth + 40.dp)
                        if (showArtwork) {
                            DisposableEffect(onTimelineObserving) {
                                onTimelineObserving(true)
                                onDispose { onTimelineObserving(false) }
                            }
                            HomePlaybackHero(
                                state = heroState,
                                localMode = state.localMode,
                                onOpenPlayer = onOpenPlayer,
                                onOpenArtist = onOpenHeroArtist,
                                onPlayTrack = onPlayTrack,
                                onTogglePlayPause = onTogglePlayPause,
                                onLike = onLikeHeroTrack,
                                modifier = heroModifier,
                                playerState = playerState,
                                onSeek = onSeek,
                                swipeTargets = swipeTargets,
                                onPrevious = onPreviousTrack,
                                onNext = onNextTrack,
                                artists = heroArtists,
                                waveTitle = namedWaveTitle ?: myWaveTitle,
                                onReturnToMyWave = returnToMyWave,
                                returnToMyWaveEnabled = canStart,
                            )
                        } else {
                            HomeWaveStartHero(
                                state = heroState,
                                waveTitle = namedWaveTitle ?: myWaveTitle,
                                enabled = resumeActiveTrack || (returnToMyWave == null && canStart && !showFirstTrack && !firstWaveSyncing),
                                firstWaveHint = when {
                                    firstWaveSyncing -> stringResource(R.string.home_first_wave_syncing)
                                    firstWaveGuide && myWaveAllowed && !resumeActiveTrack && !resumeSavedTrack ->
                                        stringResource(R.string.home_first_wave_ready)
                                    else -> null
                                },
                                waveAllowed = myWaveAllowed,
                                emptyLibrary = showFirstTrack,
                                onPlay = when {
                                    resumeActiveTrack -> onTogglePlayPause
                                    resumeSavedTrack -> onContinueListening
                                    heroState.unfamiliarOnly && unfamiliar != null -> unfamiliar
                                    else -> onStartMyWave
                                },
                                onOpenTrack = if (heroState.hasActivePlayback) onOpenPlayer else onContinueListening,
                                onLike = onLikeHeroTrack,
                                modifier = heroModifier,
                                onReturnToMyWave = returnToMyWave,
                                returnToMyWaveEnabled = canStart,
                                onOpenArtist = onOpenHeroArtist,
                            )
                        }
                    }
                    val showStart = !heroState.isPersonalWave && returnToMyWave == null && !switching &&
                        (showArtwork || resumeActiveTrack || resumeSavedTrack)
                    if (showStart || unfamiliar != null) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (showStart) {
                                val width = if (unfamiliar == null) Modifier.fillMaxWidth() else Modifier
                                OutlinedButton(onClick = onStartMyWave, enabled = canStart,
                                    modifier = width.testTag(if (showArtwork) "home-my-wave" else "home-start-new-wave")) {
                                    Text(myWaveTitle)
                                }
                            }
                            if (unfamiliar != null) {
                                UnfamiliarWaveChip(
                                    active = heroState.unfamiliarOnly,
                                    pending = unfamiliarWaveStarting,
                                    enabled = canStart && !firstWaveSyncing,
                                    onToggle = if (heroState.unfamiliarOnly) onStartMyWave else unfamiliar,
                                )
                            }
                        }
                    }
                    if (showFirstTrack) {
                        Button(onClick = onAddLocal, enabled = !importingLocalTrack,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("home-add-first-track")) {
                            Text(stringResource(if (importingLocalTrack) R.string.library_adding_local else R.string.library_add_local))
                        }
                    }
                }
            }
            item(key = "home:contexts:${state.wheelOwner}") {
                BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(Modifier.requiredWidth(maxWidth + 40.dp)) {
                        HomeWaveWheel(
                            state.wheelOrder, state.wheelMixes, myWaveAllowed, playerState.isPlaying,
                            playingGenre = heroState.waveGenre, onPlay = onPlayWheelMix,
                        )
                    }
                }
                waveQuestion?.invoke()
            }
            if (state.releaseStatus != HomeReleaseStatus.Ready || state.releases.any { !it.catalogueOnly } ||
                state.lastRelease?.catalogueOnly == false) {
                item(key = "home:new-releases") {
                    HomeReleaseSection(state.releases, state.releaseStatus, state.lastRelease, onOpenRelease)
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
public fun SearchProductScreen(
    state: SearchScreenUiState,
    contentPadding: PaddingValues,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    onPlay: (String) -> Unit,
    onPlayVault: (String) -> Unit = {},
    playlistVaultTarget: suspend (String) -> String? = { null },
    onRetry: () -> Unit = {},
    onVaultScopeChange: (Boolean) -> Unit = {},
    listAnchor: ListAnchor? = null,
    onListAnchorChange: (ListAnchor) -> Unit = {},
    onSearchKindChange: (LibrarySearchKind) -> Unit = {},
    onOpenArtist: (String) -> Unit = {},
    onOpenCatalog: ((app.autplay.ui.core.DetailTarget) -> Unit)? = null,
    onPlayAcquired: ((String) -> Unit)? = null,
    onMoreVault: () -> Unit = {},
    manualPlaylists: List<ManualPlaylistUi> = emptyList(),
    manualPlaylistActions: ManualPlaylistActions = ManualPlaylistActions(),
    showQueryField: Boolean = true,
    automaticInternet: Boolean = false,
    personalAlbums: List<CoreCollectionUiItem> = emptyList(),
    personalPlaylists: List<CoreCollectionUiItem> = emptyList(),
    onOpenCollection: (LibrarySection, String) -> Unit = { _, _ -> },
    vaultAuto: Boolean = false,
) {
    val addScope = androidx.compose.runtime.key(state.kind, state.query, state.vaultAvailable) {
        androidx.compose.runtime.rememberCoroutineScope()
    }
    val playlistTarget = remember(addScope) { SearchPlaylistTarget(addScope) }
    var playlistTrackId by rememberSaveable { mutableStateOf<String?>(null) }
    fun addTrack(local: String?, vault: String? = null) {
        playlistTarget.select(local, vault, playlistVaultTarget) { playlistTrackId = it }
    }
    playlistTrackId?.let { track ->
        AddTrackToPlaylistDialog(track, manualPlaylists, manualPlaylistActions, { playlistTrackId = null })
    }
    var internetRequest by rememberSaveable(state.kind, state.query) { androidx.compose.runtime.mutableIntStateOf(0) }
    var internetQuery by rememberSaveable(state.kind, state.query) { mutableStateOf("") }
    val submitted = state.searched || state.vaultSearched
    // A submitted track search can start all three lookups together. Typing alone is not a submission.
    val tracks = state.kind == LibrarySearchKind.Track || state.kind == LibrarySearchKind.All
    val canSearch = automaticInternet && state.vaultAvailable && state.query.isNotBlank()
    val automaticRequest = canSearch && (submitted || tracks && (state.loading || state.vaultLoading))
    val libraryInternet = LocalLibraryInternet.current
    val searchBarClient = if (libraryInternet == null && automaticInternet && state.vaultAvailable &&
        tracks && LocalInternetMusicSession.current == null) {
        rememberSearchBarClient(prepareConnection = !automaticRequest)
    } else null
    val internetActive = automaticRequest || internetRequest > 0 && internetQuery == state.query
    val listContextKey = "search:${state.kind.wireValue}:${state.query.trim().replace(Regex("\\s+"), " ")}:${state.vaultAvailable}"
    val autoEnabled = vaultAuto && state.vaultAvailable && state.kind == LibrarySearchKind.All
    val albumMatches = personalAlbums.takeIf { state.kind in setOf(LibrarySearchKind.All, LibrarySearchKind.Album) }.orEmpty()
    val localAlbums = remember(albumMatches, autoEnabled) {
        if (autoEnabled) emptyList() else mergeSearchAlbums(albumMatches, emptyList())
    }
    val albums = if (internetActive && state.kind == LibrarySearchKind.Album) emptyList() else localAlbums
    val playlists = personalPlaylists.takeIf { state.kind == LibrarySearchKind.All }.orEmpty()
    val libraryRows = remember(state.results, state.visibleVaultTracks, state.offlineTrackIds, state.serverLinkedTrackIds) {
        mergeSearchTracks(state.results, state.visibleVaultTracks, offline = state.offlineTrackIds,
            serverLinked = state.serverLinkedTrackIds)
    }
    fun addMatch(row: SearchTrackRow) {
        addTrack(row.playlistTrackId, row.vault?.id)
    }
    libraryInternet?.playlist?.let { playlist ->
        val latestAdd by rememberUpdatedState<(SearchTrackRow) -> Unit>(::addMatch)
        DisposableEffect(playlist) {
            playlist.add = { latestAdd(it) }
            onDispose { playlist.add = null }
        }
    }
    fun openAlbum(id: String) = onOpenCollection(LibrarySection.Albums, id)
    val showInternetButton = !automaticInternet && state.vaultAvailable && submitted
    val internetRows = if (libraryInternet != null) libraryInternet.rows else if (internetActive && tracks) {
        rememberInternetMusicRows(
            query = if (automaticRequest) state.query else internetQuery,
            request = if (automaticRequest) 1 else internetRequest,
            kind = if (autoEnabled) LibrarySearchKind.Track else state.kind, fromSearchBar = true, searchBarClient = searchBarClient,
            vaultTracks = state.visibleVaultTracks, onPlayVault = onPlayVault, onPlayAcquired = onPlayAcquired,
            localTracks = state.results, offlineTrackIds = state.offlineTrackIds, serverLinkedTrackIds = state.serverLinkedTrackIds,
            onPlayLocal = onPlay, onAddMatch = ::addMatch,
        )
    } else null
    val remaining = internetRows?.libraryRows ?: libraryRows
    val trial = if (libraryInternet != null) libraryInternet.trial else if (autoEnabled && automaticRequest && onOpenCatalog != null) {
        rememberInternetAuto(state, searchBarClient, onOpenCatalog)
    } else null
    val auto = if (autoEnabled) {
        rememberVaultAutoSection(state, albumMatches, libraryRows, internetRows, onOpenArtist, onOpenCollection,
            onPlay, onPlayVault, ::addMatch, trial, onOpenCatalog)
    } else null
    val count = (auto?.count ?: (libraryRows.size + localAlbums.size)) + playlists.size
    val showCount = submitted && (count > 0 || !automaticRequest) && auto?.ranking != true
    val showEmpty = !automaticRequest && count == 0 && auto?.ranking != true &&
        !state.loading && !state.vaultLoading && !state.error && !state.vaultError
    val visibleSources = internetRows?.keys?.indices?.filterNot { it in auto?.inlineSources.orEmpty() }.orEmpty()
    val showInternet = internetActive && (internetRows?.keys.isNullOrEmpty() || visibleSources.isNotEmpty())
    val nextCursor = state.vaultNextCursor?.takeUnless { auto?.ranking == true }
    val listKeys = searchListKeys(state, showQueryField, automaticRequest && showInternet, showInternet, showInternetButton,
        showCount, showEmpty, albums, playlists, remaining, visibleSources.map { checkNotNull(internetRows).keys[it] },
        auto?.rows, nextCursor != null, trial != null)
    val listState = rememberStableAnchorListState(
        contextKey = listContextKey,
        persistedAnchor = listAnchor,
        orderedKeys = listKeys,
        contentPrefixes = setOf(SEARCH_RESULT_PREFIX, SEARCH_VAULT_RESULT_PREFIX),
        onAnchorChange = onListAnchorChange,
    )
    if (auto != null) KeepVaultBestVisible(listState, auto)
    LazyColumn(
        modifier = Modifier.testTag("search-product-list"),
        state = listState,
        contentPadding = PaddingValues(
            start = AutPlayTokens.dimensions.screenPadding,
            top = contentPadding.calculateTopPadding() + 12.dp,
            end = AutPlayTokens.dimensions.screenPadding,
            bottom = contentPadding.calculateBottomPadding() + 28.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(if (internetRows == null) 14.dp else 10.dp),
    ) {
        // The internet section uses 10 dp between rows, all other gaps stay at 14 dp.
        @Composable fun sectionGap(key: String) {
            if (internetRows != null && key != listKeys.lastOrNull()) Spacer(Modifier.height(4.dp))
        }
        fun sectionItem(key: String, content: @Composable () -> Unit) {
            item(key) {
                content()
                sectionGap(key)
            }
        }
        fun internetSection() {
            if (internetRows == null) {
                item(key = "search:internet") {
                    InternetMetadataDiscoverySection(if (automaticRequest) state.query else internetQuery,
                        state.kind, if (automaticRequest) 1 else internetRequest, LocalInternetMusicSession.current,
                        onPlaylistTrack = { addTrack(it) }, onOpenCatalog = onOpenCatalog,
                        searchAlbums = albumMatches, onOpenSearchAlbum = ::openAlbum)
                }
                return
            }
            item(key = "search:internet") {
                internetRows.header()
                if (internetRows.keys.isEmpty()) sectionGap("search:internet")
            }
            items(visibleSources, key = internetRows.keys::get, contentType = { "internet-track" }) { index ->
                internetRows.row(index)
                if (index == visibleSources.last()) sectionGap(internetRows.keys[index])
            }
        }
        if (showQueryField) sectionItem(key = "search:query") {
            OutlinedTextField(
                value = state.query,
                onValueChange = onQueryChange,
                label = { Text(stringResource(R.string.search_hint)) },
                singleLine = true,
                shape = MaterialTheme.shapes.large,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    if (state.query.isNotBlank()) { internetRequest = 0; onSearch() }
                }),
                trailingIcon = {
                    IconButton(
                        onClick = { internetRequest = 0; onSearch() },
                        enabled = state.query.isNotBlank(),
                        modifier = Modifier.testTag("local-search-submit"),
                    ) {
                        AutPlayPlatformIcon(AutPlayIcon.Search, stringResource(R.string.search_action))
                    }
                },
                modifier = Modifier.fillMaxWidth().testTag("unified-search-query"),
            )
        }
        if (showQueryField) sectionItem(key = "search:kind") { LibrarySearchKindPicker(state.kind, onSearchKindChange) }
        if (trial != null) sectionItem(key = "search:internet-auto") { trial.controls() }
        if (auto != null) vaultAutoItems(auto, best = true)
        if (showInternet && automaticRequest && state.kind != LibrarySearchKind.Artist) internetSection()
        if (state.kind == LibrarySearchKind.Artist) {
            if (state.query.isNotBlank()) {
                item(key = "search:artist-catalogue") {
                    if (internetActive && submitted) {
                        InternetMetadataDiscoverySection(state.query, state.kind, if (automaticRequest) 1 else internetRequest,
                            LocalInternetMusicSession.current, onPlaylistTrack = { addTrack(it) },
                            onOpenCatalog = onOpenCatalog, searchArtists = state.artistMatches, onOpenSearchArtist = onOpenArtist)
                    } else {
                        SearchArtistList(state.artistMatches, emptyList(), emptyMap(), onOpenArtist,
                            LocalInternetMusicSession.current != null) { _, _ -> }
                    }
                }
                if (submitted && state.artistMatches.isEmpty() && !internetActive) item {
                    Text(stringResource(R.string.search_empty))
                }
                if (submitted && state.vaultAvailable && !internetActive && !automaticInternet) item {
                    OutlinedButton(onClick = {
                        internetQuery = state.query
                        internetRequest++
                        listState.requestScrollToItem(0)
                    }) {
                        Text(stringResource(R.string.music_search_internet))
                    }
                }
            }
            return@LazyColumn
        }
        if (state.loading || (state.vaultAvailable && state.vaultLoading)) {
            sectionItem(key = "search:loading") {
                AutPlayStateSurface(AutPlayStateKind.Loading, stringResource(R.string.search_loading))
            }
        }
        if (state.error) {
            sectionItem(key = "search:error") {
                AutPlayStateSurface(
                    AutPlayStateKind.Error,
                    stringResource(R.string.state_error_body),
                    actionLabel = stringResource(R.string.action_retry),
                    onAction = onRetry,
                )
            }
        }
        if (state.vaultAvailable && state.vaultError) {
            sectionItem(key = "search:vault-error") {
                AutPlayCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(R.string.ui_library_refresh_vault_unavailable),
                            style = MaterialTheme.typography.bodyMedium,
                            color = AutPlayTokens.colors.mutedText,
                        )
                        OutlinedButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
                    }
                }
            }
        }
        if (state.searched || state.vaultSearched) {
            if (showCount) sectionItem(key = "search:count") {
                Text(
                    pluralStringResource(
                        R.plurals.ui_library_refresh_search_count,
                        count,
                        count,
                    ),
                    color = AutPlayTokens.colors.mutedText,
                )
            }
            if (showEmpty) {
                sectionItem(key = "search:empty") {
                    AutPlayStateSurface(AutPlayStateKind.Empty, stringResource(R.string.search_empty))
                }
            }
        }
        if (showInternetButton) {
            sectionItem(key = "search:internet-action") {
                OutlinedButton(onClick = { internetQuery = state.query; internetRequest++ }) {
                    Text(stringResource(R.string.music_search_internet))
                }
            }
        }
        if (showInternet && !automaticRequest) internetSection()
        items(albums, key = { "search:Albums:${it.key}" }) { album ->
            SearchAlbumCard(album, ::openAlbum, false) {}
            sectionGap("search:Albums:${album.key}")
        }
        items(playlists, key = { "search:Playlists:${it.id}" }) { collection ->
            AutPlayTrackRow(
                title = collection.title, artist = collection.subtitle, trackId = collection.artworkTrackId,
                onPlay = { onOpenCollection(LibrarySection.Playlists, collection.id) },
            )
            sectionGap("search:Playlists:${collection.id}")
        }
        if (auto != null) vaultAutoItems(auto, best = false)
        else items(remaining, key = { it.libraryKey }) { row ->
            AutPlayTrackRow(
                title = row.local?.title ?: row.vault?.title ?: stringResource(R.string.search_vault_metadata_unavailable),
                artist = row.local?.artist ?: row.vault?.artist, trackId = row.trackId,
                onPlay = row.play(onPlay, onPlayVault),
                detail = stringResource(searchSourceLabel(row.offline, row.serverLinked, row.serverPlayable)),
                emphasizeDetail = row.offline, modifier = Modifier.testTag(checkNotNull(row.tag)),
                actions = { AddToPlaylistMenu { addMatch(row) } },
            )
            sectionGap(row.libraryKey)
        }
        nextCursor?.let { cursor ->
            item(key = "search:vault-more") {
                if (state.vaultPageError) {
                    OutlinedButton(onClick = onMoreVault) { Text(stringResource(R.string.action_retry)) }
                } else {
                    LaunchedEffect(cursor) { onMoreVault() }
                    LinearProgressIndicator(Modifier.fillMaxWidth().testTag("vault-next-page"))
                }
            }
        }
    }
}

@Composable
internal fun LibrarySearchField(
    query: String, onChange: (String) -> Unit, onSearch: () -> Unit, modifier: Modifier,
    category: LibrarySearchCategory, select: (LibrarySearchCategory) -> Unit,
    vaultAvailable: Boolean = false,
) {
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    OutlinedTextField(
        value = query,
        onValueChange = onChange,
        modifier = modifier.testTag("unified-search-query"),
        placeholder = { Text(stringResource(R.string.search_hint)) },
        leadingIcon = { AutPlayPlatformIcon(AutPlayIcon.Search, null) },
        label = { Text(stringResource(category.label), maxLines = 1) },
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (query.isNotBlank()) {
                    AutPlayIconButton(AutPlayIcon.Close, R.string.personal_search_clear, onClick = { onChange("") })
                }
                LibraryCategoryMenu(category, select, vaultAvailable)
            }
        },
        singleLine = true,
        shape = androidx.compose.foundation.shape.CircleShape,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch(); keyboard?.hide() }),
    )
}

@Composable
public fun LibraryProductScreen(
    state: LibraryScreenUiState,
    contentPadding: PaddingValues,
    onAddLocal: () -> Unit,
    onSelect: (String) -> Unit,
    onRemoveOrRestore: (String) -> Unit,
    onLike: (String) -> Unit,
    onSectionChange: (LibrarySection) -> Unit = {},
    onSortChange: (LibrarySort) -> Unit = {},
    onFilterChange: (LibraryFilter) -> Unit = {},
    onOpenCollection: (LibrarySection, String) -> Unit = { _, _ -> },
    onOpenReview: () -> Unit = {},
    listAnchor: ListAnchor? = null,
    onListAnchorChange: (ListAnchor) -> Unit = {},
    onPlayNext: (String) -> Unit = {},
    onAddToQueue: (String) -> Unit = {},
    onDownload: (String) -> Unit = {},
    onRepairAccess: () -> Unit = {},
    manualPlaylists: List<ManualPlaylistUi> = emptyList(),
    manualPlaylistActions: ManualPlaylistActions = ManualPlaylistActions(),
    searchPersonal: ((LibrarySection, LibraryFilter, String) -> kotlinx.coroutines.flow.Flow<LibraryScreenUiState>)? = null,
    onStartLibraryWave: () -> Unit = {},
    libraryWaveStarting: Boolean = false,
    libraryWaveAllowed: Boolean = true,
    onPlayFavorites: (String) -> Unit = onSelect,
    unifiedSearchBar: (@Composable () -> Unit)? = null,
    unifiedSearchResults: (@Composable (PaddingValues) -> Unit)? = null,
) {
    var query by rememberSaveable { mutableStateOf("") }
    if (state.section == LibrarySection.FavoriteArtists) {
        FavoriteArtistsScreen(state.monthlyTopArtists, state.likedArtists, contentPadding) {
            onOpenCollection(LibrarySection.Artists, it)
        }
        return
    }
    val overview = state.section == LibrarySection.Overview
    LaunchedEffect(overview) {
        if (overview) query = ""
    }
    val search = query.trim()
    var likedArtistsOnly by rememberSaveable { mutableStateOf(false) }
    var likedGrouping by rememberSaveable { mutableStateOf(LikedGrouping.Flat) }
    fun visibleArtists(source: LibraryScreenUiState): LibraryScreenUiState =
        if (likedArtistsOnly && source.section == LibrarySection.Artists) {
            source.copy(artists = source.likedArtists, artistBrowseState = ArtistBrowseUiState.Ready)
        } else source
    val displayState = visibleArtists(state.copy(section = state.section.browseSection(), filter = state.filter.browseFilter()))
    var addTrackToPlaylistId by rememberSaveable { mutableStateOf<String?>(null) }
    val listContextKey = "library:${displayState.section}:${displayState.sort}:${displayState.filter}"
    val favorites = displayState.section == LibrarySection.Tracks && displayState.filter == LibraryFilter.Loved
    val grouping = if (favorites) likedGrouping else LikedGrouping.Flat
    val activeListContext = when {
        displayState.section == LibrarySection.Artists && likedArtistsOnly -> "$listContextKey:liked"
        grouping != LikedGrouping.Flat -> "$listContextKey:$grouping"
        else -> listContextKey
    }
    Column(Modifier.fillMaxSize().padding(top = contentPadding.calculateTopPadding() + 4.dp)) {
        if (unifiedSearchBar != null) {
            if (overview) unifiedSearchBar()
        } else Row(
            Modifier.fillMaxWidth().padding(horizontal = AutPlayTokens.dimensions.screenPadding),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = if (overview) "" else query,
                onValueChange = {
                    if (overview && it.isNotBlank()) {
                        onSectionChange(LibrarySection.Tracks)
                        onFilterChange(LibraryFilter.All)
                    }
                    query = it.take(200)
                },
                singleLine = true,
                placeholder = { Text(stringResource(R.string.personal_library_search)) },
                leadingIcon = { AutPlayPlatformIcon(AutPlayIcon.Search, null) },
                modifier = Modifier.weight(1f).testTag("personal-library-search"),
                trailingIcon = if (query.isEmpty()) null else { {
                    androidx.compose.material3.TextButton(onClick = { query = "" }) {
                        Text(stringResource(R.string.personal_search_clear))
                    }
                } },
            )
            LibraryImportAction(state.importingLocalTrack, onAddLocal, onRepairAccess, onOpenReview)
        }
        if (unifiedSearchResults != null) {
            unifiedSearchResults(PaddingValues(bottom = contentPadding.calculateBottomPadding()))
            return@Column
        }
        LibraryBrowseControls(displayState, onFilterChange, onSortChange,
            likedArtistsOnly, onArtistFilterChange = { likedArtistsOnly = it },
            grouping = grouping, onGroupChange = { likedGrouping = it })
        if (overview) {
            LibraryOverview(
                state = state.overview,
                albums = state.albums,
                playlists = state.playlists,
                contentPadding = contentPadding,
                onOpenFavorites = {
                    onSectionChange(LibrarySection.Tracks)
                    onFilterChange(LibraryFilter.Loved)
                },
                onOpenDevice = {
                    onSectionChange(LibrarySection.Tracks)
                    onFilterChange(LibraryFilter.OnDevice)
                },
                onPlayFavorites = onPlayFavorites,
                onOpenArtist = { onOpenCollection(LibrarySection.Artists, it) },
                onOpenArtists = { onSectionChange(LibrarySection.FavoriteArtists) },
                onSectionChange = onSectionChange,
                error = state.error,
            )
            return@Column
        }
        val locale = LocalConfiguration.current.locales[0]
        val zone = ZoneId.systemDefault()
        val unknownDate = stringResource(R.string.liked_unknown_date)
        val unknownGenre = stringResource(R.string.liked_unknown_genre)
        val groups = remember(displayState.tracks, grouping, locale, zone, unknownDate, unknownGenre) {
            groupLikedTracks(displayState.tracks, grouping, locale, zone, unknownDate, unknownGenre)
        }
        val listKeys = remember(displayState, groups) { libraryListKeys(displayState, groups) }
        val gridState = remember(activeListContext) { LazyGridState() }
        RestoreContentAnchor(activeListContext, listAnchor, listKeys, onListAnchorChange, gridState::scrollToItem) {
            val first = gridState.firstVisibleItemIndex
            gridState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                item.index >= first && LIBRARY_CONTENT_PREFIXES.any { (item.key as? String)?.startsWith(it) == true }
            }?.let { item ->
                ListAnchor(activeListContext, item.key as String, if (item.index == first) gridState.firstVisibleItemScrollOffset else 0)
            }
        }
        if (displayState.section == LibrarySection.Tracks && displayState.filter == LibraryFilter.Removed) {
            AutPlayChip(stringResource(R.string.library_removed_tracks), true, { onFilterChange(LibraryFilter.All) },
                Modifier.padding(horizontal = AutPlayTokens.dimensions.screenPadding))
        }
        if (search.isNotEmpty()) {
            val matches = searchPersonal?.let { find ->
                androidx.compose.runtime.key(find, displayState.section, displayState.filter, search) {
                    remember { find(displayState.section, displayState.filter, search) }
                        .collectAsState(initial = null).value
                }
            }
            PersonalLibraryMatches(search, matches?.let(::visibleArtists) ?: displayState, contentPadding,
                onSelect, onOpenCollection, onRemoveOrRestore, onLike)
            return@Column
        }
        val collections = displayState.section == LibrarySection.Albums || displayState.section == LibrarySection.Playlists
        LazyVerticalGrid(
            columns = if (collections) GridCells.Adaptive(132.dp) else GridCells.Fixed(1),
            modifier = Modifier.fillMaxWidth().weight(1f).testTag("library-product-list"),
            state = gridState,
            contentPadding = PaddingValues(
                start = AutPlayTokens.dimensions.screenPadding,
                end = AutPlayTokens.dimensions.screenPadding,
                bottom = contentPadding.calculateBottomPadding() + 16.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (favorites) {
                fullWidthItem(key = "library:favorites-header") {
                    CollectionWaveCard(libraryWaveAllowed, libraryWaveStarting, onStartLibraryWave)
                }
            }
            state.lastImportedTitle?.let { title ->
                fullWidthItem(key = "library:import-success:$title") {
                    Text(
                        stringResource(R.string.library_add_local_success, title),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            if (state.tracks.isEmpty() && displayState.section == LibrarySection.Tracks && displayState.filter == LibraryFilter.All) {
                fullWidthItem(key = "library:picker-help") {
                    Text(stringResource(R.string.local_audio_picker_hint), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (state.error) {
                fullWidthItem(key = "library:error") {
                    AutPlayStateSurface(
                        AutPlayStateKind.Error,
                        stringResource(R.string.state_error_body),
                    )
                }
            }
            when (displayState.section) {
                LibrarySection.Overview, LibrarySection.FavoriteArtists -> Unit
                LibrarySection.Tracks, LibrarySection.Offline, LibrarySection.Unavailable -> {
                    if (state.tracks.isEmpty()) {
                        fullWidthItem(key = "library:tracks-empty") {
                            AutPlayStateSurface(
                                AutPlayStateKind.Empty,
                                stringResource(when (displayState.filter) {
                                    LibraryFilter.Loved -> R.string.library_favorites_empty
                                    LibraryFilter.OnDevice -> R.string.library_on_device_empty
                                    LibraryFilter.Removed -> R.string.library_removed_empty
                                    else -> R.string.library_empty_body
                                }),
                            )
                        }
                    }
                    groups.forEach { group ->
                        if (group.headerKey != null && group.title != null) {
                            fullWidthItem(key = group.headerKey) {
                                Text(group.title, Modifier.padding(top = 12.dp).testTag(group.headerKey),
                                    style = MaterialTheme.typography.titleMedium)
                            }
                        }
                        gridItems(group.tracks, key = { "$LIBRARY_TRACK_PREFIX${it.id}" }) { track ->
                            if (displayState.filter == LibraryFilter.Removed) RemovedLibraryTrack(track, onRemoveOrRestore)
                            else LibraryTrackCard(
                                track, onSelect, onRemoveOrRestore, onLike,
                                onPlayNext, onAddToQueue, onDownload, onRepairAccess,
                                onAddToPlaylist = { addTrackToPlaylistId = it },
                                downloadsAvailable = !state.localMode,
                            )
                        }
                    }
                }
                LibrarySection.Artists -> when (displayState.artistBrowseState) {
                    ArtistBrowseUiState.Unavailable -> fullWidthItem(key = "library:artists-unavailable") {
                        AutPlayStateSurface(
                            AutPlayStateKind.Empty,
                            stringResource(R.string.library_artist_identity_unavailable),
                        )
                    }
                    ArtistBrowseUiState.Loading -> fullWidthItem(key = "library:artists-loading") {
                        AutPlayStateSurface(
                            AutPlayStateKind.Loading,
                            stringResource(R.string.library_artists_loading),
                        )
                    }
                    ArtistBrowseUiState.Error -> fullWidthItem(key = "library:artists-error") {
                        AutPlayStateSurface(
                            AutPlayStateKind.Error,
                            stringResource(R.string.library_artists_error),
                        )
                    }
                    ArtistBrowseUiState.Ready -> {
                        if (displayState.artists.isEmpty()) {
                            fullWidthItem(key = "library:artists-empty") {
                                AutPlayStateSurface(
                                    AutPlayStateKind.Empty,
                                    stringResource(if (likedArtistsOnly) R.string.library_liked_artists_empty else R.string.library_artists_empty),
                                )
                            }
                        }
                        gridItems(displayState.artists, key = { "$LIBRARY_ARTIST_PREFIX${it.id}" }) { artist ->
                            ArtistCard(artist) { onOpenCollection(LibrarySection.Artists, artist.id) }
                        }
                    }
                }
                LibrarySection.Albums -> collectionItems(state.albums, LibrarySection.Albums, LIBRARY_ALBUM_PREFIX, onOpenCollection)
                LibrarySection.Playlists -> {
                    fullWidthItem(key = "library:moments") { app.autplay.ui.playlist.MomentButton() }
                    collectionItems(state.playlists, LibrarySection.Playlists, LIBRARY_PLAYLIST_PREFIX, onOpenCollection)
                }
                LibrarySection.Review -> fullWidthItem(key = "library:review") {
                    AutPlayStateSurface(
                        if (state.reviewCount == 0) AutPlayStateKind.Empty else AutPlayStateKind.Offline,
                        if (state.reviewCount == 0) {
                            stringResource(R.string.library_review_empty)
                        } else {
                            pluralStringResource(R.plurals.library_review_count, state.reviewCount, state.reviewCount)
                        },
                        actionLabel = if (state.reviewCount > 0) stringResource(R.string.nav_import_review) else null,
                        onAction = if (state.reviewCount > 0) onOpenReview else null,
                    )
                }
            }
        }
    }
    addTrackToPlaylistId?.let { trackId ->
        AddTrackToPlaylistDialog(
            trackRefId = trackId,
            playlists = manualPlaylists,
            actions = manualPlaylistActions,
            onDismiss = { addTrackToPlaylistId = null },
        )
    }

}


@Composable
private fun PersonalLibraryMatches(query: String, state: LibraryScreenUiState, padding: PaddingValues,
    play: (String) -> Unit, open: (LibrarySection, String) -> Unit, restore: (String) -> Unit, onLike: (String) -> Unit) {
    fun matches(value: String?) = value?.contains(query, ignoreCase = true) == true
    val trackQuery = remember(query) { TrackTitleQuery(query) }
    val tracks = state.tracks.filter { state.section == LibrarySection.Tracks && (trackQuery.matches(it.title) || matches(it.artist)) }
    val artists = state.artists.filter { state.section == LibrarySection.Artists && app.autplay.application.artist.artistNameMatches(it.name, query) }
    val albums = state.albums.filter { state.section == LibrarySection.Albums && (matches(it.title) || matches(it.subtitle)) }
    val playlists = state.playlists.filter { state.section == LibrarySection.Playlists && matches(it.title) }
    LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = padding.calculateBottomPadding())) {
        if (tracks.isNotEmpty()) {
            items(tracks, key = { "track:${it.id}" }) { track ->
                if (state.filter == LibraryFilter.Removed) RemovedLibraryTrack(track, restore)
                else AutPlayTrackRow(track.title, track.artist, track.id, { play(track.id) }) {
                    LibraryTrackLike(track, onLike)
                }
            }
        }
        if (artists.isNotEmpty()) {
            items(artists, key = { "artist:${it.id}" }) { artist ->
                ArtistCard(artist) { open(LibrarySection.Artists, artist.id) }
            }
        }
        for ((section, rows) in listOf(LibrarySection.Albums to albums, LibrarySection.Playlists to playlists)) {
            if (rows.isEmpty()) continue
            items(rows, key = { "${section.name}:${it.id}" }) { row ->
                AutPlayCard(onClick = { open(section, row.id) }) { Column {
                    Text(row.title)
                    row.subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                } }
            }
        }
        if (tracks.isEmpty() && artists.isEmpty() && albums.isEmpty() && playlists.isEmpty())
            item { Text(stringResource(R.string.search_empty)) }
    }
}

private fun LazyGridScope.fullWidthItem(key: String, content: @Composable () -> Unit) {
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }
}

private fun LazyGridScope.collectionItems(
    collections: List<CoreCollectionUiItem>,
    section: LibrarySection,
    keyPrefix: String,
    onOpenCollection: (LibrarySection, String) -> Unit,
) {
    if (collections.isEmpty()) {
        fullWidthItem(key = "${keyPrefix}empty") {
            AutPlayStateSurface(AutPlayStateKind.Empty, stringResource(R.string.library_collection_empty))
        }
    }
    gridItems(collections, key = { "$keyPrefix${it.id}" }) { collection ->
        val count = collection.itemCount?.let { pluralStringResource(R.plurals.ui_library_refresh_collection_track_count, it, it) }
        CollectionCoverTile(collection.title, collection.artworkTrackId, collection.subtitle, Modifier.testTag("$keyPrefix${collection.id}"),
            caption = listOfNotNull(releaseYear(collection.releaseDate), count).joinToString(" · ").ifEmpty { null }, catalogCoverId = collection.releaseMbid) {
            onOpenCollection(section, collection.id)
        }
    }
}

private const val SEARCH_RESULT_PREFIX = "search-result:"
private const val SEARCH_VAULT_RESULT_PREFIX = "search-vault-result:"
private const val LIBRARY_TRACK_PREFIX = "library-track:"
private const val LIBRARY_ARTIST_PREFIX = "library-artist:"
private const val LIBRARY_ALBUM_PREFIX = "library-album:"
private const val LIBRARY_PLAYLIST_PREFIX = "library-playlist:"
private val LIBRARY_CONTENT_PREFIXES = setOf(
    LIBRARY_TRACK_PREFIX,
    LIBRARY_ARTIST_PREFIX,
    LIBRARY_ALBUM_PREFIX,
    LIBRARY_PLAYLIST_PREFIX,
)

internal val SearchTrackRow.libraryKey: String get() =
    local?.let { SEARCH_RESULT_PREFIX + it.id } ?: SEARCH_VAULT_RESULT_PREFIX + checkNotNull(vault).id

internal fun searchSourceLabel(offline: Boolean, server: Boolean, playable: Boolean?): Int = when {
    offline && server -> R.string.search_source_both_offline
    offline -> R.string.search_source_phone_offline
    playable == true -> R.string.search_source_server_online
    playable == false -> R.string.search_source_server_unavailable
    server -> R.string.search_source_server_metadata
    else -> R.string.search_source_library_metadata
}

private fun searchListKeys(
    state: SearchScreenUiState,
    showQueryField: Boolean,
    automaticRequest: Boolean,
    internetActive: Boolean,
    showInternetButton: Boolean,
    showCount: Boolean,
    showEmpty: Boolean,
    albums: List<SearchAlbum>,
    playlists: List<CoreCollectionUiItem>,
    rows: List<SearchTrackRow>,
    internetKeys: List<String>,
    auto: VaultAutoResults?,
    showNextPage: Boolean,
    showInternetAuto: Boolean,
): List<String> = buildList {
    if (showQueryField) add("search:query")
    if (showQueryField) add("search:kind")
    if (state.kind == LibrarySearchKind.Artist) return@buildList
    if (showInternetAuto) add("search:internet-auto")
    auto?.best?.forEach { add(it.key) }
    if (automaticRequest) { add("search:internet"); addAll(internetKeys) }
    if (state.loading || (state.vaultAvailable && state.vaultLoading)) add("search:loading")
    if (state.error) add("search:error")
    if (state.vaultAvailable && state.vaultError) add("search:vault-error")
    if (showCount) add("search:count")
    if (showEmpty && (state.searched || state.vaultSearched)) add("search:empty")
    if (showInternetButton) add("search:internet-action")
    if (internetActive && !automaticRequest) { add("search:internet"); addAll(internetKeys) }
    albums.forEach { add("search:Albums:${it.key}") }
    playlists.forEach { add("search:Playlists:${it.id}") }
    if (auto != null) auto.more.forEach { add(it.key) } else rows.forEach { add(it.libraryKey) }
    if (showNextPage) add("search:vault-more")
}

internal fun libraryListKeys(state: LibraryScreenUiState, groups: List<LikedTrackGroup>): List<String> = buildList {
    if (state.section == LibrarySection.Tracks && state.filter == LibraryFilter.Loved) add("library:favorites-header")
    state.lastImportedTitle?.let { add("library:import-success:$it") }
    if (state.tracks.isEmpty() && state.section == LibrarySection.Tracks && state.filter == LibraryFilter.All) add("library:picker-help")
    if (state.error) add("library:error")
    when (state.section) {
        LibrarySection.Overview, LibrarySection.FavoriteArtists -> Unit
        LibrarySection.Tracks, LibrarySection.Offline, LibrarySection.Unavailable -> {
            if (state.tracks.isEmpty()) add("library:tracks-empty")
            groups.forEach { group ->
                group.headerKey?.let { add(it) }
                group.tracks.forEach { add("$LIBRARY_TRACK_PREFIX${it.id}") }
            }
        }
        LibrarySection.Artists -> when (state.artistBrowseState) {
            ArtistBrowseUiState.Unavailable -> add("library:artists-unavailable")
            ArtistBrowseUiState.Loading -> add("library:artists-loading")
            ArtistBrowseUiState.Error -> add("library:artists-error")
            ArtistBrowseUiState.Ready -> {
                if (state.artists.isEmpty()) add("library:artists-empty")
                state.artists.forEach { add("$LIBRARY_ARTIST_PREFIX${it.id}") }
            }
        }
        LibrarySection.Albums -> {
            if (state.albums.isEmpty()) add("${LIBRARY_ALBUM_PREFIX}empty")
            state.albums.forEach { add("$LIBRARY_ALBUM_PREFIX${it.id}") }
        }
        LibrarySection.Playlists -> {
            add("library:moments")
            if (state.playlists.isEmpty()) add("${LIBRARY_PLAYLIST_PREFIX}empty")
            state.playlists.forEach { add("$LIBRARY_PLAYLIST_PREFIX${it.id}") }
        }
        LibrarySection.Review -> add("library:review")
    }
}

@Composable
private fun rememberStableAnchorListState(
    contextKey: String,
    persistedAnchor: ListAnchor?,
    orderedKeys: List<String>,
    contentPrefixes: Set<String>,
    onAnchorChange: (ListAnchor) -> Unit,
): LazyListState {
    val listState = remember(contextKey) { LazyListState() }
    RestoreContentAnchor(contextKey, persistedAnchor, orderedKeys, onAnchorChange, listState::scrollToItem) {
        val first = listState.firstVisibleItemIndex
        listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
            item.index >= first && contentPrefixes.any { (item.key as? String)?.startsWith(it) == true }
        }?.let { item ->
            ListAnchor(contextKey, item.key as String, if (item.index == first) listState.firstVisibleItemScrollOffset else 0)
        }
    }
    return listState
}

@Composable
private fun RestoreContentAnchor(
    contextKey: String,
    persistedAnchor: ListAnchor?,
    orderedKeys: List<String>,
    onAnchorChange: (ListAnchor) -> Unit,
    scrollTo: suspend (Int, Int) -> Unit,
    visibleAnchor: () -> ListAnchor?,
) {
    var restored by remember(contextKey) { mutableStateOf(false) }
    val report by rememberUpdatedState(onAnchorChange)
    LaunchedEffect(contextKey, persistedAnchor, orderedKeys) {
        if (restored) return@LaunchedEffect
        val anchor = persistedAnchor?.takeIf { it.contextKey == contextKey }
        if (anchor != null) {
            val index = orderedKeys.indexOf(anchor.itemKey)
            if (index < 0) return@LaunchedEffect
            scrollTo(index, anchor.scrollOffset.coerceAtLeast(0))
        }
        restored = true
    }
    LaunchedEffect(contextKey, orderedKeys, restored) {
        if (restored) snapshotFlow(visibleAnchor).collect { anchor -> if (anchor != null) report(anchor) }
    }
}

@Composable
private fun RemovedLibraryTrack(track: CoreTrackUiItem, restore: (String) -> Unit) {
    AutPlayCard(modifier = Modifier.testTag("removed-track-" + track.id)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(track.title)
                track.artist?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            androidx.compose.material3.TextButton(onClick = { restore(track.id) }) {
                Text(stringResource(R.string.action_restore))
            }
        }
    }
}

@Composable
private fun LibraryTrackCard(
    track: CoreTrackUiItem,
    onPlay: (String) -> Unit,
    onRemoveOrRestore: (String) -> Unit,
    onLike: (String) -> Unit,
    onPlayNext: (String) -> Unit,
    onAddToQueue: (String) -> Unit,
    onDownload: (String) -> Unit,
    onRepairAccess: () -> Unit,
    onAddToPlaylist: (String) -> Unit,
    downloadsAvailable: Boolean,
) {
    AutPlayTrackRow(
        title = track.title,
        artist = track.artist,
        trackId = track.id,
        onPlay = { onPlay(track.id) },
        selected = track.selected,
        modifier = Modifier.testTag("library-track-${track.id}"),
    ) {
        if (downloadsAvailable) app.autplay.ui.downloads.InlineTrackDownload(track.id, track.downloaded) { onDownload(track.id) }
        LibraryTrackLike(track, onLike)
        TrackActionsMenu(Modifier.testTag("library-actions-${track.id}")) { dismiss ->
            DropdownMenuItem(
                text = { Text(stringResource(R.string.queue_play_next)) },
                onClick = { dismiss(); onPlayNext(track.id) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.queue_add_to_end)) },
                onClick = { dismiss(); onAddToQueue(track.id) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.playlist_add_selected)) },
                onClick = { dismiss(); onAddToPlaylist(track.id) },
            )
            if (track.permissionRevoked) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_choose_folder_again)) },
                    onClick = { dismiss(); onRepairAccess() },
                )
            }
            if (track.canRemove) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_remove)) },
                    onClick = { dismiss(); onRemoveOrRestore(track.id) },
                )
            }
        }
    }
}

@Composable
private fun LibraryTrackLike(track: CoreTrackUiItem, onLike: (String) -> Unit) {
    AutPlayIconButton(
        icon = if (track.loved) AutPlayIcon.FavoriteFilled else AutPlayIcon.Favorite,
        labelRes = if (track.loved) R.string.action_liked else R.string.action_like,
        onClick = { onLike(track.id) },
        modifier = Modifier.testTag("library-like-${track.id}").semantics { selected = track.loved },
        tint = if (track.loved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
internal fun librarySectionLabel(section: LibrarySection): String = stringResource(
    when (section) {
        LibrarySection.Overview -> R.string.library_title
        LibrarySection.Tracks -> R.string.library_section_tracks
        LibrarySection.Artists, LibrarySection.FavoriteArtists -> R.string.library_section_artists
        LibrarySection.Albums -> R.string.library_section_albums
        LibrarySection.Playlists -> R.string.library_section_playlists
        LibrarySection.Offline -> R.string.library_section_offline
        LibrarySection.Unavailable -> R.string.library_section_unavailable
        LibrarySection.Review -> R.string.library_section_review
    },
)

@Composable
internal fun librarySortLabel(sort: LibrarySort): String = stringResource(
    when (sort) {
        LibrarySort.RecentlyAdded -> R.string.library_sort_recent
        LibrarySort.Title -> R.string.library_sort_title
        LibrarySort.Artist -> R.string.library_sort_artist
    },
)

@Composable
private fun TrackRow(title: String, artist: String, detail: String?, trackId: String? = null) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        AutPlayArtwork(title, trackId = trackId)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(artist, color = AutPlayTokens.colors.mutedText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail != null) Text(detail, style = MaterialTheme.typography.labelMedium, color = AutPlayTokens.colors.mutedText)
        }
    }
}
