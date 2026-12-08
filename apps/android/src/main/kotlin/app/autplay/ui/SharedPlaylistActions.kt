package app.autplay.ui

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.library.ExternalCollection
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.library.PlaylistImportFile
import app.autplay.application.library.SharedPlaylist
import app.autplay.application.library.playlistPublication
import app.autplay.application.library.trackMusicPublication
import app.autplay.application.library.albumMusicPublication
import app.autplay.application.library.CoreReleaseDetail
import app.autplay.application.server.AlbumTracklist
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

private fun NonSecretSettings.playlistBinding(): ClientEventBinding? {
    if (accountSignedOut) return null
    val profile = activeServerProfileId ?: return null
    return ClientEventBinding(activeUserId ?: return null, deviceId ?: return null, profile)
}

@Composable
internal fun SharePlaylistAction(playlistId: String, hiddenEntries: () -> Set<String> = { emptySet() }) {
    var confirm by rememberSaveable(playlistId) { mutableStateOf(false) }
    AutPlayIconButton(AutPlayIcon.Share, R.string.playlist_share, onClick = { confirm = true })
    if (confirm) SharePublicationDialog(
        playlistId,
        R.string.playlist_share,
        R.string.playlist_share_permanent,
        onDismiss = { confirm = false },
    ) { database, profile -> playlistPublication(database, playlistId, profile, hiddenEntries()) }
}

@Composable
internal fun ShareTrackDialog(trackId: String, onDismiss: () -> Unit) {
    val untitled = stringResource(R.string.track_share_untitled)
    SharePublicationDialog(
        trackId,
        R.string.track_share,
        R.string.music_share_notice,
        onDismiss,
        music = true,
    ) { database, profile -> trackMusicPublication(database, trackId, profile, untitled) }
}

@Composable
internal fun ShareAlbumAction(
    id: String,
    title: String?,
    artist: String?,
    local: CoreReleaseDetail?,
    online: AlbumTracklist?,
) {
    val edition = online?.takeIf { it.edition != null && it.tracks.isNotEmpty() }
    val tracks = local?.tracks.orEmpty()
    val shareable = !title.isNullOrBlank() &&
        (edition != null || (local?.releaseMbid == null && tracks.isNotEmpty()))
    var confirm by rememberSaveable(id) { mutableStateOf(false) }
    AutPlayIconButton(AutPlayIcon.Share, R.string.music_share_album,
        onClick = { confirm = true }, enabled = shareable)
    if (confirm && shareable) SharePublicationDialog(
        id,
        R.string.music_share_album,
        R.string.music_share_notice,
        onDismiss = { confirm = false },
        music = true,
    ) { database, profile ->
        albumMusicPublication(database, profile, requireNotNull(title), artist, edition, tracks,
            localEditionRows(edition, tracks))
    }
}

