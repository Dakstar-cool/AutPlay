package app.autplay

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.recommendation.SharedWave
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.social.FriendSummary
import app.autplay.application.sync.ClientEventBinding
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.PlaybackSessionOwner
import app.autplay.ui.AutPlayDialog
import app.autplay.ui.UiDestination
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

internal enum class SharedWavePlayback { Started, Empty, Blocked }

internal class SharedWaveControls(
    private val scope: CoroutineScope,
    private val server: suspend () -> ServerFeatureRepository,
    private val start: suspend (String) -> SharedWavePlayback,
) {
    private var shares by mutableStateOf<List<SharedWave>>(emptyList())
    var friend by mutableStateOf<FriendSummary?>(null)
        private set
    var link by mutableStateOf<String?>(null)
        private set
    var ownerName by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<Int?>(null)
        private set
    var busy by mutableStateOf(false)
        private set

    fun refresh() = launch(showError = false) { shares = server().sharedWaves() }

    fun wave(friendId: String, owner: Boolean): SharedWave? =
        shares.firstOrNull { it.friendAccountId == friendId && it.owner == owner }

    fun friendLabel(friendId: String): Int = when {
        wave(friendId, owner = true)?.active == false -> R.string.shared_wave_request_received
        wave(friendId, owner = false)?.active == true -> R.string.shared_wave_listen_friend
        else -> R.string.shared_wave_title
    }

    fun openFriend(value: FriendSummary) {
        if (busy && (friend != null || link != null)) return
        close()
        friend = value
        launch { shares = server().sharedWaves() }
    }

    fun openLink(id: String) {
        close()
        link = id
        launch { ownerName = server().sharedWaveOwner(id) }
    }

    fun close() {
        friend = null
        link = null
        ownerName = null
        error = null
    }

    fun share(friendId: String, send: (String) -> Unit) = launch {
        val api = server()
        val grant = api.issueSharedWave(friendId, request = false)
        remember(grant)
        send(api.sharedWaveUrl(grant.id))
    }

    fun request(friendId: String) = launch {
        remember(server().issueSharedWave(friendId, request = true))
    }

    fun change(current: SharedWave, action: String) = launch {
        val changed = server().changeSharedWave(current.id, action)
        shares = shares.filterNot { it.id == current.id }
        changed?.let(::remember)
    }

    fun play(id: String) = launch {
        when (start(id)) {
            SharedWavePlayback.Started -> close()
            SharedWavePlayback.Empty -> error = R.string.shared_wave_empty
            SharedWavePlayback.Blocked -> error = R.string.shared_wave_playback_blocked
        }
    }

    private fun remember(wave: SharedWave) {
        shares = shares.filterNot { it.friendAccountId == wave.friendAccountId && it.owner == wave.owner } + wave
    }

    private fun launch(showError: Boolean = true, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        if (showError) error = null
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (showError) error = when ((failure as? ServerFeatureHttpException)?.status) {
                    404 -> R.string.shared_wave_unavailable
                    429 -> R.string.shared_wave_rate_limited
                    else -> R.string.shared_wave_try_again
                }
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun rememberMainSharedWave(
    binding: ClientEventBinding?,
    scope: CoroutineScope,
    destination: UiDestination,
    pending: MutableStateFlow<String?>?,
    queue: PersonalWaveQueue,
    repository: CoreProductRepository,
    player: PlaybackSessionOwner,
    currentBinding: () -> ClientEventBinding?,
    playAllowed: () -> Boolean,
): SharedWaveControls? {
    if (binding == null) return null
    val context = LocalContext.current
    val controls = remember(context, binding, scope) {
        SharedWaveControls(
            scope,
            server = { AutPlayRuntime.serverFeatures(context, binding) },
            start = start@{ id ->
                val stillActive = { currentBinding() == binding && playAllowed() }
                if (!stillActive()) return@start SharedWavePlayback.Blocked
                val replacement = repository.ordinaryPlaybackReplacementGuard(binding.serverProfileId.value)
                    ?: return@start SharedWavePlayback.Blocked
                val tracks = AutPlayRuntime.serverFeatures(context, binding).sharedWaveTracks(id)
                val snapshot = queue.startShared(binding, replacement, tracks, stillActive)
                    ?: return@start SharedWavePlayback.Empty
                if (!stillActive()) return@start SharedWavePlayback.Blocked
                player.dispatch(PlaybackCommand.StartQueue(snapshot))
                SharedWavePlayback.Started
            },
        )
    }
    LaunchedEffect(destination, controls) {
        if (destination == UiDestination.Profile) controls.refresh()
    }
    SharedWaveDialogs(controls, pending, playAllowed())
    return controls
}

@Composable
private fun SharedWaveDialogs(
    controls: SharedWaveControls,
    pending: MutableStateFlow<String?>?,
    playAllowed: Boolean,
) {
    if (pending != null) {
        val id by pending.collectAsState()
        LaunchedEffect(id, controls.busy) {
            if (id != null && !controls.busy) {
                val accepted = id ?: return@LaunchedEffect
                controls.openLink(accepted)
                pending.compareAndSet(accepted, null)
            }
        }
    }
    val close: () -> Unit = { if (!controls.busy) controls.close() }
    val context = LocalContext.current
    val chooserTitle = stringResource(R.string.shared_wave_share)
    val send: (String) -> Unit = { url ->
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
        }
        context.startActivity(Intent.createChooser(intent, chooserTitle))
    }
    val friend = controls.friend
    val link = controls.link
    if (friend == null && link == null) return
    AutPlayDialog(
        onDismissRequest = close,
        title = {
            val name = friend?.displayNameHint ?: controls.ownerName
            Text(if (name == null) stringResource(R.string.shared_wave_title) else stringResource(R.string.shared_wave_named, name))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (friend != null) {
                    FriendWaveActions(friend, controls, playAllowed, send)
                } else if (controls.ownerName != null) {
                    Text(stringResource(R.string.shared_wave_available_only))
                }
                if (controls.busy) Text(stringResource(R.string.shared_wave_loading))
                controls.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (link != null && controls.ownerName != null) {
                Button(onClick = { controls.play(link) }, enabled = !controls.busy && playAllowed) {
                    Text(stringResource(R.string.shared_wave_play))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = close, enabled = !controls.busy) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}

@Composable
private fun FriendWaveActions(
    friend: FriendSummary,
    controls: SharedWaveControls,
    playAllowed: Boolean,
    send: (String) -> Unit,
) {
    val outgoing = controls.wave(friend.accountId, owner = true)
    val incoming = controls.wave(friend.accountId, owner = false)
    val enabled = !controls.busy
    Text(stringResource(R.string.shared_wave_share_explanation))
    if (outgoing?.active == false) {
        Text(stringResource(R.string.shared_wave_request_received))
        Button(onClick = { controls.change(outgoing, "approve") }, enabled = enabled) {
            Text(stringResource(R.string.shared_wave_approve))
        }
        TextButton(onClick = { controls.change(outgoing, "decline") }, enabled = enabled) {
            Text(stringResource(R.string.social_decline))
        }
    } else {
        OutlinedButton(onClick = { controls.share(friend.accountId, send) }, enabled = enabled) {
            Text(stringResource(R.string.shared_wave_share))
        }
        if (outgoing != null) {
            WaveExpires(outgoing)
            TextButton(onClick = { controls.change(outgoing, "revoke") }, enabled = enabled) {
                Text(stringResource(R.string.shared_wave_revoke))
            }
        }
    }
    when (incoming?.active) {
        true -> {
            WaveExpires(incoming)
            Button(onClick = { controls.play(incoming.id) }, enabled = enabled && playAllowed) {
                Text(stringResource(R.string.shared_wave_play))
            }
        }
        false -> Text(stringResource(R.string.shared_wave_request_sent))
        null -> OutlinedButton(onClick = { controls.request(friend.accountId) }, enabled = enabled) {
            Text(stringResource(R.string.shared_wave_request))
        }
    }
    if (!playAllowed && incoming?.active == true) {
        Text(stringResource(R.string.shared_wave_playback_blocked))
    }
}

@Composable
private fun WaveExpires(wave: SharedWave) {
    val formatter = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, LocalConfiguration.current.locales[0])
    Text(stringResource(R.string.shared_wave_expires, formatter.format(Date.from(wave.expiresAt))))
}
