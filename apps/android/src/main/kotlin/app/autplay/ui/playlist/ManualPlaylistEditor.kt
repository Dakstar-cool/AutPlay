package app.autplay.ui.playlist

import app.autplay.R
import androidx.compose.ui.res.stringResource
import app.autplay.ui.AutPlayDialog
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayIconButton

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

public data class ManualPlaylistUi(
    public val playlistId: String,
    public val name: String,
    public val description: String? = null,
)

/** Stable commands for the local-first playlist mutation boundary. */
public data class ManualPlaylistActions(
    public val create: (name: String, description: String?) -> Unit = { _, _ -> },
    public val rename: (playlistId: String, name: String, description: String?) -> Unit = { _, _, _ -> },
    public val delete: (playlistId: String) -> Unit = {},
    public val addTrack: (playlistId: String, trackRefId: String) -> Unit = { _, _ -> },
    public val moveEntryBefore: (entryId: String, beforeEntryId: String?) -> Unit = { _, _ -> },
    public val playEntry: (entryId: String) -> Unit = {},
    public val createWithTrack: (operationId: String, name: String, description: String?, trackRefId: String) -> Unit = { _, _, _, _ -> },
)

public data class ManualPlaylistText(
    public val create: String = "Create playlist",
    public val rename: String = "Rename",
    public val delete: String = "Delete",
    public val cancel: String = "Cancel",
    public val save: String = "Save",
    public val add: String = "Add",
    public val remove: String = "Remove",
    public val moveUp: String = "Move up",
    public val moveDown: String = "Move down",
    public val name: String = "Playlist name",
    public val description: String = "Description (optional)",
    public val selectPlaylist: String = "Choose playlist",
    public val confirmDelete: String = "Delete this playlist?",
    public val empty: String = "This playlist is empty.",
    public val play: String = "Play",
)

@Composable
internal fun localizedPlaylistText() = ManualPlaylistText(
        create = stringResource(R.string.playlist_create),
        rename = stringResource(R.string.playlist_rename),
        delete = stringResource(R.string.playlist_delete),
        cancel = stringResource(R.string.action_cancel),
        save = stringResource(R.string.action_save),
        add = stringResource(R.string.playlist_add_selected),
        remove = stringResource(R.string.action_remove),
        moveUp = stringResource(R.string.playlist_move_up),
        moveDown = stringResource(R.string.playlist_move_down),
        name = stringResource(R.string.playlist_name),
        description = stringResource(R.string.playlist_description),
        selectPlaylist = stringResource(R.string.playlist_select_target),
        confirmDelete = stringResource(R.string.playlist_confirm_delete),
        empty = stringResource(R.string.playlist_empty),
        play = stringResource(R.string.action_play),
    )

public fun normalizeManualPlaylistMetadata(name: String, description: String?): ManualPlaylistMetadata? {
    val normalizedName = name.trim()
    val normalizedDescription = description?.trim()?.takeIf(String::isNotEmpty)
    return if (normalizedName.length in 1..120 && (normalizedDescription == null || normalizedDescription.length <= 500)) {
        ManualPlaylistMetadata(normalizedName, normalizedDescription)
    } else null
}

public data class ManualPlaylistMetadata(public val name: String, public val description: String?)

@Composable
internal fun PlaylistMetadataActions(
    playlistId: String,
    name: String,
    description: String?,
    actions: ManualPlaylistActions,
    text: ManualPlaylistText,
) {
    var metadataDialog by remember(playlistId) { mutableStateOf(false) }
    var deleteDialog by remember(playlistId) { mutableStateOf(false) }
    AutPlayIconButton(AutPlayIcon.Edit, R.string.playlist_rename, onClick = { metadataDialog = true })
    AutPlayIconButton(AutPlayIcon.Delete, R.string.playlist_delete, onClick = { deleteDialog = true })
    if (metadataDialog) {
        PlaylistMetadataDialog(
            initialName = name,
            initialDescription = description,
            confirmLabel = text.save,
            cancelLabel = text.cancel,
            nameLabel = text.name,
            descriptionLabel = text.description,
            onDismiss = { metadataDialog = false },
            onConfirm = { metadata -> actions.rename(playlistId, metadata.name, metadata.description); metadataDialog = false },
        )
    }
    if (deleteDialog) {
        AutPlayDialog(
            onDismissRequest = { deleteDialog = false },
            text = { Text(text.confirmDelete) },
            confirmButton = { Button(onClick = { actions.delete(playlistId); deleteDialog = false }) { Text(text.delete) } },
            dismissButton = { OutlinedButton(onClick = { deleteDialog = false }) { Text(text.cancel) } },
        )
    }
}

