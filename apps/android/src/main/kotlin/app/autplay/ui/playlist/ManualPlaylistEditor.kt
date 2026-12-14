package app.autplay.ui.playlist

import app.autplay.R
import androidx.compose.ui.res.stringResource
import app.autplay.ui.AutPlayDialog
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayIconButton
import app.autplay.ui.AutPlayArtwork
import app.autplay.ui.AutPlayPlatformIcon
import androidx.compose.foundation.selection.selectable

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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

public data class ManualPlaylistUi(
    public val playlistId: String,
    public val name: String,
    public val description: String? = null,
    public val artworkTrackId: String? = null,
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
    public val containingPlaylists: (trackRefId: String) -> Flow<Set<String>> = { flowOf(emptySet()) },
    public val trackTitle: suspend (trackRefId: String) -> String? = { null },
    public val playShuffled: ((playlistId: String) -> Unit)? = null,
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
        ConfirmPlaylistDeletion(name, text, { deleteDialog = false }) { actions.delete(playlistId) }
    }
}

@Composable
internal fun ConfirmPlaylistDeletion(
    name: String, text: ManualPlaylistText, dismiss: () -> Unit, delete: () -> Unit,
) {
    AutPlayDialog(
        onDismissRequest = dismiss,
        title = { Text(name) },
        text = { Text(text.confirmDelete) },
        confirmButton = { Button(onClick = { dismiss(); delete() }) { Text(text.delete) } },
        dismissButton = { OutlinedButton(onClick = dismiss) { Text(text.cancel) } },
    )
}

/** Target chooser used when adding a selected track; callers must provide the exact playlist ID. */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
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
    var submitted by remember(trackRefId) { mutableStateOf(false) }
    val title = key(trackRefId, actions.trackTitle) {
        produceState<String?>(null) { value = actions.trackTitle(trackRefId) }.value
    }
    val containingIds = key(trackRefId, actions.containingPlaylists) {
        val membership = remember { actions.containingPlaylists(trackRefId) }
        membership.collectAsStateWithLifecycle(initialValue = null).value
    }
    if (creating) {
        PlaylistMetadataDialog(
            initialName = "", initialDescription = null,
            confirmLabel = stringResource(R.string.playlist_create_and_add),
            cancelLabel = text.cancel, nameLabel = text.name, descriptionLabel = text.description,
            onDismiss = { creating = false },
            onConfirm = { metadata ->
                if (!submitted) {
                    submitted = true
                    actions.createWithTrack(operationId, metadata.name, metadata.description, trackRefId)
                    onDismiss()
                }
            },
        )
        return
    }
    val selected = playlists.firstOrNull { it.playlistId == selectedId }
    val addingAgain = selected != null && containingIds?.contains(selected.playlistId) == true
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text.selectPlaylist, style = MaterialTheme.typography.titleLarge)
            title?.takeIf(String::isNotBlank)?.let {
                Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedButton(onClick = { creating = true }, modifier = Modifier.fillMaxWidth()) {
                AutPlayPlatformIcon(AutPlayIcon.Playlist, null)
                Text(text.create, modifier = Modifier.padding(start = 8.dp))
            }
            if (containingIds == null && playlists.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(playlists, key = ManualPlaylistUi::playlistId) { playlist ->
                    val isSelected = selectedId == playlist.playlistId
                    val alreadyAdded = containingIds?.contains(playlist.playlistId) == true
                    Surface(
                        color = if (isSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().testTag("playlist-target-${playlist.playlistId}")
                                .selectable(isSelected, role = Role.RadioButton, onClick = { selectedId = playlist.playlistId })
                                .heightIn(min = 60.dp).padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            AutPlayArtwork(playlist.name, size = 40.dp, trackId = playlist.artworkTrackId)
                            Column(Modifier.weight(1f)) {
                                Text(playlist.name, style = MaterialTheme.typography.titleSmall)
                                if (alreadyAdded) Text(stringResource(R.string.playlist_already_contains_track),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            if (alreadyAdded) AutPlayPlatformIcon(AutPlayIcon.Check, null, tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
            if (playlists.isNotEmpty()) Button(
                enabled = selected != null && containingIds != null && !submitted,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (!submitted && selected != null) {
                        submitted = true
                        actions.addTrack(selected.playlistId, trackRefId)
                        onDismiss()
                    }
                },
            ) {
                Text(if (addingAgain) stringResource(R.string.playlist_add_again) else text.add)
            }
        }
    }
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
        title = { Text(stringResource(if (initialName.isEmpty()) R.string.playlist_create else R.string.playlist_rename)) },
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
