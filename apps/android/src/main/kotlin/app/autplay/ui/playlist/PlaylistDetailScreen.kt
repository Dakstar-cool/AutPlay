package app.autplay.ui.playlist

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.autplay.R
import app.autplay.application.library.CorePlaylistDetail
import app.autplay.application.library.CorePlaylistDetailEntry
import app.autplay.application.library.CorePlaylistOrderEntry
import app.autplay.ui.AutPlayArtwork
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayIconButton
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.CatalogDownloadAction
import app.autplay.ui.CollectionDetailHeader
import app.autplay.ui.SharePlaylistAction
import app.autplay.ui.formatDuration
import kotlin.math.abs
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
) {
    val playlistId = detail.localPlaylistId
    var editing by rememberSaveable(playlistId) { mutableStateOf(false) }
    BackHandler(enabled = editing) { editing = false }
    val cacheWindow = remember { LazyLayoutCacheWindow(aheadFraction = 0.75f, behindFraction = 0.25f) }
    val listState = rememberLazyListState(cacheWindow = cacheWindow)
    val playLabel = stringResource(R.string.action_play)
    val editor = if (editing) {
        val handle = painterResource(R.drawable.ic_autplay_drag)
        val remove = painterResource(R.drawable.ic_autplay_close)
        val handleLabel = stringResource(R.string.playlist_drag_entry)
        val removeLabel = stringResource(R.string.action_remove)
        remember(handle, remove, handleLabel, removeLabel) { PlaylistEditorControls(handle, remove, handleLabel, removeLabel) }
    } else null
    val dragState = remember(listState) { PlaylistDragState(listState) }
    val text = localizedPlaylistText()
    val hidden = removals?.hiddenEntries(playlistId).orEmpty()
    val visible = remember(detail.order, hidden) {
        if (hidden.isEmpty()) detail.order else detail.order.filterNot { it.localPlaylistEntryId in hidden }
    }
    val complete = detail.order.size == detail.totalEntries
    val downloadTracks = remember(visible, complete) {
        if (complete) visible.map { entry -> entry.localUserTrackRefId.takeUnless { entry.unavailable } } else null
    }
    val update = rememberUpdatedState(updateViewport)
    val order = rememberUpdatedState(visible)
    val currentMove = rememberUpdatedState(actions.moveEntryBefore)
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
    LaunchedEffect(dragState.activeId) {
        while (dragState.activeId != null) {
            withFrameNanos { }
            val scroll = dragState.edgeScroll()
            if (scroll != 0f) listState.scrollBy(scroll)
            dragState.findTarget()
        }
    }
    val top = contentPadding.calculateTopPadding()
    val bottom = contentPadding.calculateBottomPadding()
    val touch = if (editing && complete) Modifier
        .pointerInput(dragState) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                // Only the handle hit by Compose marks this down. Keep the gesture here so
                // autoscrolling the source row out of composition does not cancel the drag.
                dragState.pressedHandle = null
                awaitPointerEvent(PointerEventPass.Main)
                val entryId = dragState.pressedHandle ?: return@awaitEachGesture
                if (!dragState.start(entryId, down.position.y)) return@awaitEachGesture
                down.consume()
                try {
                    var dropped = false
                    // Handle grip events before the list can turn the same gesture into a scroll.
                    while (true) {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes
                            .firstOrNull { it.id == down.id } ?: break
                        if (change.changedToUpIgnoreConsumed()) {
                            change.consume()
                            dropped = true
                            break
                        }
                        if (!change.pressed || change.isConsumed) break
                        dragState.move(change.positionChange().y)
                        change.consume()
                    }
                    val entries = order.value
                    val from = entries.indexOfFirst { it.localPlaylistEntryId == entryId }
                    val target = dragState.destination
                    if (dropped && from >= 0 && target != null) {
                        val to = entries.indexOfFirst { it.localPlaylistEntryId == target.id }
                        if (to >= 0) {
                            val beforeIndex = to + if (target.after) 1 else 0
                            if (beforeIndex != from && beforeIndex != from + 1) {
                                currentMove.value(entryId, entries.getOrNull(beforeIndex)?.localPlaylistEntryId)
                            }
                        }
                    }
                } finally {
                    dragState.finish()
                }
            }
        } else Modifier
    Box(Modifier.padding(top = top, bottom = bottom).fillMaxWidth()) {
        LazyColumn(
            state = listState,
            overscrollEffect = if (editing) null else rememberOverscrollEffect(),
            modifier = Modifier.fillMaxWidth().testTag("collection-details").then(touch),
            contentPadding = PaddingValues(start = AutPlayTokens.dimensions.screenPadding,
                end = AutPlayTokens.dimensions.screenPadding, top = 12.dp, bottom = 72.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "playlist-header") {
                val first = visible.firstOrNull { !it.unavailable }
                CollectionDetailHeader(detail.name, detail.description, null,
                    (detail.totalEntries - hidden.count { id -> detail.order.any { it.localPlaylistEntryId == id } }).coerceAtLeast(0),
                    detail.artworkTrackId, onListen = first?.let { { actions.playEntry(it.localPlaylistEntryId) } },
                    iconOnlyPlay = true) {
                    if (downloadTracks != null) CatalogDownloadAction("playlist", playlistId, detail.name, tracks = downloadTracks)
                    else AutPlayIconButton(AutPlayIcon.Download, R.string.download_playlist, onClick = {}, enabled = false)
                    if (detail.playlistType == "MANUAL") {
                        SharePlaylistAction(playlistId) { removals?.hiddenEntries(playlistId).orEmpty() }
                        AutPlayIconButton(if (editing) AutPlayIcon.Check else AutPlayIcon.Edit,
                            if (editing) R.string.detail_finish_edit else R.string.action_edit,
                            onClick = { editing = !editing }, modifier = Modifier.testTag("playlist-toggle-edit"))
                        if (editing) PlaylistMetadataActions(playlistId, detail.name, detail.description, actions, text)
                    }
                }
            }
            if (complete && visible.isEmpty()) item(key = "playlist-empty") { Text(text.empty, color = AutPlayTokens.colors.mutedText) }
            itemsIndexed(visible, key = { _, entry -> entry.localPlaylistEntryId }, contentType = { _, _ -> PLAYLIST_ROW }) { index, entry ->
                val row = detail.rowsById[entry.localPlaylistEntryId]
                val id = entry.localPlaylistEntryId
                val drop = dragState.destination?.takeIf { it.id == id }
                val dragging = dragState.activeId == id
                Box(if (dragging) Modifier.zIndex(1f) else Modifier) {
                    PlaylistTrackRow(
                        modifier = if (dragging) Modifier.graphicsLayer { translationY = dragState.translation(id) } else Modifier,
                        entry = entry, row = row, position = index + 1, editor = editor, playLabel = playLabel,
                        text = text, play = { actions.playEntry(id) },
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
                    if (drop != null) HorizontalDivider(
                        Modifier.align(if (drop.after) Alignment.BottomCenter else Alignment.TopCenter),
                        thickness = 3.dp, color = MaterialTheme.colorScheme.primary,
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

private class PlaylistEditorControls(val handle: Painter, val remove: Painter, val handleLabel: String, val removeLabel: String)

@Composable
private fun PlaylistTrackRow(
    modifier: Modifier,
    entry: CorePlaylistOrderEntry,
    row: CorePlaylistDetailEntry?,
    position: Int,
    editor: PlaylistEditorControls?,
    playLabel: String,
    text: ManualPlaylistText,
    play: () -> Unit,
    remove: (() -> Unit)?,
    drag: PlaylistDragState,
    reorderEnabled: Boolean,
    moveUp: (() -> Unit)?,
    moveDown: (() -> Unit)?,
) {
    val title = if (row == null) null else row.title ?: stringResource(R.string.player_nothing_playing)
    val artist = if (row == null) null else row.artistName ?: stringResource(R.string.library_unknown_artist)
    val trackId = row?.localUserTrackRefId?.takeIf { row.hasArtwork }
    val playInteraction = if (row != null && !entry.unavailable) {
        Modifier.clickable(role = Role.Button, onClickLabel = playLabel, onClick = play)
    } else Modifier
    Row(modifier.fillMaxWidth().testTag("playlist-entry-${entry.localPlaylistEntryId}")
        .background(AutPlayTokens.colors.raisedSurface, MaterialTheme.shapes.medium)
        .then(if (editor != null) Modifier else playInteraction)
        .heightIn(min = 60.dp).padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).then(if (editor != null) playInteraction else Modifier),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(position.toString(), Modifier.width(44.dp), style = MaterialTheme.typography.labelLarge,
                color = AutPlayTokens.colors.mutedText)
            if (trackId != null) {
                AutPlayArtwork(title.orEmpty(), Modifier.clearAndSetSemantics {}, size = 40.dp, trackId = trackId)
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
        if (editor == null) row?.durationMs?.let { duration ->
            Text(formatDuration(duration), Modifier.padding(start = 4.dp),
                style = MaterialTheme.typography.labelMedium, color = AutPlayTokens.colors.mutedText)
        }
        if (editor != null) {
            val id = entry.localPlaylistEntryId
            if (reorderEnabled) {
                Box(Modifier.size(48.dp).pointerInput(drag, id) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        drag.pressedHandle = id
                    }
                }
                    .testTag("playlist-drag-$id").semantics {
                        contentDescription = editor.handleLabel
                        customActions = listOfNotNull(
                            moveUp?.let { move -> CustomAccessibilityAction(text.moveUp) { move(); true } },
                            moveDown?.let { move -> CustomAccessibilityAction(text.moveDown) { move(); true } },
                        )
                    }, contentAlignment = Alignment.Center) {
                    Icon(editor.handle, null, Modifier.size(24.dp))
                }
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

private data class PlaylistDropTarget(val id: String, val after: Boolean)

private class PlaylistDragState(private val list: LazyListState) {
    var pressedHandle: String? = null
    var activeId by mutableStateOf<String?>(null)
        private set
    var destination by mutableStateOf<PlaylistDropTarget?>(null)
        private set
    private var pointerY by mutableFloatStateOf(0f)
    private var initialCenterOffset = 0f

    fun start(id: String, y: Float): Boolean {
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return false
        activeId = id
        pointerY = y
        initialCenterOffset = y - (item.offset + item.size / 2f - list.layoutInfo.viewportStartOffset)
        return true
    }

    fun move(delta: Float) {
        pointerY += delta
        findTarget()
    }

    fun findTarget() {
        val source = activeId ?: return
        val center = pointerY - initialCenterOffset + list.layoutInfo.viewportStartOffset
        val nearest = list.layoutInfo.visibleItemsInfo.asSequence()
            .filter { it.contentType == PLAYLIST_ROW && it.key != source }
            .minByOrNull { abs(center - (it.offset + it.size / 2f)) }
        destination = nearest?.let { PlaylistDropTarget(it.key as String, center >= it.offset + it.size / 2f) }
    }

    fun translation(id: String): Float {
        if (activeId != id) return 0f
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return 0f
        return pointerY - initialCenterOffset - (item.offset + item.size / 2f - list.layoutInfo.viewportStartOffset)
    }

    fun edgeScroll(): Float {
        val height = list.layoutInfo.viewportSize.height
        val zone = height * 0.12f
        if (zone <= 0f) return 0f
        return when {
            pointerY < zone -> -24f * ((zone - pointerY) / zone).coerceIn(0f, 1f)
            pointerY > height - zone -> 24f * ((pointerY - height + zone) / zone).coerceIn(0f, 1f)
            else -> 0f
        }
    }

    fun finish() {
        activeId = null
        destination = null
    }
}
