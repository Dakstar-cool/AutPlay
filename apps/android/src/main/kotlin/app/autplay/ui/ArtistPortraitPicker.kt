package app.autplay.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.server.ArtistPortraitChoices
import app.autplay.application.server.ArtistPortraitCover
import app.autplay.application.server.ArtistPortraitTarget
import app.autplay.application.sync.ClientEventBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ArtistPortraitEditButton(target: ArtistPortraitTarget?, alternate: ArtistPortraitTarget?) {
    if (target == null) return
    val binding = portraitBinding() ?: return
    val context = LocalContext.current.applicationContext
    val canEdit by key(binding) {
        produceState(false) {
            value = try {
                AutPlayRuntime.serverFeatures(context, binding).canEditArtistPortrait()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }
    if (!canEdit) return
    var show by remember(binding, target, alternate) { mutableStateOf(false) }
    TextButton(onClick = { show = true }, modifier = Modifier.testTag("artist-portrait-edit")) {
        Text(stringResource(R.string.artist_portrait_choose))
    }
    if (show) ArtistPortraitPicker(binding, target, alternate) { show = false }
}

@Composable
private fun ArtistPortraitPicker(
    binding: ClientEventBinding,
    preferred: ArtistPortraitTarget,
    alternate: ArtistPortraitTarget?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf(preferred) }
    var choices by remember { mutableStateOf<ArtistPortraitChoices?>(null) }
    var selected by remember { mutableStateOf<ArtistPortraitCover?>(null) }
    var offset by remember { mutableIntStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var readFailed by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }

    LaunchedEffect(offset, attempt) {
        loading = true
        readFailed = false
        try {
            val api = AutPlayRuntime.serverFeatures(context, binding)
            val page = api.artistPortraitChoices(target, offset)
            val result = if (offset == 0 && target == preferred && alternate != null &&
                page.items.isEmpty() && page.selectedSha256 == null) {
                val other = api.artistPortraitChoices(alternate)
                target = alternate
                other
            } else page
            choices = if (offset == 0) result else result.copy(
                items = (choices?.items.orEmpty() + result.items).distinctBy { it.sha256 },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            readFailed = true
        } finally {
            loading = false
        }
    }

    fun save(cover: ArtistPortraitCover?) {
        if (saving || loading) return
        saving = true
        saveFailed = false
        scope.launch {
            try {
                AutPlayRuntime.serverFeatures(context, binding).selectArtistPortrait(target, cover)
                invalidateChosenArtistPortraits()
                onDismiss()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                saveFailed = true
            } finally {
                saving = false
            }
        }
    }

    AutPlayDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.artist_portrait_choose)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.artist_portrait_shared_description))
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(choices?.items.orEmpty(), key = { it.sha256 }) { cover ->
                        val current = (selected?.sha256 ?: choices?.selectedSha256) == cover.sha256
                        PortraitCoverRow(binding, cover, current, !saving) { selected = cover }
                    }
                    if (loading) item {
                        Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(24.dp))
                        }
                    } else if (readFailed) item {
                        TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.music_retry)) }
                    } else if (choices?.items.isNullOrEmpty()) item {
                        Text(stringResource(R.string.artist_portrait_no_saved_covers))
                    } else choices?.nextOffset?.let { next ->
                        item { TextButton(onClick = { offset = next }, enabled = !saving) {
                            Text(stringResource(R.string.music_catalogue_more))
                        } }
                    }
                }
                if (saveFailed) Text(stringResource(R.string.artist_portrait_save_failed),
                    color = MaterialTheme.colorScheme.error)
                if (choices?.selectedSha256 != null) {
                    TextButton(onClick = { save(null) }, enabled = !saving && !loading) {
                        Text(stringResource(R.string.artist_portrait_restore_automatic))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { selected?.let(::save) },
                enabled = selected != null && !saving && !loading,
                modifier = Modifier.testTag("artist-portrait-save"),
            ) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun PortraitCoverRow(
    binding: ClientEventBinding,
    cover: ArtistPortraitCover,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    val image = rememberArtworkPainter(
        rememberMetadataBitmap(
            binding.serverProfileId.value, cover.sha256, cover.trackRefId, binding, previewOnly = true,
        ),
    )
    Row(
        Modifier.fillMaxWidth()
            .selectable(selected, enabled = enabled && image != null, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) {
            if (image != null) Image(image, null, Modifier.size(52.dp), contentScale = ContentScale.Crop)
        }
        Text(cover.title, Modifier.weight(1f), maxLines = 2)
        RadioButton(selected, onClick = null, enabled = enabled && image != null)
    }
}
