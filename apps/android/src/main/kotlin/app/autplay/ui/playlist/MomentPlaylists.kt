package app.autplay.ui.playlist

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.autplay.R
import app.autplay.data.local.*
import app.autplay.playback.MomentMode
import app.autplay.ui.AutPlayArtwork
import app.autplay.ui.AutPlayDialog
import app.autplay.ui.AutPlayDropdownMenuItem
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayIconButton
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.ListReorderHandle
import app.autplay.ui.ListReorderState
import app.autplay.ui.ReorderListRow
import app.autplay.ui.TrackActionsMenu
import app.autplay.ui.listReorderModifier
import app.autplay.ui.rememberListReorderState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
private fun modeText(mode: MomentMode) = stringResource(when (mode) {
    MomentMode.CONTINUOUS -> R.string.moments_continuous
    MomentMode.SETS -> R.string.moments_sets
    MomentMode.INTERVAL -> R.string.moments_interval
})

@Composable
private fun playbackMode(list: MomentPlaylist): String {
    val mode = MomentMode.valueOf(list.mode)
    val rest = if (mode == MomentMode.INTERVAL) " · " + stringResource(R.string.moments_rest, list.restSeconds) else ""
    return modeText(mode) + rest
}

@Composable
internal fun MomentPlaylists(
    session: MomentSession, summaries: List<MomentSummary>?, choosing: Boolean, busy: Boolean,
    onNew: () -> Unit, onOpen: (String) -> Unit,
) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
        item {
            Button(onClick = onNew, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Icon(painterResource(R.drawable.ic_autplay_add), null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.moments_new_list))
            }
        }
        if (summaries == null) item { MomentNotice(R.string.moments_loading_list) }
        else if (summaries.isEmpty()) item {
            Text(stringResource(if (choosing) R.string.moments_first_list else R.string.moments_first),
                Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodyLarge)
        }
        items(summaries.orEmpty(), key = { it.playlist.id }) { summary ->
            val list = summary.playlist
            Surface(shape = MaterialTheme.shapes.medium, color = AutPlayTokens.colors.raisedSurface) {
                Row(Modifier.fillMaxWidth().testTag("moment-list-${list.id}")
                    .clickable(enabled = !busy, role = Role.Button) { onOpen(list.id) }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AutPlayArtwork(list.name, Modifier.clearAndSetSemantics {}, size = 64.dp,
                        painter = session.artwork(summary.artworkRef))
                    Column(Modifier.weight(1f)) {
                        Text(list.name, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                            overflow = TextOverflow.Ellipsis)
                        Text(pluralStringResource(R.plurals.moments_count, summary.clipCount, summary.clipCount) +
                            " · " + momentTime(summary.durationMs), style = MaterialTheme.typography.bodyMedium,
                            color = AutPlayTokens.colors.mutedText)
                        Text(playbackMode(list), style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}

@Composable
internal fun MomentSettings(
    list: MomentPlaylist?, busy: Boolean,
    submit: (MomentPlaylist?, String, MomentMode, Int, Boolean) -> Unit,
) {
    // Preserve the original revision for the repository's stale-write check.
    val old = remember { list }
    var name by remember { mutableStateOf(old?.name.orEmpty()) }
    var seconds by remember { mutableStateOf((old?.restSeconds ?: 60).toString()) }
    var mode by remember { mutableStateOf(old?.mode?.let(MomentMode::valueOf) ?: MomentMode.CONTINUOUS) }
    var confirm by remember { mutableStateOf(false) }
    val rest = seconds.toIntOrNull() ?: 0
    Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(name, { if (it.length <= 120) name = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.moments_name)) })
        Column(Modifier.selectableGroup()) {
            MomentMode.entries.forEach { option ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(mode == option, role = Role.RadioButton, onClick = { mode = option }),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = mode == option, onClick = null)
                    Spacer(Modifier.width(12.dp))
                    Text(modeText(option), Modifier.weight(1f))
                }
            }
        }
        MomentNotice(when (mode) {
            MomentMode.CONTINUOUS -> R.string.moments_continuous_hint
            MomentMode.SETS -> R.string.moments_manual_hint
            MomentMode.INTERVAL -> R.string.moments_interval_hint
        })
        if (mode == MomentMode.INTERVAL) OutlinedTextField(seconds, {
            if (it.length <= 4 && it.all(Char::isDigit)) seconds = it
        }, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.moments_seconds)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            isError = rest !in 1..3600, singleLine = true)
        Button(onClick = { submit(old, name, mode, rest.takeIf { it in 1..3600 } ?: old?.restSeconds ?: 60, false) },
            enabled = !busy && name.isNotBlank() && (mode != MomentMode.INTERVAL || rest in 1..3600),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.moments_done)) }
        if (old != null) {
            TextButton(onClick = { confirm = true }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.moments_delete), color = MaterialTheme.colorScheme.error)
            }
            if (confirm) ConfirmMomentRemoval(old.name, { confirm = false }) {
                confirm = false
                submit(old, old.name, MomentMode.valueOf(old.mode), old.restSeconds, true)
            }
        }
    }
}

