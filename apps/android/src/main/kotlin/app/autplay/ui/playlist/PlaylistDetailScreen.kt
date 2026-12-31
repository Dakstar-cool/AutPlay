package app.autplay.ui.playlist

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.autplay.R
import app.autplay.application.library.CorePlaylistDetail
import app.autplay.application.library.CorePlaylistDetailEntry
import app.autplay.application.library.CorePlaylistOrderEntry
import app.autplay.ui.AutPlayArtwork
import app.autplay.ui.AutPlayDropdownMenuItem
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayIconButton
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.CatalogDownloadAction
import app.autplay.ui.ListReorderHandle
import app.autplay.ui.ListReorderState
import app.autplay.ui.ReorderListRow
import app.autplay.ui.listReorderModifier
import app.autplay.ui.rememberListReorderState
import app.autplay.ui.rememberTrackArtwork
import app.autplay.ui.SharePlaylistDialog
import app.autplay.ui.TrackActionsMenu
import app.autplay.ui.downloads.InlineTrackDownload
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect

private const val PLAYLIST_ROW = "playlist-row"
private const val ROWS_START_AT = 1

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PlaylistDetailScreen(
    detail: CorePlaylistDetail,
    contentPadding: PaddingValues,
    actions: ManualPlaylistActions,
    removals: PendingPlaylistRemovals?,
    updateViewport: (String?, Int, Int) -> Unit,
    trackPreference: ((String) -> Flow<String?>)? = null,
    onDevice: Set<String> = emptySet(),
    canDownload: Boolean = false,
    onLike: (String) -> Unit = {},
    onDownload: (String) -> Unit = {},
    onBack: (() -> Unit)? = null,
) {
    val playlistId = detail.localPlaylistId
    var editing by rememberSaveable(playlistId) { mutableStateOf(false) }
    var sharing by rememberSaveable(playlistId) { mutableStateOf(false) }
    if (sharing) SharePlaylistDialog(playlistId, onDismiss = { sharing = false }) {
        removals?.hiddenEntries(playlistId).orEmpty()
    }
    BackHandler(enabled = editing) { editing = false }
    val cacheWindow = remember { LazyLayoutCacheWindow(aheadFraction = 0.75f, behindFraction = 0.25f) }
    val listState = rememberLazyListState(cacheWindow = cacheWindow)
    val playLabel = stringResource(R.string.action_play)
    val editor = if (editing) {
        val remove = painterResource(R.drawable.ic_autplay_close)
        val removeLabel = stringResource(R.string.action_remove)
        remember(remove, removeLabel) { PlaylistEditorControls(remove, removeLabel) }
    } else null
    val dragState = rememberListReorderState(listState, PLAYLIST_ROW)
    val text = localizedPlaylistText()
    var deleting by remember(playlistId) { mutableStateOf(false) }
    if (deleting && detail.playlistType == "MANUAL") {
        ConfirmPlaylistDeletion(detail.name, text, { deleting = false }) { actions.delete(playlistId) }
    }
    val hidden = removals?.hiddenEntries(playlistId).orEmpty()
    val visible = remember(detail.order, hidden) {
        if (hidden.isEmpty()) detail.order else detail.order.filterNot { it.localPlaylistEntryId in hidden }
    }
    val complete = detail.order.size == detail.totalEntries
    val downloadTracks = remember(visible, complete) {
        if (complete) visible.map { entry -> entry.localUserTrackRefId.takeUnless { entry.unavailable } } else null
    }
    val update = rememberUpdatedState(updateViewport)
    val originalIndices = remember(detail.order, hidden) {
        if (hidden.isEmpty()) emptyMap()
        else detail.order.withIndex().associate { it.value.localPlaylistEntryId to it.index }
    }
    val indices = rememberUpdatedState(originalIndices)
    LaunchedEffect(listState) {
        snapshotFlow {
            val items = listState.layoutInfo.visibleItemsInfo
            val first = items.firstOrNull { it.contentType == PLAYLIST_ROW }
            val last = items.lastOrNull { it.contentType == PLAYLIST_ROW }
            val anchor = first?.key as? String
            val start = first?.let { indices.value[it.key] ?: it.index - ROWS_START_AT } ?: 0
            val end = last?.let { indices.value[it.key] ?: it.index - ROWS_START_AT } ?: start
            Triple(anchor, start, end)
        }.collect { (anchor, first, last) -> update.value(anchor, first, last) }
    }
    LaunchedEffect(detail.order, hidden, complete) {
        if (complete && hidden.isNotEmpty()) removals?.reconcile(playlistId,
            detail.order.mapTo(mutableSetOf()) { it.localPlaylistEntryId })
    }
    val top = contentPadding.calculateTopPadding()
    val bottom = contentPadding.calculateBottomPadding()
    val touch = Modifier.listReorderModifier(dragState, editing && complete) { entryId, target ->
        val from = visible.indexOfFirst { it.localPlaylistEntryId == entryId }
        val to = visible.indexOfFirst { it.localPlaylistEntryId == target.id }
        if (from >= 0 && to >= 0) {
            val beforeIndex = to + if (target.after) 1 else 0
            if (beforeIndex != from && beforeIndex != from + 1) {
                actions.moveEntryBefore(entryId, visible.getOrNull(beforeIndex)?.localPlaylistEntryId)
            }
        }
    }
    Box(Modifier.padding(top = top, bottom = bottom).fillMaxWidth()) {
        LazyColumn(
            state = listState,
            overscrollEffect = if (editing) null else rememberOverscrollEffect(),
            modifier = Modifier.fillMaxSize().testTag("collection-details").then(touch)
                .playlistSwipeBack(listState, onBack.takeUnless { editing || sharing || deleting }),
            contentPadding = PaddingValues(start = AutPlayTokens.dimensions.screenPadding,
                end = AutPlayTokens.dimensions.screenPadding, top = 12.dp, bottom = 72.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "playlist-header") {
                val first = visible.firstOrNull { !it.unavailable }
                val count = if (complete) visible.size else detail.totalEntries
                PlaylistHeader(detail, count, editing, onShare = { sharing = true },
                    onEdit = { editing = !editing }, onDelete = { deleting = true }) {
                    AutPlayIconButton(AutPlayIcon.Play, R.string.detail_collection_listen,
                        onClick = { first?.let { actions.playEntry(it.localPlaylistEntryId) } },
                        enabled = first != null, modifier = Modifier.testTag("collection-listen"))
                    actions.playShuffled?.let { playShuffled ->
                        AutPlayIconButton(
                            AutPlayIcon.Shuffle, R.string.playlist_play_shuffled,
                            onClick = { playShuffled(playlistId) },
                            enabled = first != null || !complete,
                            modifier = Modifier.testTag("playlist-shuffle"),
                        )
                    }
                    if (downloadTracks != null) CatalogDownloadAction("playlist", playlistId, detail.name,
                        tracks = downloadTracks, iconOnly = true)
                    else AutPlayIconButton(AutPlayIcon.Download, R.string.download_playlist, onClick = {}, enabled = false)
                    if (editing) PlaylistMetadataActions(playlistId, detail.name, detail.description, actions, text)
                }
            }
            if (complete && visible.isEmpty()) item(key = "playlist-empty") { Text(text.empty, color = AutPlayTokens.colors.mutedText) }
            itemsIndexed(visible, key = { _, entry -> entry.localPlaylistEntryId }, contentType = { _, _ -> PLAYLIST_ROW }) { index, entry ->
                val row = detail.rowsById[entry.localPlaylistEntryId]
                val id = entry.localPlaylistEntryId
                ReorderListRow(dragState, id) { rowModifier ->
                    PlaylistTrackRow(
                        modifier = rowModifier,
                        entry = entry, row = row, editor = editor, playLabel = playLabel,
                        text = text, play = { actions.playEntry(id) },
                        trackPreference = trackPreference,
                        savedLocally = entry.localUserTrackRefId in onDevice,
                        canDownload = canDownload,
                        onLike = onLike,
                        onDownload = onDownload,
                        remove = removals?.let { { it.request(playlistId, id) } },
                        drag = dragState,
                        reorderEnabled = complete,
                        moveUp = if (complete && index > 0) {
                            { actions.moveEntryBefore(id, visible[index - 1].localPlaylistEntryId) }
                        } else null,
                        moveDown = if (complete && index < visible.lastIndex) {
                            { actions.moveEntryBefore(id, visible.getOrNull(index + 2)?.localPlaylistEntryId) }
                        } else null,
                    )
                }
            }
            if (!complete) items(
                count = detail.totalEntries - detail.order.size, key = { "playlist-placeholder-$it" }, contentType = { PLAYLIST_ROW },
            ) {
                Box(Modifier.fillMaxWidth().height(60.dp))
            }
        }
        if (removals?.canUndo(playlistId) == true) {
            Snackbar(modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp).testTag("playlist-remove-undo")
                .semantics { liveRegion = LiveRegionMode.Polite },
                action = { TextButton(onClick = { removals.undo(playlistId) }) { Text(stringResource(R.string.playlist_undo)) } }) {
                Text(stringResource(R.string.playlist_entry_removed))
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun PlaylistHeader(
    detail: CorePlaylistDetail,
    count: Int,
    editing: Boolean,
    onShare: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    playbackActions: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val artworkSize = (maxWidth * 0.63f).coerceIn(112.dp, 224.dp)
        Column(
            Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AutPlayArtwork(detail.name, Modifier.testTag("collection-artwork"),
                size = artworkSize, trackId = detail.artworkTrackId, catalogCoverId = detail.artworkReleaseMbid)
            Text(detail.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center)
            Text(pluralStringResource(R.plurals.ui_library_refresh_collection_track_count, count, count),
                color = AutPlayTokens.colors.mutedText, style = MaterialTheme.typography.bodyMedium)
            detail.description?.takeIf { it.isNotBlank() }?.let {
                Text(it, color = AutPlayTokens.colors.mutedText, textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium)
            }
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) { playbackActions() }
        }
        if (detail.playlistType == "MANUAL") {
            Box(Modifier.align(Alignment.TopEnd)) {
                if (editing) {
                    AutPlayIconButton(AutPlayIcon.Check, R.string.detail_finish_edit, onEdit,
                        modifier = Modifier.testTag("playlist-toggle-edit"))
                } else TrackActionsMenu(Modifier.testTag("playlist-actions"), R.string.playlist_actions) { dismiss ->
                    AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.playlist_share)) },
                        onClick = { dismiss(); onShare() })
                    AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.action_edit)) },
                        onClick = { dismiss(); onEdit() },
                        modifier = Modifier.testTag("playlist-toggle-edit"))
                    AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.playlist_delete)) },
                        onClick = { dismiss(); onDelete() },
                        modifier = Modifier.testTag("playlist-delete"))
                }
            }
        }
    }
}

