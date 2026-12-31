package app.autplay

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.ui.AutPlayAdaptiveShell
import app.autplay.ui.CoreProductDetailScreen
import app.autplay.ui.CoreProductDetailUiState
import app.autplay.ui.CoreProductRouteActions
import app.autplay.ui.CoreProductRouteRenderer
import app.autplay.ui.HomeScreenUiState
import app.autplay.ui.LibraryScreenUiState
import app.autplay.ui.SearchScreenUiState
import app.autplay.ui.UiDestination
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import app.autplay.ui.core.LibraryFilter
import app.autplay.ui.core.LibrarySection
import app.autplay.ui.core.ListAnchor
import app.autplay.ui.player.NowPlayingRouteActions
import app.autplay.ui.player.NowPlayingRouteRenderer
import app.autplay.ui.player.PlayerServerConnection
import app.autplay.ui.player.PlaybackMiniPlayer
import app.autplay.ui.player.PlaybackPreferenceUiState
import app.autplay.ui.player.rememberArtworkRouteTint
import app.autplay.ui.player.rememberArtworkPalette
import app.autplay.ui.mistBackground
import app.autplay.ui.rememberCatalogBitmap
import app.autplay.ui.rememberTrackArtworkBitmap
import app.autplay.ui.rememberTrackOrArtistArtworkBitmap
import app.autplay.ui.queue.QueueEditorPanel
import app.autplay.ui.queue.QueueEditorUiState
import app.autplay.ui.history.HistoryScreen
import app.autplay.ui.history.HistoryUiActions
import app.autplay.ui.history.HistoryUiState
import app.autplay.ui.downloads.DownloadsScreen
import app.autplay.ui.downloads.DownloadsUiActions
import app.autplay.ui.downloads.LocalLibraryDownloadStatus
import app.autplay.ui.downloads.currentDownloadsByTrack
import app.autplay.ui.downloads.libraryDownloadStatus
import app.autplay.ui.downloads.rememberAudioSearches
import app.autplay.ui.downloads.rememberBatchDownloads

internal data class MainAdaptiveShellState(
    val destination: UiDestination,
    val previousDestination: UiDestination?,
    val unreadSyncConflicts: Int,
    val navigationCanGoBack: Boolean,
    val hasVisibleCoreDetail: Boolean,
    val playerState: PlaybackPresentationState,
    val currentTrackRefId: String?,
    val currentTrackLiked: Boolean,
    val coreDetailState: CoreProductDetailUiState,
    val selectedDetail: DetailTarget?,
    val homeState: HomeScreenUiState,
    val homeSwipeTargets: app.autplay.ui.HomeSwipeTargets,
    val searchState: SearchScreenUiState,
    val libraryState: LibraryScreenUiState,
    val searchListAnchor: ListAnchor?,
    val libraryListAnchor: ListAnchor?,
    val coreRouteActions: CoreProductRouteActions,
    val queueState: QueueEditorUiState,
    val nowPlayingFeedbackEnabled: Boolean,
    val nowPlayingPreference: PlaybackPreferenceUiState,
    val sleepTimerRemainingMinutes: Int?,
    val stopAfterCurrentTrackActive: Boolean,
    val nowPlayingActions: NowPlayingRouteActions,
    val historyState: HistoryUiState,
    val historyActions: HistoryUiActions,
    val downloadsPendingIntentId: String?,
    val canDownloadSelected: Boolean,
    val downloadsActions: DownloadsUiActions,
    val activeArtistDownloads: List<app.autplay.ui.downloads.ActiveArtistDownload> = emptyList(),
    val openArtistDownload: (app.autplay.ui.downloads.ActiveArtistDownload) -> Unit = {},
    val legacyState: LegacySecondaryRouteState,
    val legacyActions: LegacySecondaryRouteActions,
    val preparingDownloads: Set<String> = emptySet(),
    val playerConnection: PlayerServerConnection = PlayerServerConnection.Offline,
)

