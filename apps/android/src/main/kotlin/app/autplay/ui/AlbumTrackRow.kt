package app.autplay.ui

import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.autplay.AlbumPlaybackActions
import app.autplay.R
import app.autplay.application.server.AlbumPosition
import app.autplay.ui.downloads.InlineTrackDownload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

internal class AlbumRowActions(
    val title: String,
    val cover: Painter?,
    val playback: AlbumPlaybackActions?,
    val scope: CoroutineScope,
    val preference: ((String) -> Flow<String?>)?,
    val onDevice: Set<String>,
    val canDownload: Boolean,
    val playTrack: (String) -> Unit,
    val like: (String) -> Unit,
    val download: (String) -> Unit,
    val add: (String) -> Unit,
)

@Composable
internal fun AlbumTrackRow(
    number: String, title: String, artist: String?, albumArtist: String?, durationMs: Long?,
    play: (() -> Unit)?, tag: String, actions: AlbumRowActions, ref: String?, current: Boolean,
    resolve: AlbumPosition? = null, status: String? = null,
) {
    var pending by remember(ref, resolve, actions.scope) { mutableStateOf(false) }
    var failed by remember(ref, resolve, actions.scope) { mutableStateOf(false) }
    fun withRef(action: (String) -> Unit) {
        if (ref != null) return action(ref)
        val playback = actions.playback ?: return
        if (resolve == null || pending) return
        pending = true
        failed = false
        // Keep the requested action alive across row recycling, scoped to this edition and account.
        actions.scope.launch {
            try {
                val id = playback.resolve(resolve)
                if (id == null) failed = true else action(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                pending = false
            }
        }
    }

    val credit = artist?.takeIf { it.isNotBlank() } ?: albumArtist?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.library_unknown_artist)
    CollectionTrackRow(number, title, credit, durationMs, play, tag, actions.title, actions.cover, current = current,
        status = when {
            pending -> stringResource(R.string.download_finding_track_audio)
            failed -> stringResource(R.string.search_vault_playback_unavailable)
            else -> status
        }) {
        if (ref != null || resolve != null) {
            IconButton(onClick = { withRef(actions.add) }, enabled = !pending, modifier = Modifier.testTag("$tag-add")) {
                Icon(painterResource(R.drawable.ic_autplay_add), stringResource(R.string.catalogue_add_to_playlist))
            }
            if (ref != null) InlineTrackDownload(ref, ref in actions.onDevice, available = actions.canDownload) {
                actions.download(ref)
            } else AutPlayIconButton(AutPlayIcon.Download, R.string.action_download,
                onClick = { withRef(actions.download) }, enabled = actions.canDownload && !pending)
            val preference = actions.preference
            val liked = if (ref == null || preference == null) false else key(preference, ref) {
                remember { preference(ref) }.collectAsStateWithLifecycle(initialValue = null).value == "LIKED"
            }
            AutPlayIconButton(if (liked) AutPlayIcon.FavoriteFilled else AutPlayIcon.Favorite,
                if (liked) R.string.action_liked else R.string.action_like,
                onClick = { withRef(actions.like) }, enabled = !pending,
                modifier = Modifier.testTag("$tag-like").semantics { selected = liked })
        }
    }
}
