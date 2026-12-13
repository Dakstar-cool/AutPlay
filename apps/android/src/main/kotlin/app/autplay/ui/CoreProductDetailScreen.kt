package app.autplay.ui

import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.server.InternetMetadataBrowseTarget
import app.autplay.application.server.InternetMetadataDiscoveryEntity
import app.autplay.application.server.InternetMetadataDiscoveryCard
import app.autplay.R
import app.autplay.application.artist.ArtistAppearance
import app.autplay.application.artist.ArtistCredit
import app.autplay.application.artist.ArtistDetail
import app.autplay.application.artist.ArtistLocalTarget
import app.autplay.application.library.CorePlaylistDetail
import app.autplay.application.library.CoreAlbumTrackIdentity
import app.autplay.application.library.CoreReleaseDetail
import app.autplay.application.library.CoreTrackDetail
import app.autplay.application.library.CoreTrackDetailCapability
import app.autplay.application.library.CoreTrackAvailability
import app.autplay.ui.core.DetailTarget
import app.autplay.ui.core.DetailKind
import app.autplay.ui.playlist.AddTrackToPlaylistDialog
import app.autplay.ui.playlist.ManualPlaylistActions
import app.autplay.ui.playlist.PlaylistDetailScreen
import app.autplay.ui.playlist.PendingPlaylistRemovals
import app.autplay.ui.playlist.localizedPlaylistText
import app.autplay.ui.playlist.ManualPlaylistUi
import java.text.NumberFormat
import kotlin.math.ceil

public data class CoreProductDetailUiState(
    public val target: DetailTarget?,
    public val loading: Boolean = false,
    public val error: Boolean = false,
    public val track: CoreTrackDetail? = null,
    public val release: CoreReleaseDetail? = null,
    public val playlist: CorePlaylistDetail? = null,
    public val updatePlaylistViewport: (String?, Int, Int) -> Unit = { _, _, _ -> },
    public val pendingPlaylistRemovals: PendingPlaylistRemovals? = null,
    public val artist: ArtistDetail? = null,
    public val artistMbid: String? = null,
    public val localArtistAlbums: List<app.autplay.application.library.CoreReleaseSummary> = emptyList(),
    public val publicEditions: List<InternetMetadataDiscoveryCard> = emptyList(),
    public val publicRecordings: List<InternetMetadataDiscoveryCard> = emptyList(),
    public val publicCounts: Map<String, Long> = emptyMap(),
    public val libraryRecordings: Map<String, String> = emptyMap(),
    public val recordingsIncomplete: Boolean = false,
    public val recordingsLoading: Boolean = false,
    public val albumsLoading: Boolean = false,
    public val albumsIncomplete: Boolean = false,
    public val retryAlbums: () -> Unit = {},
    public val retryRecordings: () -> Unit = {},
    public val ranking: Map<String, Long> = emptyMap(),
    public val artistAppearances: List<ArtistAppearance> = emptyList(),
    public val subjectArtistCredits: List<ArtistCredit> = emptyList(),
    public val collectionLiked: Boolean? = null,
    public val artistPlaybackTracks: List<String> = emptyList(),
    public val playArtistTracks: (artistId: String, name: String, trackIds: List<String>) -> Unit = { _, _, _ -> },
    public val albumPlayback: app.autplay.AlbumPlaybackActions? = null,
    public val setCollectionLiked: (Boolean) -> Unit = {},
    public val albumArtwork: Map<String, String?> = emptyMap(),
    public val serverOverview: app.autplay.ArtistOverview? = null,
    public val overviewLoading: Boolean = false,
    public val moreArtistAlbums: Boolean = false,
    public val moreArtistRecordings: Boolean = false,
    public val expandArtistCatalog: () -> Unit = {},
    public val navigationDepth: Int = 0,
    public val albumTracklist: AlbumTracklistState? = null,
    public val albumFocusTrack: CoreAlbumTrackIdentity? = null,
    public val playingAlbumTrack: CoreAlbumTrackIdentity? = null,
    public val retry: (() -> Unit)? = null,
    public val playlistTrackPreference: ((String) -> kotlinx.coroutines.flow.Flow<String?>)? = null,
    public val playlistOnDevice: Set<String> = emptySet(),
    public val playlistCanDownload: Boolean = false,
)