@Composable
private fun SharePublicationDialog(
    targetId: String,
    @StringRes title: Int,
    @StringRes notice: Int,
    onDismiss: () -> Unit,
    music: Boolean = false,
    publication: suspend (AutPlayDatabase, String) -> JsonObject,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(targetId) { mutableStateOf(false) }
    var error by remember(targetId) { mutableIntStateOf(0) }
    AutPlayDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(title)) },
        text = { Column {
            Text(stringResource(notice))
            if (error != 0) Text(stringResource(error))
        } },
        confirmButton = { TextButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                try {
                    val binding = applicationNonSecretSettingsStore(context).settings.first().playlistBinding()
                    if (binding == null) error = R.string.playlist_share_needs_server
                    else {
                        val body = publication(AutPlayRuntime.database(context), binding.serverProfileId.value)
                        val server = AutPlayRuntime.serverFeatures(context, binding)
                        val url = if (music) server.publishMusicShare(body) else server.publishPlaylist(body)
                        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
                        context.startActivity(Intent.createChooser(intent, null))
                        onDismiss()
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { error = R.string.playlist_share_error }
                finally { busy = false }
            }
        }) { Text(stringResource(R.string.playlist_share_link)) } },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun LibraryImportAction(importing: Boolean, onAddAudio: () -> Unit, onChooseFolder: () -> Unit, onOpenHistory: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by remember(context) { applicationNonSecretSettingsStore(context).settings }.collectAsState(initial = null)
    val recipient = settings?.playlistBinding()
    var choosingSource by rememberSaveable { mutableStateOf(false) }
    var opening by rememberSaveable(recipient) { mutableStateOf(false) }
    var link by rememberSaveable(recipient) { mutableStateOf("") }
    var uri by rememberSaveable(recipient) { mutableStateOf<String?>(null) }
    var operation by rememberSaveable(recipient) { mutableStateOf<String?>(null) }
    var snapshot by remember(uri) { mutableStateOf<PlaylistImportFile?>(null) }
    var error by remember(uri) { mutableIntStateOf(0) }
    var busy by remember(uri) { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { selected ->
        if (selected != null) {
            opening = false
            operation = LocalId.random().value
            uri = selected.toString()
        }
    }
    Button(onClick = { choosingSource = true }, modifier = Modifier.testTag("library-import")) {
        Text(stringResource(R.string.library_add_music))
    }
    var externalLink by rememberSaveable(recipient) { mutableStateOf<String?>(null) }
    var favorites by rememberSaveable(recipient) { mutableStateOf(false) }
    if (choosingSource) ModalBottomSheet(
        onDismissRequest = { choosingSource = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.library_add_music), style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.settings_phone_music), style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = { choosingSource = false; onAddAudio() },
                    enabled = !importing, modifier = Modifier.fillMaxWidth().testTag("library-import-audio")) {
                    Text(stringResource(if (importing) R.string.library_adding_local else R.string.library_add_local))
                }
                OutlinedButton(onClick = { choosingSource = false; onChooseFolder() }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.settings_choose_folder))
                }
                Text(stringResource(R.string.library_import), style = MaterialTheme.typography.titleMedium)
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = recipient != null,
                    onClick = {
                        choosingSource = false
                        opening = true
                    },
                ) { Text(stringResource(R.string.playlist_import_file)) }
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = recipient != null,
                    onClick = {
                        choosingSource = false
                        favorites = false
                        externalLink = ""
                    },
                ) { Text(stringResource(R.string.ext_import)) }
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = recipient != null,
                    onClick = {
                        choosingSource = false
                        favorites = true
                        externalLink = ""
                    },
                ) { Text(stringResource(R.string.ext_favorites)) }
                if (settings != null && recipient == null) Text(stringResource(R.string.playlist_import_needs_account))
                TextButton(onClick = { choosingSource = false; onOpenHistory() }) {
                    Text(stringResource(R.string.nav_import_review))
                }
            }
    }
    if (recipient != null) externalLink?.let { initial ->
        ExternalCollectionDialog(recipient, initial, favorites) { externalLink = null }
    }
    if (opening) AutPlayDialog(
        onDismissRequest = { opening = false },
        title = { Text(stringResource(R.string.playlist_import_file)) },
        text = { Column {
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.playlist_choose_file)) }
            OutlinedTextField(value = link, onValueChange = { link = it.take(2048) }, singleLine = true,
                label = { Text(stringResource(R.string.playlist_link)) })
        } },
        confirmButton = { TextButton(enabled = link.trim().let { it.startsWith("https://") || it.startsWith("http://") }, onClick = {
            operation = LocalId.random().value
            if (ExternalCollection.isProviderLink(link)) {
                favorites = false
                externalLink = link.trim()
            } else uri = link.trim()
            opening = false
        }) { Text(stringResource(R.string.playlist_preview)) } },
        dismissButton = { TextButton(onClick = { opening = false }) { Text(stringResource(android.R.string.cancel)) } },
    )
    val fallbackName = stringResource(R.string.playlist_import_file)
    LaunchedEffect(uri, fallbackName) {
        val selected = uri?.let(Uri::parse) ?: return@LaunchedEffect
        try {
            snapshot = withContext(Dispatchers.IO) {
                if (selected.scheme in setOf("http", "https")) {
                    val current = applicationNonSecretSettingsStore(context).settings.first()
                    check(current.playlistBinding() == recipient)
                    return@withContext AutPlayRuntime.serverFeatures(context, checkNotNull(recipient))
                        .openPlaylistLink(selected.toString())
                }
                require(selected.scheme == "content")
                checkNotNull(context.contentResolver.openInputStream(selected)).use { input ->
                    val buffer = ByteArray(8192)
                    val output = ByteArrayOutputStream()
                    while (true) {
                        val size = input.read(buffer)
                        if (size < 0) break
                        require(output.size() + size <= SharedPlaylist.MAX_FILE_BYTES)
                        output.write(buffer, 0, size)
                    }
                    val name = context.contentResolver.query(selected, arrayOf(OpenableColumns.DISPLAY_NAME),
                        null, null, null)?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                    PlaylistImportFile.decode(output.toByteArray(), name ?: fallbackName)
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = R.string.playlist_invalid_file }
    }
    if (uri == null) return
    val document = snapshot
    AutPlayDialog(
        onDismissRequest = { if (!busy) uri = null },
        title = { Text(document?.name ?: stringResource(R.string.playlist_import_file)) },
        text = { Column {
            if (document != null) Text(stringResource(R.string.playlist_save_count, document.entries.size))
            if (error != 0) Text(stringResource(error))
            if (busy || (document == null && error == 0)) LinearProgressIndicator()
        } },
        confirmButton = { TextButton(enabled = document != null && !busy, onClick = {
            val copy = document ?: return@TextButton
            val copyId = LocalId(checkNotNull(operation))
            busy = true
            scope.launch {
                try {
                    val current = applicationNonSecretSettingsStore(context).settings.first()
                    check(current.playlistBinding() == recipient)
                    val repository = LibraryVerticalSliceRepository(AutPlayRuntime.database(context),
                        syncScheduler = AutPlayRuntime.syncScheduler(context))
                    repository.saveImportedPlaylist(checkNotNull(recipient), copyId, copy, System.currentTimeMillis())
                    Toast.makeText(context, R.string.playlist_copy_saved, Toast.LENGTH_SHORT).show()
                    uri = null
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { error = R.string.playlist_save_error }
                finally { busy = false }
            }
        }) { Text(stringResource(R.string.playlist_save_copy)) } },
        dismissButton = { TextButton(enabled = !busy, onClick = { uri = null }) { Text(stringResource(android.R.string.cancel)) } },
    )
}