/** Target chooser used when adding a selected track; callers must provide the exact playlist ID. */
@Composable
public fun AddTrackToPlaylistDialog(
    trackRefId: String,
    playlists: List<ManualPlaylistUi>,
    actions: ManualPlaylistActions,
    onDismiss: () -> Unit,
    text: ManualPlaylistText = localizedPlaylistText(),
) {
    val operationId = rememberSaveable(trackRefId) { java.util.UUID.randomUUID().toString() }
    var creating by rememberSaveable(trackRefId) { mutableStateOf(false) }
    var selectedId by rememberSaveable(trackRefId) { mutableStateOf<String?>(null) }
    if (creating) {
        PlaylistMetadataDialog(
            initialName = "", initialDescription = null,
            confirmLabel = stringResource(R.string.playlist_create_and_add),
            cancelLabel = text.cancel, nameLabel = text.name, descriptionLabel = text.description,
            onDismiss = { creating = false },
            onConfirm = { metadata ->
                actions.createWithTrack(operationId, metadata.name, metadata.description, trackRefId)
                onDismiss()
            },
        )
        return
    }
    AutPlayDialog(
        onDismissRequest = onDismiss,
        title = { Text(text.selectPlaylist) },
        text = {
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                item { OutlinedButton(onClick = { creating = true }) { Text(text.create) } }
                items(playlists, key = ManualPlaylistUi::playlistId) { playlist ->
                    Row(
                        modifier = Modifier.fillMaxWidth().testTag("playlist-target-${playlist.playlistId}"),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selectedId == playlist.playlistId, onClick = { selectedId = playlist.playlistId })
                        Text(playlist.name, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = playlists.any { it.playlistId == selectedId },
                onClick = { selectedId?.let { actions.addTrack(it, trackRefId) }; onDismiss() },
            ) { Text(text.add) }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text(text.cancel) } },
    )
}

@Composable
public fun CreateManualPlaylistDialog(
    actions: ManualPlaylistActions,
    onDismiss: () -> Unit,
    text: ManualPlaylistText = localizedPlaylistText(),
) {
    PlaylistMetadataDialog(
        initialName = "",
        initialDescription = null,
        confirmLabel = text.create,
        cancelLabel = text.cancel,
        nameLabel = text.name,
        descriptionLabel = text.description,
        onDismiss = onDismiss,
        onConfirm = { metadata -> actions.create(metadata.name, metadata.description); onDismiss() },
    )
}

/** The playlist library surface delegates entry editing to the detail screen. */
@Composable
public fun ManualPlaylistHub(
    playlists: List<ManualPlaylistUi>,
    selectedTrackRefId: String?,
    actions: ManualPlaylistActions,
    modifier: Modifier = Modifier,
    onOpenPlaylist: (String) -> Unit = {},
    text: ManualPlaylistText = localizedPlaylistText(),
) {
    var createDialog by remember { mutableStateOf(false) }
    var addDialog by remember { mutableStateOf(false) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { createDialog = true }) { Text(text.create) }
        if (selectedTrackRefId != null) {
            OutlinedButton(onClick = { addDialog = true }) { Text(text.add) }
        }
        if (playlists.isNotEmpty()) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).testTag("playlist-hub-list"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(playlists, key = ManualPlaylistUi::playlistId) { playlist ->
                    OutlinedButton(
                        onClick = { onOpenPlaylist(playlist.playlistId) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag("playlist-open-${playlist.playlistId}"),
                    ) {
                        Text(playlist.name)
                    }
                }
            }
        }
    }
    if (createDialog) CreateManualPlaylistDialog(actions, onDismiss = { createDialog = false }, text = text)
    if (addDialog && selectedTrackRefId != null) {
        AddTrackToPlaylistDialog(selectedTrackRefId, playlists, actions, onDismiss = { addDialog = false }, text = text)
    }
}

@Composable
private fun PlaylistMetadataDialog(
    initialName: String,
    initialDescription: String?,
    confirmLabel: String,
    cancelLabel: String,
    nameLabel: String,
    descriptionLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (ManualPlaylistMetadata) -> Unit,
) {
    var name by rememberSaveable(initialName) { mutableStateOf(initialName) }
    var description by rememberSaveable(initialDescription) { mutableStateOf(initialDescription.orEmpty()) }
    val metadata = normalizeManualPlaylistMetadata(name, description)
    AutPlayDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text(nameLabel) }, singleLine = true)
                OutlinedTextField(value = description, onValueChange = { description = it }, label = { Text(descriptionLabel) })
            }
        },
        confirmButton = { Button(enabled = metadata != null, onClick = { metadata?.let(onConfirm) }) { Text(confirmLabel) } },
        dismissButton = { OutlinedButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text(cancelLabel) } },
    )
}