@Composable
@OptIn(ExperimentalLayoutApi::class)
public fun CoreProductDetailScreen(
    state: CoreProductDetailUiState,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    onPlayTrack: (String) -> Unit = {},
    onPlayPlaylistEntry: (String) -> Unit = {},
    onPlayReleaseEntry: ((String) -> Unit)? = null,
    onRemoveOrRestore: (String) -> Unit = {},
    onLike: (String) -> Unit = {},
    /** Opens an exact-target playlist chooser; the caller owns the local mutation. */
    onAddToPlaylist: (String) -> Unit = {},
    onPlayNext: (String) -> Unit = {},
    onAddToQueue: (String) -> Unit = {},
    manualPlaylists: List<ManualPlaylistUi> = emptyList(),
    manualPlaylistActions: ManualPlaylistActions = ManualPlaylistActions(),
    onDownload: (String) -> Unit = {},
    onRepairAccess: () -> Unit = {},
    onOpenReview: () -> Unit = {},
    onOpenDetail: (DetailTarget) -> Unit = {},
    onArtistCollapsed: (Boolean) -> Unit = {},
) {
    var addTrackToPlaylistId by remember { mutableStateOf<String?>(null) }
    var trackLimit by rememberSaveable(state.target?.stableId) { androidx.compose.runtime.mutableIntStateOf(25) }
    var selectedCard by remember(state.target) { mutableStateOf<InternetMetadataDiscoveryCard?>(null) }
    var showCatalogueActions by rememberSaveable(state.target?.stableId) { mutableStateOf(false) }
    selectedCard?.let { card ->
        AutPlayDialog(onDismissRequest = { selectedCard = null }, title = { Text(card.title) }, text = {
            androidx.compose.foundation.lazy.LazyColumn {
                item { InternetMetadataDiscoverySection(card.title, LibrarySearchKind.Artist, 1,
                    onPlaylistTrack = { selectedCard = null; addTrackToPlaylistId = it }, initialCard = card) }
            }
        }, confirmButton = {
            androidx.compose.material3.TextButton(onClick = { selectedCard = null }) { Text(stringResource(android.R.string.cancel)) }
        })
    }
    val playlistText = localizedPlaylistText()
    val appearances = remember(state.artistAppearances) { state.artistAppearances.distinctBy { it.subjectType to it.displayKey } }
    val recordings = rememberArtistRecordings(state)
    val albums = remember(appearances, state.publicEditions, state.localArtistAlbums) {
        artistAlbums(appearances, state.publicEditions, state.localArtistAlbums)
    }
    val guests = remember(recordings) { recordings.filter { it.guest } }
    val personal = remember(recordings) {
        recordings.filter { (it.local?.listenCount ?: 0) > 0 }.sortedByDescending { it.local?.listenCount }
    }
    var heardLimit by rememberSaveable(state.target?.stableId) { androidx.compose.runtime.mutableIntStateOf(5) }
    val catalogVisits = remember { android.util.LruCache<CatalogArtistVisitKey, CatalogArtistVisit>(8) }
    val viewStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val depth = state.navigationDepth
    var lastDepth by rememberSaveable { mutableIntStateOf(depth) }
    SideEffect {
        for (popped in (depth + 1)..lastDepth) viewStates.removeState(popped)
        lastDepth = depth
    }
    viewStates.SaveableStateProvider(depth) {
    if (state.playlist != null && !state.loading && !state.error) {
        key(state.playlist.localPlaylistId) {
            PlaylistDetailScreen(state.playlist, contentPadding,
                manualPlaylistActions.copy(playEntry = onPlayPlaylistEntry),
                state.pendingPlaylistRemovals, state.updatePlaylistViewport,
                state.playlistTrackPreference, state.playlistOnDevice, state.playlistCanDownload, onLike, onDownload)
        }
        return@SaveableStateProvider
    }
    if (state.target?.kind == DetailKind.ArtistAlbums && state.artist != null && !state.loading && !state.error) {
        LazyVerticalGrid(columns = GridCells.Adaptive(132.dp),
            state = key(state.target.stableId) { rememberLazyGridState() },
            modifier = Modifier.padding(contentPadding).fillMaxWidth().testTag("collection-details"),
            contentPadding = PaddingValues(AutPlayTokens.dimensions.screenPadding),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                DetailHeading(stringResource(R.string.library_section_albums), state.artist.summary.name)
            }
            gridItems(albums, key = { it.key }) { album ->
                ArtistAlbumCover(album, state.albumArtwork, Modifier.fillMaxWidth(), onOpenDetail)
            }
            if (state.albumsLoading) item(span = { GridItemSpan(maxLineSpan) }) { ArtistMetadataProgress(state) }
            else if (albums.isEmpty() && !state.albumsIncomplete) item(span = { GridItemSpan(maxLineSpan) }) {
                Text(stringResource(R.string.library_collection_empty))
            }
            if (state.albumsIncomplete) item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    CatalogueErrorText("music_catalogue_unavailable")
                    OutlinedButton(onClick = state.retryAlbums) { Text(stringResource(R.string.music_retry)) }
                }
            }
        }
        return@SaveableStateProvider
    }
    val listState = key(state.target?.kind, state.target?.stableId) { rememberLazyListState() }
    val density = LocalDensity.current
    var beforeAlbumPadding by remember(listState) { mutableIntStateOf(0) }
    var afterAlbumPadding by remember(listState) { mutableIntStateOf(0) }
    val artistPage = state.target?.kind in setOf(DetailKind.Artist, DetailKind.CatalogArtistTracks)
    val collapseDistance = with(LocalDensity.current) { 176.dp.toPx() }
    val reportArtistCollapsed by rememberUpdatedState(onArtistCollapsed)
    if (artistPage) {
        LaunchedEffect(listState, collapseDistance) {
            snapshotFlow {
                listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset >= collapseDistance
            }.collect { reportArtistCollapsed(it) }
        }
    }
    val artistArtworkAlpha = {
        (1f - listState.firstVisibleItemScrollOffset / collapseDistance).coerceIn(0f, 1f)
    }
    if (state.target?.kind == DetailKind.Artist && state.artist != null && state.serverOverview == null && (state.moreArtistAlbums || state.moreArtistRecordings)) {
        LaunchedEffect(listState) {
            snapshotFlow {
                listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 ||
                    (listState.layoutInfo.totalItemsCount > 0 && !listState.canScrollForward)
            }.first { it }
            state.expandArtistCatalog()
        }
    }
    val edition = state.albumTracklist?.result?.edition
    val albumCover = rememberArtworkPainter(rememberCatalogBitmap(
        edition?.id ?: state.release?.releaseMbid ?: state.target?.takeIf { it.kind == DetailKind.CatalogRelease }?.stableId,
        discogs = edition?.source == "discogs"
    )) ?: rememberTrackArtwork(state.release?.artworkTrackId)
    val catalogRelease = state.target?.takeIf { it.kind == DetailKind.CatalogRelease }
    val albumActions = AlbumRowActions(
        title = catalogRelease?.label ?: state.release?.title ?: stringResource(R.string.library_section_albums),
        cover = albumCover, playback = state.albumPlayback,
        scope = key(state.target, edition, state.playlistTrackPreference) { rememberCoroutineScope() },
        preference = state.playlistTrackPreference, onDevice = state.playlistOnDevice,
        canDownload = state.playlistCanDownload, playTrack = onPlayTrack, like = onLike, download = onDownload,
        add = { addTrackToPlaylistId = it },
    )
    val albumTracklist = state.albumTracklist
    val releaseTracks = state.release?.tracks.orEmpty()
    val linkedTracks = remember(albumTracklist?.result, releaseTracks) {
        localEditionRows(albumTracklist?.result, releaseTracks)
    }
    val remainingTracks = remember(linkedTracks, releaseTracks) {
        val represented = linkedTracks.values.mapTo(hashSetOf()) { it.localReleaseTrackId }
        releaseTracks.filterNot { it.localReleaseTrackId in represented }
    }
    val focusedLocal = state.albumFocusTrack?.findIn(releaseTracks)
    val focusedOnline = focusedLocal?.let { focus ->
        linkedTracks.entries.firstOrNull { it.value.localReleaseTrackId == focus.localReleaseTrackId }?.key
    }
    val playingLocal = state.playingAlbumTrack?.findIn(releaseTracks)
    val onlinePositions = albumTracklist?.result?.tracks.orEmpty()
    val playingOnline = if (playingLocal != null) {
        linkedTracks.entries.firstOrNull { it.value.localReleaseTrackId == playingLocal.localReleaseTrackId }?.key
    } else {
        state.playingAlbumTrack?.serverRecordingId?.let { recordingId ->
            onlinePositions.withIndex().filter { it.value.recording == recordingId }.singleOrNull()?.index
        }
    }
    val focusTarget = if (!state.loading && !state.error && state.release != null && focusedLocal != null) {
        val result = albumTracklist?.result
        val headerCount = 1 + if (showCatalogueActions && state.release.releaseMbid != null) 1 else 0
        val onlineHeaderCount = if (albumTracklist == null) 0 else 1 + result?.choices.orEmpty().size
        if (focusedOnline != null) {
            AlbumScrollTarget(headerCount + onlineHeaderCount + focusedOnline, "edition-position-$focusedOnline")
        } else {
            val localIndex = remainingTracks.indexOfFirst { it.localReleaseTrackId == focusedLocal.localReleaseTrackId }
            val localHeading = if (result?.edition != null && remainingTracks.isNotEmpty()) 1 else 0
            if (localIndex < 0) null else AlbumScrollTarget(
                headerCount + onlineHeaderCount + result?.tracks.orEmpty().size + localHeading + localIndex,
                "album-track-${focusedLocal.localReleaseTrackId}",
            )
        }
    } else null
    LaunchedEffect(listState, focusTarget) {
        val target = focusTarget ?: return@LaunchedEffect
        suspend fun rowCenterOffset(): Float = checkNotNull(snapshotFlow {
            val layout = listState.layoutInfo
            val row = layout.visibleItemsInfo.firstOrNull { it.key == target.key } ?: return@snapshotFlow null
            row.offset + row.size / 2f - (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
        }.first { it != null })
        snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > target.index }
        listState.scrollToItem(target.index)
        val offset = rowCenterOffset()
        val remaining = offset - listState.scrollBy(offset)
        // The first and last rows need space beyond the ordinary scroll limits when opened from the player.
        if (remaining <= -1f) {
            val extra = ceil(-remaining).toInt()
            val expected = listState.layoutInfo.beforeContentPadding + extra
            beforeAlbumPadding += extra
            snapshotFlow { listState.layoutInfo.beforeContentPadding }.first { it >= expected }
            listState.scrollBy(rowCenterOffset())
        } else if (remaining >= 1f) {
            val layout = listState.layoutInfo
            val last = layout.visibleItemsInfo.last()
            val unusedViewport = (layout.viewportEndOffset - last.offset - last.size - layout.afterContentPadding)
                .coerceAtLeast(0)
            val extra = ceil(remaining).toInt() + unusedViewport
            val expected = layout.afterContentPadding + extra
            afterAlbumPadding += extra
            snapshotFlow { listState.layoutInfo.afterContentPadding }.first { it >= expected }
            listState.scrollBy(rowCenterOffset())
        }
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.padding(
            top = contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding(),
        ).fillMaxWidth().testTag("collection-details"),
        contentPadding = PaddingValues(
            start = AutPlayTokens.dimensions.screenPadding,
            top = 12.dp + with(density) { beforeAlbumPadding.toDp() },
            end = AutPlayTokens.dimensions.screenPadding,
            bottom = 28.dp + with(density) { afterAlbumPadding.toDp() },
        ),
        verticalArrangement = Arrangement.spacedBy(if (state.release != null || state.target?.kind == DetailKind.CatalogRelease) 6.dp else 12.dp),
    ) {
        if (state.target?.kind in setOf(DetailKind.Artist, DetailKind.ArtistTracks,
                DetailKind.ArtistCollaborations, DetailKind.CatalogArtistTracks)) {
            item(key = "artist-metadata-progress") { ArtistMetadataProgress(state) }
        }
        when {
            state.target?.kind == DetailKind.CatalogRelease -> {
                val target = requireNotNull(state.target)
                val tracklist = state.albumTracklist
                item(key = "catalog-release-header") {
                    AlbumHeader(state, albumActions, target.albumArtist, releaseYear(target.albumDate),
                        showCatalogueActions, tracklist?.let { { showCatalogueActions = !showCatalogueActions } })
                }
                if (tracklist != null && !showCatalogueActions) {
                    albumTracklistItems(tracklist, emptyMap(), target.albumArtist, {}, albumActions, currentIndex = playingOnline)
                } else item {
                    InternetMetadataDiscoverySection(target.stableId, LibrarySearchKind.Album, 1,
                        onPlaylistTrack = { addTrackToPlaylistId = it }, onOpenCatalog = onOpenDetail,
                        onPlayHeardTrack = onPlayTrack, initialTitle = target.label,
                        initialTarget = InternetMetadataBrowseTarget(InternetMetadataDiscoveryEntity.RELEASE, target.stableId))
                }
            }
            state.target?.kind == DetailKind.CatalogArtistTracks -> {
                val target = requireNotNull(state.target)
                if (!target.label.isNullOrBlank()) item(key = "artist-header") {
                    val controls = @Composable { ArtistPlaybackControls(state, target.stableId, target.label) }
                    val overview = state.serverOverview
                    ArtistHeader(target.label, artistMbid = target.stableId,
                        trackCount = overview?.tracks?.totalCount?.takeUnless { overview.tracks.truncated },
                        artworkAlpha = artistArtworkAlpha, controls = controls)
                }
                item { InternetMetadataDiscoverySection(target.stableId, LibrarySearchKind.Artist, 1,
                    onPlaylistTrack = { addTrackToPlaylistId = it },
                    onOpenCatalog = onOpenDetail, artistVisits = catalogVisits,
                    onPlayHeardTrack = onPlayTrack,
                    artistOverview = state.serverOverview, overviewLoading = state.overviewLoading,
                    artistPublicCounts = state.publicCounts,
                    artistHeaderIncludesDownload = !target.label.isNullOrBlank(),
                    initialTitle = target.label, initialTarget = InternetMetadataBrowseTarget(
                        InternetMetadataDiscoveryEntity.ARTIST, target.stableId)) }
            }
            state.loading -> item {
                AutPlayStateSurface(AutPlayStateKind.Loading, stringResource(R.string.detail_loading))
            }
            state.error || (
                state.target != null && state.track == null && state.release == null &&
                    state.playlist == null && state.artist == null
                ) -> item {
                AutPlayStateSurface(AutPlayStateKind.Error, stringResource(R.string.detail_unavailable),
                    actionLabel = stringResource(R.string.action_retry), onAction = state.retry)
            }
            state.track != null -> {
                val detail = state.track
                item {
                    val artwork = rememberTrackOrArtistArtworkBitmap(detail.localUserTrackRefId, detail.artistName,
                        releaseMbid = detail.metadata?.text("mb_release_id"))
                    AutPlayArtwork(detail.title.orEmpty(), size = 220.dp, painter = rememberArtworkPainter(artwork))
                }
                item {
                    DetailHeading(
                        detail.title ?: stringResource(R.string.player_nothing_playing),
                        detail.artistName,
                    )
                }
                detail.albumName?.let { album -> item { DetailValue(stringResource(R.string.detail_album), album) } }
                if (CoreTrackDetailCapability.DOWNLOAD !in detail.capabilities && detail.availability != CoreTrackAvailability.PLAYABLE_LOCAL)
                    detail.metadata?.text("mb_recording_id")?.let { id ->
                    if (runCatching { java.util.UUID.fromString(id).toString() }.getOrNull() == id)
                        item { CatalogDownloadAction("recording", id, detail.title) }
                }
                item(key = "track-metadata") { TrackMetadataPanel(detail) }
                detail.durationMs?.let { duration -> item { DetailValue(stringResource(R.string.detail_duration), formatDuration(duration)) } }
                artistCreditItems(state.subjectArtistCredits, onOpenDetail)
                item { DetailValue(stringResource(R.string.detail_availability), availabilityLabel(detail.availability)) }
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (CoreTrackDetailCapability.PLAY in detail.capabilities) {
                            Button(
                                onClick = { onPlayTrack(detail.localUserTrackRefId) },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text(stringResource(R.string.action_play)) }
                        }
                        if (CoreTrackDetailCapability.LIKE in detail.capabilities) {
                            OutlinedButton(
                                onClick = { onLike(detail.localUserTrackRefId) },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(
                                    stringResource(
                                        if (detail.preference.preference == "LIKED") R.string.action_liked else R.string.action_like,
                                    ),
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                onAddToPlaylist(detail.localUserTrackRefId)
                                addTrackToPlaylistId = detail.localUserTrackRefId
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(stringResource(R.string.playlist_add_selected)) }
                        OutlinedButton(
                            onClick = { onPlayNext(detail.localUserTrackRefId) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(stringResource(R.string.queue_play_next)) }
                        OutlinedButton(
                            onClick = { onAddToQueue(detail.localUserTrackRefId) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(stringResource(R.string.queue_add_to_end)) }
                    }
                }
                if (CoreTrackDetailCapability.DOWNLOAD in detail.capabilities || detail.availability == CoreTrackAvailability.PLAYABLE_LOCAL) {
                    item {
                        app.autplay.ui.downloads.InlineTrackDownload(detail.localUserTrackRefId,
                            detail.availability == CoreTrackAvailability.PLAYABLE_LOCAL) { onDownload(detail.localUserTrackRefId) }
                    }
                }
                if (CoreTrackDetailCapability.REAUTHORIZE_LIBRARY_ROOT in detail.capabilities) {
                    item {
                        OutlinedButton(
                            onClick = onRepairAccess,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(stringResource(R.string.action_choose_folder_again)) }
                    }
                }
                if (
                    CoreTrackDetailCapability.REMOVE_FROM_LIBRARY in detail.capabilities ||
                    CoreTrackDetailCapability.RESTORE_TO_LIBRARY in detail.capabilities
                ) {
                    item {
                        OutlinedButton(
                            onClick = { onRemoveOrRestore(detail.localUserTrackRefId) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                stringResource(
                                    if (CoreTrackDetailCapability.RESTORE_TO_LIBRARY in detail.capabilities) {
                                        R.string.action_restore
                                    } else {
                                        R.string.action_remove
                                    },
                                ),
                            )
                        }
                    }
                }
                if (CoreTrackDetailCapability.OPEN_IDENTITY_REVIEW in detail.capabilities) {
                    item {
                        OutlinedButton(onClick = onOpenReview, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.nav_import_review))
                        }
                    }
                }
                item {
                    Text(
                        stringResource(R.string.detail_technical_title),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                item {
                    DetailValue(
                        stringResource(R.string.detail_resolution_status),
                        detail.technicalDetails.resolutionStatus.replace('_', ' ').lowercase()
                            .replaceFirstChar(Char::uppercase),
                    )
                }
                detail.technicalDetails.resolutionConfidence?.let { confidence ->
                    item {
                        DetailValue(
                            stringResource(R.string.detail_resolution_confidence),
                            NumberFormat.getPercentInstance().format(confidence.coerceIn(0.0, 1.0)),
                        )
                    }
                }
                detail.technicalDetails.recordingKind?.let { kind ->
                    item { DetailValue(stringResource(R.string.detail_recording_kind), kind.replace('_', ' ')) }
                }
                detail.technicalDetails.versionText?.let { version ->
                    item { DetailValue(stringResource(R.string.detail_recording_version), version) }
                }
            }
            state.release != null -> {
                val detail = state.release
                val online = state.albumTracklist
                val first = detail.tracks.firstOrNull { it.localUserTrackRefId != null }
                fun play(row: app.autplay.application.library.CoreReleaseDetailTrack) {
                    if (onPlayReleaseEntry != null) onPlayReleaseEntry(row.localReleaseTrackId)
                    else row.localUserTrackRefId?.let(onPlayTrack)
                }
                val artist = state.subjectArtistCredits.singleOrNull()?.members?.singleOrNull()
                item(key = "release-header") {
                    AlbumHeader(state, albumActions, detail.artistName, releaseYear(detail.releaseDateText),
                        showCatalogueActions, detail.releaseMbid?.let { { showCatalogueActions = !showCatalogueActions } },
                        onOpenArtist = artist?.let { { onOpenDetail(DetailTarget(DetailKind.Artist, it.artistId.value)) } },
                        local = detail, fallbackPlay = first?.let { { play(it) } })
                }
                detail.releaseMbid?.takeIf { showCatalogueActions }?.let { mbid ->
                    item {
                        InternetMetadataDiscoverySection(detail.title, LibrarySearchKind.Album, 1,
                            onPlaylistTrack = { addTrackToPlaylistId = it }, onOpenCatalog = onOpenDetail,
                            initialTitle = detail.title, initialTarget = InternetMetadataBrowseTarget(InternetMetadataDiscoveryEntity.RELEASE, mbid))
                    }
                }
                if (online != null) albumTracklistItems(online, linkedTracks, detail.artistName, ::play,
                    actions = albumActions, currentIndex = playingOnline)
                if (online?.result?.edition != null && remainingTracks.isNotEmpty()) item { DetailSectionHeading(stringResource(R.string.album_local_tracks)) }
                val multipleDiscs = detail.tracks.asSequence().map { it.mediumPosition ?: 1 }.distinct().take(2).count() > 1
                itemsIndexed(remainingTracks, key = { _, track -> "album-track-${track.localReleaseTrackId}" }) { index, track ->
                    val disc = track.mediumPosition ?: 1
                    if (multipleDiscs && (index == 0 || (remainingTracks[index - 1].mediumPosition ?: 1) != disc)) AlbumDiscHeading(disc)
                    AlbumTrackRow(track.numberText ?: (track.sequenceNo ?: index + 1).toString(), track.title,
                        track.artistName, detail.artistName, track.durationMs, track.localUserTrackRefId?.let { { play(track) } },
                        "album-track-${track.localReleaseTrackId}", albumActions, track.localUserTrackRefId,
                        current = playingOnline == null && playingLocal?.localReleaseTrackId == track.localReleaseTrackId)
                }
                if (artist == null || detail.artistName.isNullOrBlank()) artistCreditItems(state.subjectArtistCredits, onOpenDetail)
            }
            state.artist != null -> {
                val detail = state.artist
                val collaborations = state.target?.kind == DetailKind.ArtistCollaborations
                val tracks = if (collaborations) guests else recordings
                val kind = state.target?.kind
                val allTracks = kind == DetailKind.ArtistTracks || collaborations
                fun openList(list: DetailKind) = onOpenDetail(DetailTarget(list, detail.summary.key.artistId.value))
                @Composable fun trackRow(row: ArtistRecording, modifier: Modifier = Modifier, section: String = "artist") {
                    val track = row.local?.localTarget as? ArtistLocalTarget.Track
                    val performers = row.local?.performers.orEmpty()
                    AutPlayTrackRow(row.title ?: stringResource(R.string.detail_artist_recording), row.card?.artist ?: performers.joinToString(", ") { it.name }.ifBlank { detail.summary.name },
                        track?.localUserTrackRefId, track?.let { { onPlayTrack(it.localUserTrackRefId) } },
                        detail = when {
                            section != "personal" && row.publicCount != null ->
                                stringResource(R.string.artist_public_plays, row.publicCount)
                            row.personalCount != null -> stringResource(R.string.artist_personal_plays, requireNotNull(row.personalCount))
                            else -> null
                        },
                        modifier = modifier.testTag("$section-track-${row.displayKey}"),
                        showPlayIcon = section != "artist" || collaborations,
                        artworkReleaseMbid = row.card?.releaseId,
                        artistLinks = if (performers.size > 1 || row.catalogPerformers.size > 1) { {
                            val links = if (performers.size > 1) performers.map {
                                it.name to DetailTarget(DetailKind.Artist, it.key.artistId.value)
                            } else row.catalogPerformers.map { (id, name) -> name to DetailTarget(DetailKind.CatalogArtistTracks, id, name) }
                            ArtistCreditLine(links, onOpenDetail)
                        } } else null,
                        actions = row.card?.takeIf { track == null }?.let { card -> {
                            androidx.compose.material3.TextButton(onClick = { selectedCard = card }) {
                                Text(stringResource(R.string.ui_library_refresh_track_actions))
                            }
                        } })
                }
                if (allTracks) {
                    item { DetailHeading(stringResource(if (collaborations) R.string.catalog_guest_tracks else R.string.catalog_popular_tracks), detail.summary.name) }
                    if (state.recordingsLoading && tracks.isEmpty()) {
                        item { AutPlayStateSurface(AutPlayStateKind.Loading, stringResource(R.string.detail_loading)) }
                        return@LazyColumn
                    }
                    items(tracks.take(trackLimit), key = { it.displayKey }) { trackRow(it) }
                    if (tracks.size > trackLimit) item {
                        OutlinedButton(onClick = { trackLimit += 25 }, modifier = Modifier.testTag("artist-tracks-more")) {
                            Text(stringResource(R.string.music_catalogue_more))
                        }
                    }
                    if (state.recordingsIncomplete) item {
                        CatalogueErrorText("music_catalogue_unavailable")
                        OutlinedButton(onClick = state.retryRecordings) { Text(stringResource(R.string.music_retry)) }
                    }
                    return@LazyColumn
                }
                item(key = "artist-header") {
                    ArtistHeader(detail.summary.name, detail.summary.disambiguation,
                        artistMbid = state.artistMbid,
                        artistCredits = detail.summary.portraitArtistIds,
                        artistTracks = (detail.summary.portraitTrackIds + tracks.mapNotNull {
                            (it.local?.localTarget as? ArtistLocalTarget.Track)?.localUserTrackRefId
                        }).distinct(),
                        artistKey = state.target?.stableId ?: detail.summary.key.artistId.value,
                        libraryArtistId = detail.summary.key.artistId.value,
                        trackCount = tracks.size.takeUnless { state.recordingsLoading || state.recordingsIncomplete || state.moreArtistRecordings },
                        artworkAlpha = artistArtworkAlpha) {
                        ArtistPlaybackControls(state, detail.summary.key.artistId.value, detail.summary.name, detail.summary, state.artistMbid)
                    }
                }
                if (state.recordingsLoading && tracks.isEmpty()) {
                    item { AutPlayStateSurface(AutPlayStateKind.Loading, stringResource(R.string.detail_loading)) }
                }
                if (tracks.isNotEmpty() || state.recordingsIncomplete || state.moreArtistRecordings) {
                    item { CollectionListHeading(stringResource(R.string.catalog_popular_tracks)) { openList(DetailKind.ArtistTracks) } }
                    item {
                        TrackPreviewCarousel(tracks, ArtistRecording::displayKey, Modifier.testTag("artist-track-preview")) {
                            trackRow(it)
                        }
                    }
                }
                val today = java.time.LocalDate.now().toString()
                albums.firstOrNull { it.date != null && it.date <= today }?.takeUnless {
                    (state.moreArtistAlbums && state.serverOverview?.latestComplete != true) || state.albumsLoading || state.albumsIncomplete
                }?.let { latest ->
                    item { DetailSectionHeading(stringResource(R.string.catalog_latest_release)) }
                    item { ArtistAlbumCover(latest, state.albumArtwork, Modifier.width(ArtistAlbumPreviewWidth), onOpenDetail, "latest") }
                }
                if (albums.isNotEmpty() || state.albumsIncomplete || state.moreArtistAlbums) {
                    item { CollectionListHeading(stringResource(R.string.library_section_albums)) { openList(DetailKind.ArtistAlbums) } }
                    item {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(albums.take(4), key = { it.key }) {
                                ArtistAlbumCover(it, state.albumArtwork, Modifier.width(ArtistAlbumPreviewWidth), onOpenDetail)
                            }
                        }
                    }
                }
                if (state.albumsIncomplete) item {
                    CatalogueErrorText("music_catalogue_unavailable")
                    OutlinedButton(onClick = state.retryAlbums) { Text(stringResource(R.string.music_retry)) }
                }
                if (personal.isNotEmpty()) {
                    item { DetailSectionHeading(stringResource(R.string.detail_artist_popular)) }
                    items(personal.take(heardLimit), key = { "personal:${it.displayKey}" }) { trackRow(it, section = "personal") }
                    if (personal.size > heardLimit) item {
                        OutlinedButton(onClick = { heardLimit += 25 }) { Text(stringResource(R.string.music_catalogue_more)) }
                    }
                }
                val other = appearances.filter { it.subjectType != "RECORDING" && it.subjectType != "RELEASE" }
                if (other.isNotEmpty()) {
                    item {
                        DetailSectionHeading(stringResource(R.string.detail_artist_appearances))
                    }
                    items(
                        other,
                        key = { "artist-appearance:${it.subjectType}:${it.displayKey}" },
                    ) { appearance ->
                        ArtistAppearanceCard(appearance, onOpenDetail)
                    }
                }
            }
        }
    }
    }
    addTrackToPlaylistId?.let { trackRefId ->
        AddTrackToPlaylistDialog(
            trackRefId = trackRefId,
            playlists = manualPlaylists,
            actions = manualPlaylistActions,
            onDismiss = { addTrackToPlaylistId = null },
            text = playlistText,
        )
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.artistCreditItems(
    credits: List<ArtistCredit>,
    onOpenDetail: (DetailTarget) -> Unit,
) {
    if (credits.isEmpty()) return
    item { DetailSectionHeading(stringResource(R.string.detail_artist_credits)) }
    items(credits, key = { "subject-credit:${it.id.value}" }) { credit ->
        ArtistCreditCard(credit, onOpenDetail)
    }
}

private data class AlbumScrollTarget(val index: Int, val key: String)

@Composable
private fun AlbumHeader(
    state: CoreProductDetailUiState,
    actions: AlbumRowActions,
    artist: String?,
    year: String?,
    showCatalogue: Boolean,
    toggleCatalogue: (() -> Unit)?,
    onOpenArtist: (() -> Unit)? = null,
    local: CoreReleaseDetail? = null,
    fallbackPlay: (() -> Unit)? = null,
) {
    val online = state.albumTracklist
    val id = local?.localReleaseId ?: requireNotNull(state.target).stableId
    val mbid = if (local == null) id else local.releaseMbid
    val count = online?.result?.tracks?.size?.takeIf { it > 0 } ?: local?.tracks?.size
    CollectionDetailHeader(
        actions.title, artist, year, count, local?.artworkTrackId,
        onListen = actions.playback?.listen ?: fallbackPlay, onOpenArtist = onOpenArtist, artwork = actions.cover,
        menu = {
            ShareAlbumAction(id, local?.title ?: state.target?.label, artist, local, online?.result) { shareable, share ->
                TrackActionsMenu(Modifier.testTag("album-actions"), R.string.album_actions) { dismiss ->
                    DropdownMenuItem(text = { Text(stringResource(R.string.music_share_album)) }, enabled = shareable,
                        onClick = { dismiss(); share() })
                    if (toggleCatalogue != null) DropdownMenuItem(
                        text = { Text(stringResource(if (showCatalogue) R.string.catalog_edition_tracks else R.string.album_catalog_actions)) },
                        onClick = { dismiss(); toggleCatalogue() },
                    )
                    if (online?.selected != null && !online.loading) DropdownMenuItem(
                        text = { Text(stringResource(R.string.album_change_edition)) },
                        onClick = {
                            dismiss()
                            if (showCatalogue) toggleCatalogue?.invoke()
                            online.choose(null)
                        },
                    )
                }
            }
        },
        download = {
            val foreground = MaterialTheme.colorScheme.onSecondaryContainer
            if (mbid != null) CatalogDownloadAction("release", mbid, actions.title, foreground = foreground, iconOnly = true)
            else CatalogDownloadAction("library_release", id, actions.title,
                tracks = remember(local) { local?.tracks.orEmpty().map { it.localUserTrackRefId } },
                foreground = foreground, iconOnly = true)
        },
        like = { AlbumLike(state) },
    )
}

@Composable
private fun AlbumLike(state: CoreProductDetailUiState) {
    val liked = state.collectionLiked ?: return
    AutPlayIconButton(
        if (liked) AutPlayIcon.FavoriteFilled else AutPlayIcon.Favorite,
        if (liked) R.string.action_liked else R.string.action_like,
        onClick = { state.setCollectionLiked(!liked) },
        modifier = Modifier.testTag("collection-like").semantics { selected = liked },
    )
}

@Composable
internal fun CollectionListHeading(title: String, modifier: Modifier = Modifier, open: () -> Unit) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = open).semantics { heading() },
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        AutPlayPlatformIcon(AutPlayIcon.ChevronDown, null, Modifier.rotate(-90f))
    }
}