private class PlaylistEditorControls(val remove: Painter, val removeLabel: String)

@Composable
private fun PlaylistTrackRow(
    modifier: Modifier,
    entry: CorePlaylistOrderEntry,
    row: CorePlaylistDetailEntry?,
    editor: PlaylistEditorControls?,
    playLabel: String,
    text: ManualPlaylistText,
    play: () -> Unit,
    trackPreference: ((String) -> Flow<String?>)?,
    savedLocally: Boolean,
    canDownload: Boolean,
    onLike: (String) -> Unit,
    onDownload: (String) -> Unit,
    remove: (() -> Unit)?,
    drag: ListReorderState,
    reorderEnabled: Boolean,
    moveUp: (() -> Unit)?,
    moveDown: (() -> Unit)?,
) {
    val title = if (row == null) null else row.title ?: stringResource(R.string.player_nothing_playing)
    val artist = if (row == null) null else row.artistName ?: stringResource(R.string.library_unknown_artist)
    // A cover can arrive after the viewport was read or come from a unique catalogue edition.
    val cover = rememberTrackArtwork(entry.localUserTrackRefId, row?.artworkReleaseMbid)
    val playInteraction = if (row != null && !entry.unavailable) {
        Modifier.clickable(role = Role.Button, onClickLabel = playLabel, onClick = play)
    } else Modifier
    Row(modifier.fillMaxWidth().testTag("playlist-entry-${entry.localPlaylistEntryId}")
        .then(if (editor != null) Modifier else playInteraction)
        .heightIn(min = 60.dp).padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).then(if (editor != null) playInteraction else Modifier).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (cover != null) {
                AutPlayArtwork(title.orEmpty(), Modifier.testTag("playlist-cover-${entry.localPlaylistEntryId}")
                    .clearAndSetSemantics {}, size = 40.dp, painter = cover)
            } else {
                PlaylistSleeve()
            }
            Column(Modifier.weight(1f)) {
                if (title != null && artist != null) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(artist, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = AutPlayTokens.colors.mutedText)
                    if (entry.unavailable) Text(stringResource(R.string.playlist_copy_no_audio),
                        style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else Box(Modifier.height(40.dp))
            }
        }
        if (editor == null && row != null) {
            val id = row.localUserTrackRefId
            if (!entry.unavailable) InlineTrackDownload(id, savedLocally, available = canDownload) { onDownload(id) }
            val liked = if (trackPreference == null) false else key(trackPreference, id) {
                remember { trackPreference(id) }.collectAsStateWithLifecycle(initialValue = null).value == "LIKED"
            }
            AutPlayIconButton(if (liked) AutPlayIcon.FavoriteFilled else AutPlayIcon.Favorite,
                if (liked) R.string.action_liked else R.string.action_like, onClick = { onLike(id) },
                modifier = Modifier.testTag("playlist-like-${entry.localPlaylistEntryId}").semantics { selected = liked })
        }
        if (editor != null) {
            val id = entry.localPlaylistEntryId
            if (reorderEnabled) {
                ListReorderHandle(drag, id, "playlist-drag-$id", moveUp, moveDown, text.moveUp, text.moveDown)
            }
            if (remove != null) {
                Box(Modifier.size(48.dp).testTag("playlist-remove-$id")
                    .clickable(role = Role.Button, onClick = remove), contentAlignment = Alignment.Center) {
                    Icon(editor.remove, editor.removeLabel, Modifier.size(24.dp))
                }
            }
        }
    }
}

/** Small local sleeve for a track without cover art. Drawn without a per-row clipping layer. */
@Composable
private fun PlaylistSleeve() {
    val sleeve = MaterialTheme.colorScheme.surfaceVariant
    val record = AutPlayTokens.colors.mutedText
    Canvas(Modifier.size(40.dp).testTag("artwork-placeholder")) {
        drawRoundRect(sleeve, cornerRadius = CornerRadius(4.dp.toPx()))
        drawCircle(record, radius = size.minDimension * 0.34f)
        drawCircle(sleeve, radius = size.minDimension * 0.10f)
    }
}
