package app.autplay.voice

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.artist.ArtistExclusions
import app.autplay.application.artist.ExclusionArtist
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.ui.AutPlayDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** This editor also works when voice input is disabled or no queue exists. */
@Composable
internal fun RecommendationExclusions(settings: NonSecretSettings) {
    val profile = settings.activeServerProfileId
    val owner = Triple(profile, settings.activeUserId, settings.deviceId)
    var open by remember(owner) { mutableStateOf(false) }
    val title = stringResource(R.string.voice_manage)
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().testTag("recommendation-exclusions")) {
        Text(title)
    }
    if (!open) return
    val context = LocalContext.current.applicationContext
    val editor = remember { ArtistExclusions(AutPlayRuntime.database(context)) }
    val scope = rememberCoroutineScope()
    var artists by remember { mutableStateOf<List<ExclusionArtist>?>(null) }
    var writing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(editor, owner) {
        try {
            editor.changes(profile?.value).collect { artists = editor.excluded(profile?.value) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    AutPlayDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.voice_close)) } },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                if (failed || artists.isNullOrEmpty() || writing) item {
                    Text(stringResource(when {
                        failed -> R.string.voice_list_error
                        artists == null || writing -> R.string.voice_list_progress
                        else -> R.string.voice_list_empty
                    }), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                items(artists.orEmpty(), key = { it.id }) { artist ->
                    TextButton(enabled = !writing && !failed, onClick = {
                        if (writing) return@TextButton
                        writing = true
                        scope.launch {
                            try {
                                val current = applicationNonSecretSettingsStore(context).settings.first()
                                check(!current.accountSignedOut &&
                                    Triple(current.activeServerProfileId, current.activeUserId, current.deviceId) == owner)
                                editor.saveAndSchedule(context, profile?.value, artist, false) { open }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                failed = true
                            } finally {
                                writing = false
                            }
                        }
                    }) { Text(stringResource(R.string.voice_return_artist, artist.name)) }
                }
            }
        },
    )
}
