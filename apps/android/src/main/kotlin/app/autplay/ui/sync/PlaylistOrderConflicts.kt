package app.autplay.ui.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.sync.PlaylistOrderChoice
import app.autplay.application.sync.PlaylistOrderConflict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PlaylistOrderConflicts(
    conflicts: List<PlaylistOrderConflict>,
    onResolve: suspend (PlaylistOrderConflict, PlaylistOrderChoice) -> Boolean,
) {
    var selected by remember { mutableStateOf<PlaylistOrderConflict?>(null) }
    if (conflicts.isNotEmpty()) {
        Text(stringResource(R.string.sync_playlist_conflicts), style = MaterialTheme.typography.titleMedium)
        conflicts.forEach { conflict ->
            OutlinedButton(onClick = { selected = conflict }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.sync_playlist_conflict_item, conflict.playlistName,
                    conflict.trackTitle ?: stringResource(R.string.track_untitled)))
            }
        }
    }
    selected?.let { conflict ->
        PlaylistOrderConflictDialog(conflict, onResolve, onClose = { selected = null })
    }
}

@Composable
private fun PlaylistOrderConflictDialog(
    conflict: PlaylistOrderConflict,
    onResolve: suspend (PlaylistOrderConflict, PlaylistOrderChoice) -> Boolean,
    onClose: () -> Unit,
) {
    var choice by remember(conflict) { mutableStateOf<PlaylistOrderChoice?>(null) }
    var saving by remember(conflict) { mutableStateOf(false) }
    var failed by remember(conflict) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!saving) onClose() },
        title = { Text(stringResource(R.string.sync_playlist_conflict_title)) },
        text = {
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.sync_playlist_conflict_item, conflict.playlistName,
                    conflict.trackTitle ?: stringResource(R.string.track_untitled)))
                VersionChoice(
                    stringResource(R.string.sync_playlist_conflict_local),
                    conflict.localIndex, conflict.localNextId, conflict.localNextTitle, choice == PlaylistOrderChoice.Local, !saving,
                ) { choice = PlaylistOrderChoice.Local }
                VersionChoice(
                    stringResource(R.string.sync_playlist_conflict_server),
                    conflict.serverIndex, conflict.serverNextId, conflict.serverNextTitle, choice == PlaylistOrderChoice.Server, !saving,
                ) { choice = PlaylistOrderChoice.Server }
                if (failed) Text(stringResource(R.string.sync_playlist_conflict_retry), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(
                enabled = choice != null && !saving && !failed,
                onClick = {
                    val picked = choice ?: return@Button
                    saving = true
                    scope.launch {
                        try {
                            if (onResolve(conflict, picked)) onClose() else failed = true
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            failed = true
                        } finally {
                            saving = false
                        }
                    }
                },
            ) { Text(stringResource(R.string.sync_playlist_conflict_save)) }
        },
        dismissButton = {
            TextButton(onClick = onClose, enabled = !saving) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@Composable
private fun VersionChoice(
    label: String,
    index: Int,
    nextId: String?,
    nextTitle: String?,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick).padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(
                if (nextId == null) stringResource(R.string.sync_playlist_conflict_end, index)
                else stringResource(R.string.sync_playlist_conflict_before,
                    index, nextTitle ?: stringResource(R.string.track_untitled)),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
