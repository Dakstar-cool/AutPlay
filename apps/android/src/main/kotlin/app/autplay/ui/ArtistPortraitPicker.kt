package app.autplay.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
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
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.sync.ClientEventBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ArtistPortraitEditButton(
    target: ArtistPortraitTarget?,
    alternate: ArtistPortraitTarget?,
    modifier: Modifier = Modifier,
    locked: Boolean = false,
) {
    if (target == null) return
    val binding = portraitBinding() ?: return
    val context = LocalContext.current.applicationContext
    val editable by key(binding, target, alternate) {
        produceState<ArtistPortraitTarget?>(null) {
            value = try {
                val api = AutPlayRuntime.serverFeatures(context, binding)
                val access = api.artistPortraitAccess(target)
                when {
                    access.locked -> {
                        if (!locked) invalidateChosenArtistPortraits()
                        null
                    }
                    access.canEdit -> target
                    else -> alternate?.takeIf { api.artistPortraitAccess(it).canEdit }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }
    val editableTarget = editable ?: return
    var show by remember(binding, editableTarget) { mutableStateOf(false) }
    var fixed by remember(binding, editableTarget) { mutableStateOf(false) }
    if (!fixed && !locked) {
        Box(modifier) {
            TrackActionsMenu(Modifier.background(MaterialTheme.colorScheme.surface, CircleShape)
                .testTag("artist-portrait-menu")) { dismiss ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(stringResource(R.string.artist_portrait_choose)) },
                    onClick = { dismiss(); show = true },
                    modifier = Modifier.testTag("artist-portrait-edit"),
                )
            }
        }
    }
    if (show) ArtistPortraitPicker(
        binding, editableTarget, alternate.takeIf { editableTarget == target },
        onLocked = { fixed = true }, onDismiss = { show = false },
    )
}

@Composable
private fun ArtistPortraitPicker(
    binding: ClientEventBinding,
    preferred: ArtistPortraitTarget,
    alternate: ArtistPortraitTarget?,
    onLocked: () -> Unit,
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
    var locked by remember { mutableStateOf(false) }

    fun applyLock() {
        locked = true
        onLocked()
        invalidateChosenArtistPortraits()
    }

    LaunchedEffect(offset, attempt) {
        loading = true
        readFailed = false
        try {
            val api = AutPlayRuntime.serverFeatures(context, binding)
            val page = api.artistPortraitChoices(target, offset)
            val result = if (offset == 0 && target == preferred && alternate != null &&
                page.items.isEmpty() && !page.locked) {
                val other = api.artistPortraitChoices(alternate)
                target = alternate
                other
            } else page
            if (result.locked) applyLock()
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

    fun save(cover: ArtistPortraitCover) {
        if (saving || loading || locked) return
        saving = true
        saveFailed = false
        scope.launch {
            try {
                AutPlayRuntime.serverFeatures(context, binding).selectArtistPortrait(target, cover)
                applyLock()
                onDismiss()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ServerFeatureHttpException) {
                if (error.errorCode == "artist_portrait_locked") applyLock() else saveFailed = true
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
                if (locked) {
                    Text(stringResource(R.string.artist_portrait_locked))
                    return@Column
                }
                Text(stringResource(R.string.artist_portrait_shared_description))
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(choices?.items.orEmpty(), key = { it.sha256 }) { cover ->
                        val current = selected?.sha256 == cover.sha256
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
            }
        },
        confirmButton = {
            if (!locked) TextButton(
                onClick = { selected?.let(::save) },
                enabled = selected != null && !saving && !loading,
                modifier = Modifier.testTag("artist-portrait-save"),
            ) { Text(stringResource(R.string.artist_portrait_confirm)) }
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