internal data class MainAdaptiveShellActions(
    val dismissCommandError: () -> Unit,
    val navigate: (UiDestination) -> Unit,
    val navigateBack: () -> Unit,
    val closeCoreDetail: () -> Unit,
    val togglePlayPause: () -> Unit,
    val skipHomeTrack: (Boolean) -> Unit,
    val setMiniPlayerObserving: (Boolean) -> Unit,
    val playTrack: (String) -> Unit,
    val playPlaylistEntry: (String) -> Unit,
    val removeOrRestore: (String) -> Unit,
    val likeTrack: (String) -> Unit,
    val downloadTrack: (String) -> Unit,
    val repairAccess: () -> Unit,
    val openReview: () -> Unit,
    val openDetail: (DetailTarget) -> Unit,
    val dismissMiniPlayer: () -> Unit,
)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun MainAdaptiveShell(
    state: MainAdaptiveShellState,
    actions: MainAdaptiveShellActions,
) {
    val detail = state.selectedDetail.takeIf { state.destination == UiDestination.Library && state.hasVisibleCoreDetail }
    val artistTitle = when (detail?.kind) {
        DetailKind.Artist -> state.coreDetailState.artist?.summary?.name ?: detail.label
        DetailKind.CatalogArtistTracks -> detail.label
        else -> null
    }
    var artistCollapsed by remember(detail?.kind, detail?.stableId) { mutableStateOf(false) }
    val useMist = state.destination == UiDestination.Home || state.destination == UiDestination.Library
    val edition = state.coreDetailState.albumTracklist?.result?.edition
    val albumArt = if (detail?.kind == DetailKind.Release || detail?.kind == DetailKind.CatalogRelease) {
        rememberCatalogBitmap(edition?.id ?: state.coreDetailState.release?.releaseMbid ?:
            detail.stableId.takeIf { detail.kind == DetailKind.CatalogRelease }, discogs = edition?.source == "discogs")
            ?: rememberTrackArtworkBitmap(state.coreDetailState.release?.artworkTrackId)
    } else null
    val artwork = albumArt ?: if (state.playerState.mediaId != null && state.destination != UiDestination.NowPlaying) {
        rememberTrackOrArtistArtworkBitmap(
            state.currentTrackRefId, state.playerState.artist, state.nowPlayingActions.artists.firstOrNull(),
        )
    } else null
    val backdropTint = if (!useMist && state.destination != UiDestination.NowPlaying) rememberArtworkRouteTint(artwork) else null
    val trackDownloads = androidx.compose.runtime.remember(state.legacyState.downloads) {
        state.legacyState.downloads.currentDownloadsByTrack()
    }
    val nowPlayingDownload = trackDownloads[state.playerState.localTrackRefId]
    val batches = if (state.destination == UiDestination.Library || state.destination == UiDestination.Downloads)
        rememberBatchDownloads(state.nowPlayingActions.recoveryBinding) else emptyList()
    val downloadStatus = if (state.destination == UiDestination.Library) {
        val searches = rememberAudioSearches(state.nowPlayingActions.recoveryBinding)
        remember(trackDownloads, state.preparingDownloads, batches, state.activeArtistDownloads, searches) {
            libraryDownloadStatus(trackDownloads.values, state.preparingDownloads, batches,
                state.activeArtistDownloads, searches.map { it.work.state })
        }
    } else null
    val accountPages = remember(state.destination) {
        if (state.destination == UiDestination.SettingsAccount) app.autplay.ui.profilepairing.AccountNavigationHost() else null
    }
    androidx.compose.runtime.CompositionLocalProvider(app.autplay.ui.LocalDeveloperMode provides state.legacyState.settings.developerMode,
        app.autplay.ui.profilepairing.LocalAccountNavigationHost provides accountPages,
        LocalLibraryDownloadStatus provides downloadStatus,
        app.autplay.ui.downloads.LocalPreparingDownloads provides state.preparingDownloads,
        app.autplay.ui.downloads.LocalTrackDownloads provides trackDownloads) {
    AutPlayAdaptiveShell(
        selectedDestination = state.destination,
        backdropTint = backdropTint,
        modifier = if (useMist) androidx.compose.ui.Modifier.mistBackground(rememberArtworkPalette(artwork)) else androidx.compose.ui.Modifier,
        transparentBackdrop = useMist,
        artistDetailTitle = artistTitle,
        accountSectionTitle = accountPages?.title,
        artistDetailCollapsed = artistCollapsed,
        librarySectionTitle = if (detail == null && state.destination == UiDestination.Library) {
            when {
                state.libraryState.section == LibrarySection.FavoriteArtists -> stringResource(R.string.library_most_listened_artists)
                state.libraryState.section == LibrarySection.Tracks && state.libraryState.filter == LibraryFilter.Loved ->
                    stringResource(R.string.library_liked_title)
                state.libraryState.section == LibrarySection.Tracks && state.libraryState.filter == LibraryFilter.OnDevice ->
                    stringResource(R.string.library_on_device)
                else -> app.autplay.ui.librarySectionLabel(state.libraryState.section)
            }
        } else null,
        activeArtistDownloadCount = state.activeArtistDownloads.count { !it.failed },
        playerReturnDestination = state.previousDestination ?: UiDestination.Home,
        onDestinationSelected = actions.navigate,
        unreadSyncConflicts = state.unreadSyncConflicts,
        canNavigateBack = accountPages?.onBack != null || state.hasVisibleCoreDetail || state.navigationCanGoBack,
        onNavigateBack = {
            val nested = accountPages?.onBack
            when {
                nested != null -> nested()
                state.hasVisibleCoreDetail -> actions.closeCoreDetail()
                else -> actions.navigateBack()
            }
        },
        onNowPlayingClick = { actions.navigate(UiDestination.NowPlaying) },
        snackbarHost = {
            app.autplay.ui.CommandErrorBanner(state.legacyState.stableError, actions.dismissCommandError)
        },
        nowPlayingAvailable = shouldShowPersistentPlayerChrome(
            destination = state.destination,
            hasMedia = state.playerState.mediaId != null && !state.playerState.miniPlayerDismissed,
        ),
        nowPlayingBar = {
            if (state.playerState.mediaId != null && !state.playerState.miniPlayerDismissed) {
                PlaybackMiniPlayer(
                    state = state.playerState,
                    onOpen = { actions.navigate(UiDestination.NowPlaying) },
                    onTogglePlayPause = actions.togglePlayPause,
                    onObservingChanged = actions.setMiniPlayerObserving,
                    liked = state.currentTrackLiked,
                    likeEnabled = state.currentTrackRefId != null,
                    onLike = { state.currentTrackRefId?.let(actions.likeTrack) },
                    onDismiss = actions.dismissMiniPlayer,
                    onOpenAlbum = state.nowPlayingActions.openAlbum,
                    artworkArtist = state.nowPlayingActions.artists.firstOrNull(),
                    onPrevious = {
                        if (state.playerState.previousMediaId != null) state.nowPlayingActions.previous()
                        else actions.skipHomeTrack(false)
                    },
                    onNext = {
                        if (state.playerState.nextMediaId != null) state.nowPlayingActions.next()
                        else actions.skipHomeTrack(true)
                    },
                    swipeTargets = state.homeSwipeTargets,
                )
            }
        },
        detailPane = {
            if (state.destination == UiDestination.Library && state.selectedDetail != null &&
                state.selectedDetail.kind != app.autplay.ui.core.DetailKind.Track
            ) {
                CoreProductDetailScreen(
                    state = state.coreDetailState,
                    onPlayTrack = actions.playTrack,
                    onPlayPlaylistEntry = actions.playPlaylistEntry,
                    onPlayReleaseEntry = state.coreRouteActions.playReleaseEntry,
                    onPlayNext = state.coreRouteActions.playNext,
                    onAddToQueue = state.coreRouteActions.addToQueue,
                    manualPlaylists = state.coreRouteActions.manualPlaylists,
                    manualPlaylistActions = state.coreRouteActions.manualPlaylistActions,
                    onRemoveOrRestore = actions.removeOrRestore,
                    onLike = actions.likeTrack,
                    onDownload = actions.downloadTrack,
                    onRepairAccess = actions.repairAccess,
                    onOpenReview = actions.openReview,
                    onOpenDetail = actions.openDetail,
                    onArtistCollapsed = { artistCollapsed = it },
                    onPlaylistBack = actions.closeCoreDetail,
                )
            } else {
                QueueEditorPanel(state.queueState, state.nowPlayingActions.queue)
            }
        },
    ) { _, contentPadding, widthClass ->
        when (state.destination) {
            UiDestination.Home, UiDestination.Search, UiDestination.Library -> CoreProductRouteRenderer(
                destination = state.destination,
                widthClass = widthClass,
                contentPadding = contentPadding,
                homeState = state.homeState,
                searchState = state.searchState,
                libraryState = state.libraryState,
                detailState = state.coreDetailState,
                selectedDetail = state.selectedDetail,
                searchListAnchor = state.searchListAnchor,
                libraryListAnchor = state.libraryListAnchor,
                actions = state.coreRouteActions,
                playerState = state.playerState,
                currentTrackRefId = state.currentTrackRefId,
                currentTrackLiked = state.currentTrackLiked,
                onOpenNowPlaying = { actions.navigate(UiDestination.NowPlaying) },
                onTogglePlayPause = actions.togglePlayPause,
                onPreviousTrack = { actions.skipHomeTrack(false) },
                onNextTrack = { actions.skipHomeTrack(true) },
                homeSwipeTargets = state.homeSwipeTargets,
                onArtistCollapsed = { artistCollapsed = it },
                onPlaylistBack = actions.closeCoreDetail,
            )
            UiDestination.NowPlaying -> NowPlayingRouteRenderer(
                serverConnection = state.playerConnection,
                downloadState = if (state.playerState.localTrackRefId in state.preparingDownloads) "REQUESTED" else nowPlayingDownload?.state,
                transferId = nowPlayingDownload?.transferId,
                state = state.playerState,
                swipeTargets = state.homeSwipeTargets,
                onPrevious = {
                    if (state.homeSwipeTargets.previous != null) actions.skipHomeTrack(false)
                    else state.nowPlayingActions.previous()
                },
                onNext = {
                    if (state.homeSwipeTargets.next != null) actions.skipHomeTrack(true)
                    else state.nowPlayingActions.next()
                },
                feedbackEnabled = state.nowPlayingFeedbackEnabled,
                preference = state.nowPlayingPreference,
                sleepTimerRemainingMinutes = state.sleepTimerRemainingMinutes,
                stopAfterCurrentTrackActive = state.stopAfterCurrentTrackActive,
                queueState = state.queueState,
                onOpenHistory = { actions.navigate(UiDestination.History) },
                onOpenSettings = { actions.navigate(UiDestination.Settings) },
                actions = state.nowPlayingActions,
                modifier = Modifier.padding(contentPadding),
            )
            UiDestination.History -> HistoryScreen(
                state = state.historyState,
                actions = state.historyActions.copy(openPlayer = { actions.navigate(UiDestination.NowPlaying) }),
                contentPadding = contentPadding,
            )
            UiDestination.Downloads -> DownloadsScreen(
                downloads = state.legacyState.downloads,
                pendingIntentId = state.downloadsPendingIntentId,
                canDownloadSelected = state.canDownloadSelected,
                actions = state.downloadsActions,
                downloadOnMeteredNetwork = state.legacyState.settings.downloadOnMeteredNetwork,
                contentPadding = contentPadding,
                activeArtistDownloads = state.activeArtistDownloads,
                batches = batches,
                openArtistDownload = state.openArtistDownload,
                recoveryBinding = state.nowPlayingActions.recoveryBinding,
            )
            else -> LegacySecondaryRouteRenderer(
                state = state.legacyState,
                actions = state.legacyActions,
                contentPadding = contentPadding,
            )
        }
    }
    }
}

internal fun shouldShowPersistentPlayerChrome(destination: UiDestination, hasMedia: Boolean): Boolean =
    hasMedia && destination != UiDestination.Home && destination != UiDestination.NowPlaying
