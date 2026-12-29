package app.autplay.ui.settings

import app.autplay.ui.AutPlayDialog

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.work.WorkManager
import app.autplay.R
import app.autplay.application.importing.PhoneMusicRepository
import app.autplay.application.importing.PhoneMusicTrack
import app.autplay.data.settings.NonSecretSettings
import app.autplay.work.PhoneMusicWork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PhoneMusicTools(
    settings: NonSecretSettings,
    onChooseAudio: () -> Unit,
    onChooseLibraryRoot: () -> Unit,
    onRescanLibraryRoot: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var upload by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var permissionDenied by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var tracks by remember { mutableStateOf(emptyList<PhoneMusicTrack>()) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val work by remember(context) { WorkManager.getInstance(context).getWorkInfosByTagFlow(PhoneMusicWork.TAG) }
        .collectAsState(initial = emptyList())
    val uploads by remember(context) { WorkManager.getInstance(context).getWorkInfosByTagFlow(app.autplay.work.PhoneVaultUploadWork.TAG) }
        .collectAsState(initial = emptyList())
    fun scan() {
        open = true
        loading = true
        failed = false
        selected = emptySet()
        scope.launch {
            try { tracks = PhoneMusicRepository(context).scan()
            } catch (error: CancellationException) { throw error
            } catch (_: Exception) { failed = true
            } finally { loading = false }
        }
    }
    val permissions = remember {
        when {
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
            Build.VERSION.SDK_INT >= 29 -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        permissionDenied = permissions.any { grants[it] != true }
        if (!permissionDenied) scan()
    }
    fun start(send: Boolean) {
        upload = send
        permissionDenied = false
        if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) scan()
        else permission.launch(permissions)
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsPageSurface(stringResource(R.string.settings_audio_files)) {
            SettingsHint(stringResource(R.string.music_scan_body))
            Button(onClick = onChooseAudio, modifier = Modifier.fillMaxWidth().testTag("settings-add-audio")) {
                Text(stringResource(R.string.library_add_local))
            }
            OutlinedButton(onClick = { start(false) }, modifier = Modifier.fillMaxWidth().testTag("phone-music-scan")) {
                Text(stringResource(R.string.music_scan_phone))
            }
            if (permissionDenied && !upload) Text(stringResource(R.string.music_permission_required), color = MaterialTheme.colorScheme.error)
            TransferProgress(work)
        }
        val hasFolder = settings.libraryRootTreeUri != null
        SettingsPageSurface(stringResource(if (hasFolder) R.string.settings_folder_selected else R.string.settings_folder_not_selected)) {
            SettingsHint(stringResource(R.string.settings_folder_privacy))
            OutlinedButton(onClick = onChooseLibraryRoot, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (hasFolder) R.string.settings_change_folder else R.string.settings_choose_folder))
            }
            if (hasFolder) {
                OutlinedButton(onClick = onRescanLibraryRoot, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.settings_scan_folder))
                }
            }
        }
        val profile = settings.activeServerProfileId
        if (profile != null || uploads.isNotEmpty()) {
            SettingsPageSurface(stringResource(R.string.profile_personal_server)) {
                if (profile != null) {
                    SettingsHint(stringResource(R.string.music_upload_body))
                    OutlinedButton(onClick = { start(true) }, modifier = Modifier.fillMaxWidth().testTag("phone-music-upload")) {
                        Text(stringResource(R.string.music_upload_title))
                    }
                    if (permissionDenied && upload) Text(stringResource(R.string.music_permission_required), color = MaterialTheme.colorScheme.error)
                }
                TransferProgress(uploads)
                if (profile != null) {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth().testTag("metadata-backfill"),
                        onClick = { app.autplay.work.TrackMetadataWork.backfill(context, profile.value) },
                    ) { Text(stringResource(R.string.metadata_backfill)) }
                }
            }
        }
    }
    if (open) AutPlayDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(if (upload) R.string.music_upload_title else R.string.music_phone_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    loading -> Text(stringResource(R.string.music_scan_loading))
                    failed -> Text(stringResource(R.string.music_scan_failed), color = MaterialTheme.colorScheme.error)
                    tracks.isEmpty() -> Text(stringResource(R.string.music_scan_empty))
                    else -> {
                        TextButton(onClick = { selected = if (selected.size == tracks.size) emptySet() else tracks.map { it.uri }.toSet() }) {
                            Text(stringResource(if (selected.size == tracks.size) R.string.music_clear_selection else R.string.music_select_all))
                        }
                        LazyColumn(Modifier.heightIn(max = 390.dp)) {
                            items(tracks, key = { it.uri }) { track ->
                                fun toggle() { selected = if (track.uri in selected) selected - track.uri else selected + track.uri }
                                val checked = track.uri in selected
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .toggleable(checked, role = Role.Checkbox) { toggle() }.padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Checkbox(checked = checked, onCheckedChange = null)
                                    Column {
                                        Text(track.title, style = MaterialTheme.typography.titleSmall, maxLines = 2)
                                        Text(track.artist, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = selected.isNotEmpty() && !loading, onClick = {
                PhoneMusicWork.enqueue(context, tracks.filter { it.uri in selected }, settings.activeServerProfileId?.value, upload)
                open = false
            }) { Text(stringResource(if (upload) R.string.music_upload_selected else R.string.music_import_selected, selected.size)) }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.music_close)) } },
    )
}

@Composable
private fun TransferProgress(work: List<androidx.work.WorkInfo>) {
    if (work.isEmpty()) return
    SettingsHint(stringResource(
        R.string.music_transfer_progress,
        work.count { it.state == androidx.work.WorkInfo.State.SUCCEEDED },
        work.count { !it.state.isFinished },
        work.count { it.state == androidx.work.WorkInfo.State.FAILED },
    ))
}