@Composable
private fun ConfirmMomentRemoval(title: String, cancel: () -> Unit, remove: () -> Unit) {
    AutPlayDialog(onDismissRequest = cancel,
        text = { Text(stringResource(R.string.moments_remove, title)) },
        dismissButton = {
            TextButton(onClick = cancel, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(android.R.string.cancel))
            }
        },
        confirmButton = {
            TextButton(onClick = remove, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.moments_delete), color = MaterialTheme.colorScheme.error)
            }
        })
}

private data class CurrentMoment(val snapshot: String, val entry: String, val unavailable: Boolean)
private const val MOMENT_ROW = "moment-row"

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MomentList(
    session: MomentSession, list: MomentPlaylist, savedId: String?, busy: Boolean, reordering: Boolean,
    onToggleOrder: () -> Unit,
    onSettings: () -> Unit, onEdit: (MomentRow) -> Unit, onPlay: (MomentRow) -> Unit,
    onMove: (MomentEntry, MomentEntry, Boolean) -> Unit, onRemove: (MomentEntry) -> Unit,
) {
    val repo = session.repo
    val rows = remember(repo, list.id) {
        repo.dao.details(repo.profile, list.id)
    }.collectAsStateWithLifecycle(initialValue = null).value
    if (rows == null) {
        MomentNotice(R.string.moments_loading_list)
        return
    }
    val current by remember(session) {
        session.playback.map { state ->
            val unavailable = state.unavailableReason == "MOMENT_UNAVAILABLE"
            if ((state.isPlaying || unavailable) && state.queueSnapshotId != null && state.queueEntryId != null)
                CurrentMoment(state.queueSnapshotId, state.queueEntryId, unavailable) else null
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(null)
    val activeId by key(current, rows, list.id) {
        produceState<String?>(null) {
            current?.let { (snapshot, entry) ->
                value = repo.playingEntry(list.id, snapshot, entry, rows.map { it.row })
            }
        }
    }
    val scroll = rememberLazyListState()
    val drag = rememberListReorderState(scroll, MOMENT_ROW)
    val canReorder = rows.size > 1
    val touch = Modifier.listReorderModifier(drag, reordering && canReorder && !busy) { id, target ->
        val from = rows.indexOfFirst { it.row.entry.id == id }
        val to = rows.indexOfFirst { it.row.entry.id == target.id }
        if (from >= 0 && to >= 0) {
            val before = to + if (target.after) 1 else 0
            if (before != from && before != from + 1) onMove(rows[from].row.entry, rows[to].row.entry, target.after)
        }
    }
    val savedIndex = rows.indexOfFirst { it.row.entry.id == savedId }
    LaunchedEffect(savedId, savedIndex) {
        if (savedIndex >= 0) scroll.scrollToItem(savedIndex)
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(playbackMode(list), Modifier.weight(1f), color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.titleMedium)
        if (reordering) {
            AutPlayIconButton(AutPlayIcon.Check, R.string.detail_finish_edit, onToggleOrder,
                modifier = Modifier.testTag("moment-toggle-order"), enabled = !busy)
        } else if (canReorder) {
            TrackActionsMenu(Modifier.testTag("moment-actions"), R.string.playlist_actions) { dismiss ->
                AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.moments_reorder)) }, enabled = !busy,
                    onClick = { dismiss(); onToggleOrder() })
                AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.moments_mode_action)) }, enabled = !busy,
                    onClick = { dismiss(); onSettings() })
            }
        } else IconButton(onClick = onSettings, enabled = !busy, modifier = Modifier.size(48.dp)) {
            Icon(painterResource(R.drawable.ic_autplay_edit), stringResource(R.string.moments_mode_action))
        }
    }
    if (rows.isEmpty()) {
        Text(stringResource(R.string.moments_empty))
        return
    }
    LazyColumn(state = scroll, modifier = touch.testTag("moment-entries"), contentPadding = PaddingValues(vertical = 8.dp),
        overscrollEffect = if (reordering) null else rememberOverscrollEffect(),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        itemsIndexed(rows, key = { _, detail -> detail.row.entry.id }, contentType = { _, _ -> MOMENT_ROW }) { index, detail ->
            val entry = detail.row.entry
            ReorderListRow(drag, entry.id) { rowModifier ->
                MomentItem(session, detail, rowModifier, playing = activeId == entry.id && current?.unavailable == false,
                    unavailable = activeId == entry.id && current?.unavailable == true, saved = savedId == entry.id,
                    busy = busy, drag = if (reordering) drag else null,
                    moveUp = if (!busy && index > 0) {
                        { onMove(entry, rows[index - 1].row.entry, false) }
                    } else null,
                    moveDown = if (!busy && index < rows.lastIndex) {
                        { onMove(entry, rows[index + 1].row.entry, true) }
                    } else null,
                    onPlay = { onPlay(detail.row) }, onEdit = { onEdit(detail.row) }, onRemove = onRemove)
            }
        }
    }
}