@Composable
private fun DetailSectionHeading(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun ArtistCreditCard(
    credit: ArtistCredit,
    onOpenDetail: (DetailTarget) -> Unit,
) {
    AutPlayCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            credit.displayName?.takeIf(String::isNotBlank)?.let {
                Text(it, style = MaterialTheme.typography.titleMedium)
            }
            if (credit.members.isEmpty()) {
                Text(
                    stringResource(R.string.detail_artist_credit_unresolved),
                    color = AutPlayTokens.colors.mutedText,
                )
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    credit.members.sortedBy { it.position }.forEach { member ->
                        OutlinedButton(
                            onClick = {
                                onOpenDetail(DetailTarget(DetailKind.Artist, member.artistId.value))
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(member.creditedName)
                        }
                        member.joinPhrase.takeIf(String::isNotBlank)?.let { Text(it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistAppearanceCard(
    appearance: ArtistAppearance,
    onOpenDetail: (DetailTarget) -> Unit,
) {
    val target = appearance.localTarget?.toDetailTarget()
    val typeLabel = when (appearance.subjectType) {
        "RECORDING" -> stringResource(R.string.detail_artist_recording)
        "RELEASE" -> stringResource(R.string.detail_artist_release)
        else -> stringResource(R.string.detail_artist_related_item)
    }
    AutPlayCard(onClick = target?.let { { onOpenDetail(it) } }) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(appearance.title ?: typeLabel, style = MaterialTheme.typography.titleMedium)
            Text(typeLabel, color = AutPlayTokens.colors.mutedText)
        }
    }
}

internal fun ArtistLocalTarget.toDetailTarget(): DetailTarget = when (this) {
    is ArtistLocalTarget.Track -> DetailTarget(DetailKind.Track, localUserTrackRefId)
    is ArtistLocalTarget.Release -> DetailTarget(DetailKind.Release, localReleaseId)
}

internal val ArtistAlbumPreviewWidth = 148.dp

@Composable
internal fun ArtistAlbumCover(album: ArtistAlbumTile, artwork: Map<String, String?>, modifier: Modifier,
    open: (DetailTarget) -> Unit, section: String = "artist") {
    CollectionCoverTile(album.title ?: stringResource(R.string.detail_artist_release),
        artwork[album.localId] ?: album.artworkTrackId, releaseYear(album.date), modifier.testTag("$section-album-${album.key}"),
        enabled = album.target != null, catalogCoverId = album.mbid, uniformTextHeight = true) { album.target?.let(open) }
}

@Composable
private fun DetailHeading(title: String, subtitle: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
        subtitle?.let { Text(it, color = AutPlayTokens.colors.mutedText) }
    }
}

@Composable
private fun DetailValue(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Text(value, color = AutPlayTokens.colors.mutedText)
    }
}

internal fun formatDuration(durationMs: Long): String {
    val totalSeconds = durationMs.coerceAtLeast(0) / 1_000
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

@Composable
private fun availabilityLabel(availability: CoreTrackAvailability): String = stringResource(
    when (availability) {
        CoreTrackAvailability.PLAYABLE_LOCAL -> R.string.detail_availability_local
        CoreTrackAvailability.SERVER_CANDIDATE -> R.string.detail_availability_server
        CoreTrackAvailability.PERMISSION_REVOKED -> R.string.detail_availability_permission
        CoreTrackAvailability.UNAVAILABLE -> R.string.detail_availability_unavailable
        CoreTrackAvailability.NO_LOCAL_SOURCE -> R.string.detail_availability_metadata
    },
)

@Composable
private fun ArtistMetadataProgress(state: CoreProductDetailUiState) {
    val pending = listOf(state.loading, state.overviewLoading, state.recordingsLoading, state.albumsLoading)
    val completed = pending.count { !it }
    if (completed == pending.size) return
    Column(Modifier.fillMaxWidth().testTag("artist-metadata-progress")) {
        Text(stringResource(R.string.artist_metadata_loading), style = MaterialTheme.typography.bodySmall)
        LinearProgressIndicator(
            progress = { completed.toFloat() / pending.size },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
