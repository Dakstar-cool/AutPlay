package app.autplay.ui.queue

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.CenteredPlaybackList
import app.autplay.ui.ListDropTarget
import app.autplay.ui.ListReorderHandle
import app.autplay.ui.ReorderListRow
import app.autplay.ui.listReorderModifier
import app.autplay.ui.rememberListReorderState

public data class QueueEditorUiEntry(
    val queueEntryId: String,
    val title: String,
    val artist: String?,
    val isCurrent: Boolean,
    val isUpcoming: Boolean,
)

public data class QueueEditorUiState(
    val entries: List<QueueEditorUiEntry> = emptyList(),
    val editable: Boolean = false,
    val canPrevious: Boolean = false,
    val canNext: Boolean = false,
    val unavailable: Boolean = false,
)

public data class QueueEditorUiActions(
    val moveUp: (String) -> Unit = {},
    val moveDown: (String) -> Unit = {},
    val remove: (String) -> Unit = {},
    val clearUpcoming: () -> Unit = {},
    val moveBefore: (String, String?) -> Unit = { _, _ -> },
    val playEntry: ((String) -> Unit)? = null,
)

private const val QUEUE_NEIGHBORS = 10
private const val UPCOMING_QUEUE_ROW = "queue-upcoming-row"

internal fun queueWindow(entries: List<QueueEditorUiEntry>): List<QueueEditorUiEntry> {
    val current = entries.indexOfFirst(QueueEditorUiEntry::isCurrent)
    if (current < 0) return entries.take(QUEUE_NEIGHBORS)
    return entries.subList(
        (current - QUEUE_NEIGHBORS).coerceAtLeast(0),
        (current + QUEUE_NEIGHBORS + 1).coerceAtMost(entries.size),
    )
}

internal fun queueDropIndex(entries: List<QueueEditorUiEntry>, id: String, target: ListDropTarget): Int? {
    val from = entries.indexOfFirst { it.queueEntryId == id && it.isUpcoming }
    val to = entries.indexOfFirst { it.queueEntryId == target.id && it.isUpcoming }
    if (from < 0 || to < 0) return null
    val before = if (target.after) to + 1 else to
    return before.takeUnless { it == from || it == from + 1 }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun QueueEditorPanel(
    state: QueueEditorUiState,
    actions: QueueEditorUiActions,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth().testTag("queue-editor"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(stringResource(R.string.queue_editor_title), style = MaterialTheme.typography.titleLarge)
            if (state.editable && state.entries.any(QueueEditorUiEntry::isUpcoming)) {
                OutlinedButton(onClick = actions.clearUpcoming) { Text(stringResource(R.string.queue_clear_upcoming)) }
            }
        }
        when {
            state.unavailable -> Text(stringResource(R.string.queue_editor_unavailable), color = MaterialTheme.colorScheme.error)
            state.entries.isEmpty() -> Text(stringResource(R.string.queue_editor_empty), color = AutPlayTokens.colors.mutedText)
            else -> {
                val visible = remember(state.entries) { queueWindow(state.entries) }
                val current = visible.indexOfFirst(QueueEditorUiEntry::isCurrent)
                val listState = rememberLazyListState()
                val drag = rememberListReorderState(listState, UPCOMING_QUEUE_ROW)
                val touch = Modifier.listReorderModifier(drag, state.editable) { id, target ->
                    queueDropIndex(state.entries, id, target)?.let { index ->
                        actions.moveBefore(id, state.entries.getOrNull(index)?.queueEntryId)
                    }
                }
                val moveUpLabel = stringResource(R.string.queue_move_up)
                val moveDownLabel = stringResource(R.string.queue_move_down)
                CenteredPlaybackList(
                    current, visible.getOrNull(current)?.queueEntryId,
                    Modifier.fillMaxSize().testTag("queue-list").then(touch), 10.dp, state = listState,
                ) {
                    itemsIndexed(
                        visible,
                        key = { _, entry -> entry.queueEntryId },
                        contentType = { _, entry -> UPCOMING_QUEUE_ROW.takeIf { entry.isUpcoming } },
                    ) { index, entry ->
                        val id = entry.queueEntryId
                        ReorderListRow(drag, id) { rowModifier ->
                            val play = actions.playEntry
                            val row = if (state.editable && !entry.isCurrent && play != null) {
                                rowModifier.clickable(
                                    role = Role.Button,
                                    onClickLabel = stringResource(R.string.library_play_track, entry.title),
                                ) { play(id) }
                            } else rowModifier
                            QueueEntryRow(entry, row) {
                                if (state.editable && entry.isUpcoming) {
                                    val moveUp = if (visible.getOrNull(index - 1)?.isUpcoming == true) {
                                        { actions.moveUp(id) }
                                    } else null
                                    val moveDown = if (visible.getOrNull(index + 1)?.isUpcoming == true) {
                                        { actions.moveDown(id) }
                                    } else null
                                    ListReorderHandle(drag, id, "queue-drag-$id", moveUp, moveDown, moveUpLabel, moveDownLabel)
                                    Spacer(Modifier.size(8.dp))
                                    IconButton(onClick = { actions.remove(id) }, modifier = Modifier
                                        .size(AutPlayTokens.dimensions.minimumTouchTarget).testTag("queue-remove-$id")) {
                                        Icon(painterResource(R.drawable.ic_autplay_close),
                                            stringResource(R.string.queue_remove), Modifier.size(24.dp))
                                    }
                                }
                            }
                        }
                    }
                    if (current >= 0) item("queue:locked") {
                        Text(stringResource(R.string.queue_current_locked), color = AutPlayTokens.colors.mutedText,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueEntryRow(entry: QueueEditorUiEntry, modifier: Modifier, controls: @Composable () -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth().heightIn(min = 60.dp).testTag("queue-entry-" + entry.queueEntryId),
        shape = MaterialTheme.shapes.medium,
        color = if (entry.isCurrent) MaterialTheme.colorScheme.primaryContainer.copy(alpha = .7f)
            else androidx.compose.ui.graphics.Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = if (entry.isCurrent) 2.dp else 0.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(entry.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                entry.artist?.takeIf(String::isNotBlank)?.let {
                    Text(it, color = AutPlayTokens.colors.mutedText, style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (entry.isCurrent) {
                    Text(stringResource(R.string.queue_current), color = MaterialTheme.colorScheme.primary)
                }
            }
            controls()
        }
    }
}