@Composable
private fun MomentItem(
    session: MomentSession, detail: MomentDetail, modifier: Modifier,
    playing: Boolean, unavailable: Boolean, saved: Boolean, busy: Boolean,
    drag: ListReorderState?, moveUp: (() -> Unit)?, moveDown: (() -> Unit)?,
    onPlay: () -> Unit, onEdit: () -> Unit, onRemove: (MomentEntry) -> Unit,
) {
    val entry = detail.row.entry
    val ref = detail.row.ref
    val title = entry.title?.takeIf { it.isNotBlank() } ?: detail.trackTitle?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.moments_track)
    val artist = detail.artist?.takeIf { it.isNotBlank() } ?: stringResource(R.string.library_unknown_artist)
    val bounds = stringResource(R.string.moments_bounds, momentTime(entry.startMs), momentTime(entry.endMs))
    val duration = momentTime(entry.endMs - entry.startMs)
    var menu by remember { mutableStateOf(false) }
    var pendingRemoval by remember { mutableStateOf<MomentEntry?>(null) }
    Surface(modifier = modifier, shape = MaterialTheme.shapes.small,
        color = if (playing || saved) AutPlayTokens.colors.softAccent else MaterialTheme.colorScheme.surface) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val large = LocalDensity.current.fontScale > 1.3f
            Row(Modifier.weight(1f).testTag("moment-play-${entry.id}")
                .clickable(enabled = ref != null && !busy, role = Role.Button,
                    onClickLabel = stringResource(R.string.moments_play), onClick = onPlay)
                .heightIn(min = 64.dp).padding(vertical = 8.dp, horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AutPlayArtwork(title, Modifier.clearAndSetSemantics {}, size = 44.dp, painter = session.artwork(ref))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = if (large) 2 else 1,
                        overflow = TextOverflow.Ellipsis)
                    Text(artist, style = MaterialTheme.typography.bodyMedium, maxLines = if (large) 2 else 1,
                        overflow = TextOverflow.Ellipsis, color = AutPlayTokens.colors.mutedText)
                    Text(bounds, style = MaterialTheme.typography.bodySmall)
                    if (large) Text(stringResource(R.string.moments_duration, duration),
                        style = MaterialTheme.typography.labelLarge)
                    if (playing) Text(stringResource(R.string.moments_now_playing),
                        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                    if (saved) Text(stringResource(R.string.moments_saved),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.labelLarge)
                    if (ref == null || unavailable) {
                        Text(stringResource(if (ref == null) R.string.moments_missing else R.string.moments_unavailable),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
                if (!large) Text(duration, style = MaterialTheme.typography.labelLarge)
            }
            if (drag != null) {
                if (moveUp != null || moveDown != null || busy) {
                    ListReorderHandle(drag, entry.id, "moment-drag-${entry.id}", moveUp, moveDown,
                        stringResource(R.string.moments_move_up), stringResource(R.string.moments_move_down),
                        label = stringResource(R.string.moments_drag, title, bounds))
                }
                IconButton(onClick = { pendingRemoval = entry }, enabled = !busy,
                    modifier = Modifier.size(48.dp).testTag("moment-remove-${entry.id}")) {
                    Icon(painterResource(R.drawable.ic_autplay_close),
                        stringResource(R.string.moments_remove_entry, title, bounds), Modifier.size(24.dp))
                }
            } else Box {
                IconButton(onClick = { menu = true }, enabled = !busy,
                    modifier = Modifier.size(48.dp).testTag("moment-menu-${entry.id}")) {
                    Icon(painterResource(R.drawable.ic_autplay_more_vertical),
                        stringResource(R.string.moments_menu, title, bounds))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.moments_edit)) },
                        enabled = ref != null, onClick = { menu = false; onEdit() })
                    AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.moments_delete),
                        color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; pendingRemoval = entry })
                }
            }
        }
    }
    pendingRemoval?.let { original ->
        ConfirmMomentRemoval(title, { pendingRemoval = null }) {
            pendingRemoval = null
            onRemove(original)
        }
    }
}
