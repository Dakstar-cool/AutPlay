package app.autplay.playback

import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.voice.PlayerVolume
import app.autplay.application.voice.VoiceIntent.Transport
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.playback.presentation.PlaybackCommandGate
import app.autplay.playback.presentation.PlaybackControlGate
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal data class VoiceTarget(
    val owner: ClientEventBinding?,
    val queue: ActiveQueueContext,
    val trackId: String?,
    val selection: Long,
    val initialOrder: List<String> = PlaybackRuntimeState.state.value.reflectedEntries,
) {
    fun matches(state: PlaybackUiState): Boolean = selection == PlaybackRuntimeState.selection.get() &&
        when (queue) {
            ActiveQueueContext.Absent -> state.queueSnapshotId == null && state.queueEntryId == null
            is ActiveQueueContext.Loaded -> queue.snapshotId == state.queueSnapshotId &&
                trackId == state.localUserTrackRefId &&
                PlaybackCommandGate.evaluateDismissal(queue, state.queueEntryId, true) is PlaybackControlGate.Allowed
            else -> false
        }
}

/** Only an opaque ID goes through Binder. Revocation is synchronous on the service looper. */
internal class PendingPlayback(val target: VoiceTarget, val command: PlaybackCommand, val valid: () -> Boolean) {
    val id = UUID.randomUUID().toString()
    val delivered = CompletableDeferred<Boolean>()
    private var consumed = false
    fun live() = active === this && valid() && target.matches(PlaybackRuntimeState.state.value)
    fun claim(): Boolean {
        if (consumed || !live()) return false
        consumed = true
        return true
    }

    companion object {
        const val EXTRA = "app.autplay.playback.REQUEST"
        var active: PendingPlayback? = null
            private set

        @UnstableApi
        suspend fun send(owner: ServicePlaybackSessionOwner, request: PendingPlayback): Boolean {
            if (active != null) return false
            active = request
            try {
                if (!request.live()) return false
                owner.dispatchChecked(request.command, request.id)
                return withTimeoutOrNull(4000) {
                    if (!request.delivered.await()) return@withTimeoutOrNull false
                    val queue = request.target.queue as ActiveQueueContext.Loaded
                    PlaybackRuntimeState.state.first { state ->
                        state.queueSnapshotId == queue.snapshotId && when (val c = request.command) {
                            is PlaybackCommand.NextIfCurrent -> request.target.selection == PlaybackRuntimeState.selection.get() &&
                                state.queueEntryId != null && state.queueEntryId != queue.currentEntryId
                            PlaybackCommand.Next, PlaybackCommand.Previous ->
                                state.queueEntryId != null && state.queueEntryId != queue.currentEntryId
                            PlaybackCommand.Resume -> state.queueEntryId == queue.currentEntryId && state.playWhenReady && !state.ended
                            PlaybackCommand.Pause -> state.queueEntryId == queue.currentEntryId && !state.playWhenReady
                            is PlaybackCommand.SetRepeatMode -> state.queueEntryId == queue.currentEntryId && state.repeatMode == c.mode
                            is PlaybackCommand.SetShuffleEnabled -> state.queueEntryId == queue.currentEntryId && state.shuffleEnabled == c.enabled
                            else -> false
                        }
                    }
                    true
                } == true
            } finally {
                active = null
            }
        }
    }
}

internal fun Transport.playbackCommand() = when (this) {
    Transport.Pause -> PlaybackCommand.Pause
    Transport.Resume -> PlaybackCommand.Resume
    Transport.Next -> PlaybackCommand.Next
    Transport.Previous -> PlaybackCommand.Previous
    Transport.RepeatOne -> PlaybackCommand.SetRepeatMode("ONE")
    Transport.RepeatOnce -> PlaybackCommand.SetRepeatMode("ONCE")
    Transport.RepeatOff -> PlaybackCommand.SetRepeatMode("OFF")
    Transport.Shuffle -> PlaybackCommand.SetShuffleEnabled(true)
    Transport.Ordered -> PlaybackCommand.SetShuffleEnabled(false)
}

internal fun PlaybackCommand.available(player: Player, context: ActiveQueueContext): Boolean {
    val action = when (this) {
        PlaybackCommand.Resume, PlaybackCommand.Pause -> Player.COMMAND_PLAY_PAUSE
        PlaybackCommand.Next, is PlaybackCommand.NextIfCurrent -> Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
        PlaybackCommand.Previous -> Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
        is PlaybackCommand.SetRepeatMode -> Player.COMMAND_SET_REPEAT_MODE
        is PlaybackCommand.SetShuffleEnabled -> Player.COMMAND_SET_SHUFFLE_MODE
        else -> return false
    }
    return PlaybackCommandGate.evaluate(context, player.currentMediaItem?.mediaId, player.isCommandAvailable(action),
        sourceAvailable = this == PlaybackCommand.Pause || player.currentMediaItem.isResolvedPlaybackSource()
    ) is PlaybackControlGate.Allowed
}

internal object PlayerGain {
    private val duck = MutableStateFlow<String?>(null)
    private val applied = MutableStateFlow<Pair<String?, PlayerVolume>?>(null)
    private var connected = false

    fun bind(scope: CoroutineScope, store: NonSecretSettingsStore, apply: (Float) -> Unit) {
        connected = true
        scope.launch {
            combine(store.playerControls.distinctUntilChanged(), duck) { controls, id -> id to controls.volume }
                .catch { apply(0f) }
                .collect { (id, volume) ->
                    apply(volume.gain(id != null))
                    applied.value = id to volume
                }
        }
    }

    fun disconnect() {
        connected = false
        applied.value = null
    }

    suspend fun begin(id: String) {
        duck.value = id
        if (connected) check(withTimeoutOrNull(1500) { applied.first { it?.first == id } } != null)
    }

    suspend fun awaitVolume(id: String, volume: PlayerVolume): Boolean =
        !connected || withTimeoutOrNull(1500) { applied.first { it == (id to volume) } } != null

    fun end(id: String) { duck.compareAndSet(id, null) }
}
