package app.autplay.playback.presentation

import app.autplay.playback.PlaybackCommand
import app.autplay.domain.LocalId
import app.autplay.application.artist.musicDisplayCredit
import app.autplay.application.artist.musicDisplayTitle

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.playback.ActiveQueueContextRepository
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.playback.AutPlayPlaybackService
import app.autplay.playback.PlaybackRuntimeState
import app.autplay.playback.isMissingPlaybackAudio
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.playback.isResolvedPlaybackSource
import app.autplay.playback.isTransientPlaybackFailure
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Activity-scoped MediaController owner. Compose sees [state] and intent methods only.
 * A single 400ms loop serves all observing mini/full-player surfaces.
 */
@UnstableApi
class PlaybackPresentationAdapter(
    context: Context,
    private val lifecycle: Lifecycle,
    private val queueContextRepository: ActiveQueueContextRepository,
    initialMiniPlayerDismissed: Boolean = false,
    private val onMiniPlayerDismissedChanged: (Boolean) -> Unit = {},
    settingsStore: NonSecretSettingsStore = applicationNonSecretSettingsStore(context.applicationContext),
    private val controllerConnector: (Context, SessionToken, MediaController.Listener) -> ListenableFuture<MediaController> =
        { app, token, listener -> MediaController.Builder(app, token).setListener(listener).buildAsync() },
) : DefaultLifecycleObserver, AutoCloseable {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val dismissalCheckpoint = MiniPlayerDismissalCheckpoint(settingsStore, initialMiniPlayerDismissed)
    private var dismissalRestored = false
    private val _state = MutableStateFlow(PlaybackPresentationState(miniPlayerDismissed = initialMiniPlayerDismissed))
    val state: StateFlow<PlaybackPresentationState> = _state.asStateFlow()

    private val owner = app.autplay.playback.ServicePlaybackSessionOwner(appContext)
    private var controller: MediaController? = null
    private var foreground = false
    private var connectionFuture: ListenableFuture<MediaController>? = null
    private var bindTimeout: Job? = null
    private var reconnectJob: Job? = null
    private var retryIndex = 0
    private var closed = false
    private val observingSurfaces = mutableSetOf<String>()
    private var ticker: Job? = null
    private var gesture: TimelineSeekGesture.State = TimelineSeekGesture.Idle
    // A second touch may turn into scrolling or be cancelled while the first seek is in flight.
    private class SeekRefresh(val committed: PlaybackPresentationState, val timeout: Job)
    private var seekRefresh: SeekRefresh? = null

    private val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (shouldRestoreDismissedMiniPlayer(playWhenReady, reason)) setMiniPlayerDismissed(false)
        }
        override fun onEvents(player: Player, events: Player.Events) {
            publishFromController(positionChanged = events.contains(Player.EVENT_POSITION_DISCONTINUITY))
            if (!foreground && !canKeepControllerInBackground()) releaseController()
        }
    }

    private val controllerListener = object : MediaController.Listener {
        override fun onDisconnected(disconnected: MediaController) {
            if (controller !== disconnected) return
            releaseController()
            connect()
        }
    }

    init {
        scope.launch {
            val dismissed = dismissalCheckpoint.restore()
            _state.value = _state.value.copy(miniPlayerDismissed = dismissed)
            onMiniPlayerDismissedChanged(dismissed)
            dismissalRestored = true
            connect()
            publishFromController()
        }
        lifecycle.addObserver(this)
        scope.launch {
            PlaybackRuntimeState.state.map {
                Triple(it.queueEntryId to it.localUserTrackRefId, it.repeatMode, it.unavailableReason)
            }
                .distinctUntilChanged().collect {
                    publishFromController()
                    resumeVisibleRetry()
                }
        }
        scope.launch {
            queueContextRepository.context.collect {
                publishFromController()
                resumeVisibleRetry()
            }
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        foreground = true
        connect()
        publishFromController()
    }

    override fun onStop(owner: LifecycleOwner) {
        foreground = false
        cancelSeekRefresh()
        gesture = TimelineSeekGesture.Idle
        updateTicker()
        if (canKeepControllerInBackground()) publishFromController() else releaseController()
    }

    override fun onDestroy(owner: LifecycleOwner) = close()

    /** Call from each visible player surface with a stable local surface id. */
    fun setSurfaceObserving(surfaceId: String, observing: Boolean) {
        if (observing) observingSurfaces += surfaceId else observingSurfaces -= surfaceId
        if (observing) resumeVisibleRetry()
        updateTicker()
    }

    private fun cancelSeekRefresh() {
        seekRefresh?.timeout?.cancel()
        seekRefresh = null
    }

    fun beginSeek(displayed: PlaybackPresentationState, targetMs: Long) {
        gesture = TimelineSeekGesture.begin(_state.value, targetMs, displayed)
    }

    fun updateSeek(targetMs: Long) {
        // The rail owns the live preview. Don't read the controller and recompose the app
        // for every motion event; normal controller updates still revalidate this gesture.
        gesture = TimelineSeekGesture.drag(gesture, targetMs)
    }

    /** Only the slider owning a preview can cancel it. Other surfaces may detach during a drag. */
    fun cancelSeek() {
        gesture = TimelineSeekGesture.Idle
        _state.value = _state.value.copy(seekPreviewPositionMs = seekRefresh?.committed?.seekPreviewPositionMs)
    }

    /** Sends one seek only after the authoritative state and gate are rechecked. */
    fun commitSeek() {
        val result = TimelineSeekGesture.commit(gesture, _state.value)
        gesture = result.state
        val commit = result.commit ?: run { publishFromController(); return }
        val current = controller ?: run { publishFromController(); return }
        val sent = PlaybackCommandBoundary.commitSeek(
            port = commandPort(current),
            context = commandContext(current),
            commit = commit,
            seekable = current.isCurrentMediaItemSeekable && !current.isCurrentMediaItemLive,
        )
        if (!sent) return publishFromController()
        // A tick can arrive before the service acknowledges the seek. Allow one full
        // presentation interval, even if a paused player ignores the command.
        cancelSeekRefresh()
        val committed = _state.value.copy(seekPreviewPositionMs = commit.positionMs)
        seekRefresh = SeekRefresh(committed, scope.launch {
            delay(PRESENTATION_TICK_MS)
            seekRefresh = null
            publishFromController()
        })
        _state.value = committed
    }

    fun resumeIfPaused(snapshotId: String) {
        val current = controller ?: return
        val context = commandContext(current) as? ActiveQueueContext.Loaded ?: return
        if (context.snapshotId == snapshotId && PlaybackCommandBoundary.playIfPaused(commandPort(current), context)) {
            publishFromController()
        }
    }

    /** No Wave failure/rejection path can fall through to a local Media3 action. */
    fun togglePlayPause() {
        val current = controller ?: return
        PlaybackCommandBoundary.togglePlayPause(
            commandPort(current),
            commandContext(current),
        )
        publishFromController()
    }

    /** Keep Media3's queue and position; only stop audible playback and hide its compact surface. */
    fun dismissMiniPlayer() {
        val current = controller ?: return
        if (PlaybackCommandBoundary.pauseForDismissal(
                commandPort(current), commandContext(current),
            )) {
            setMiniPlayerDismissed(true)
            publishFromController()
        }
    }

    private fun setMiniPlayerDismissed(dismissed: Boolean) {
        if (_state.value.miniPlayerDismissed == dismissed) return
        _state.value = _state.value.copy(miniPlayerDismissed = dismissed)
        onMiniPlayerDismissedChanged(dismissed)
        // Activity teardown must not cancel a preference write already requested by the user.
        dismissalPersistenceScope.launch { dismissalCheckpoint.persist(dismissed) }
    }

    fun toggleShuffle() {
        val current = controller ?: return
        PlaybackCommandBoundary.toggleShuffle(
            commandPort(current),
            commandContext(current),
        )
        publishFromController()
    }

    // Keep the observed controller on the service timeline during seeks. MediaController.seekTo
    // publishes an optimistic buffering state before the session has completed the command.
    private fun commandPort(current: MediaController) = MediaControllerCommandPort(
        current,
        sendSeek = { entry, position -> scope.launch { owner.dispatch(PlaybackCommand.SeekTo(position, LocalId(entry))) } },
        sendRepeat = { entry -> scope.launch { owner.dispatch(PlaybackCommand.CycleTrackRepeat(LocalId(entry))) } },
    )

    fun cycleRepeatMode() {
        val current = controller ?: return
        PlaybackCommandBoundary.cycleRepeatMode(
            commandPort(current),
            commandContext(current),
        )
        publishFromController()
    }

    private fun connect() {
        if (closed || !foreground || !dismissalRestored || controller != null ||
            connectionFuture != null || reconnectJob != null
        ) return
        val token = SessionToken(appContext, ComponentName(appContext, AutPlayPlaybackService::class.java))
        val future = try {
            controllerConnector(appContext, token, controllerListener)
        } catch (_: IllegalStateException) {
            retryConnection()
            return
        }
        connectionFuture = future
        bindTimeout = scope.launch {
            delay(BIND_TIMEOUT_MS)
            if (connectionFuture !== future || future.isDone) return@launch
            // Detach first. Cancelling the bind can also dispatch its listener.
            connectionFuture = null
            bindTimeout = null
            MediaController.releaseFuture(future)
            retryConnection()
        }
        publishFromController()
        future.addListener(
            {
                if (connectionFuture !== future) return@addListener
                bindTimeout?.cancel()
                bindTimeout = null
                connectionFuture = null
                val resolved = try {
                    future.get()
                } catch (_: java.util.concurrent.ExecutionException) {
                    null
                } catch (_: java.util.concurrent.CancellationException) {
                    null
                }
                if (resolved == null || !resolved.isConnected) {
                    resolved?.release()
                    retryConnection()
                    return@addListener
                }
                retryIndex = 0
                controller = resolved
                resolved.addListener(listener)
                // A play request can arrive from system controls while this Activity is stopped.
                if (resolved.playWhenReady) setMiniPlayerDismissed(false)
                publishFromController()
            },
            ContextCompat.getMainExecutor(appContext),
        )
    }

    private fun visibleQueueNeedsController(): Boolean =
        foreground && observingSurfaces.isNotEmpty() &&
            (PlaybackRuntimeState.state.value.queueEntryId != null ||
                (queueContextRepository.context.value as? ActiveQueueContext.Loaded)?.currentEntryId != null)

    // The queue or the player surface may appear after the initial retries have stopped.
    private fun resumeVisibleRetry() {
        if (retryIndex == RECONNECT_DELAYS_MS.size && controller == null &&
            connectionFuture == null && reconnectJob == null && visibleQueueNeedsController()
        ) retryConnection()
    }

    // A failed bind has no connected controller to deliver onDisconnected.
    private fun retryConnection() {
        publishFromController()
        if (closed || !foreground || reconnectJob != null) return
        val slowRetry = retryIndex == RECONNECT_DELAYS_MS.size
        if (slowRetry && !visibleQueueNeedsController()) return
        val waitMs = if (slowRetry) RECONNECT_DELAYS_MS.last() else RECONNECT_DELAYS_MS[retryIndex++]
        reconnectJob = scope.launch {
            delay(waitMs)
            reconnectJob = null
            if (!slowRetry || visibleQueueNeedsController()) connect()
        }
    }

    private fun publishFromController(positionChanged: Boolean = false) {
        if (!dismissalRestored) return
        val current = controller ?: run {
            publishDisconnected()
            updateTicker()
            return
        }
        if (!current.isConnected) {
            releaseController()
            connect()
            return
        }
        val context = commandContext(current)
        val item = current.currentMediaItem ?: run {
            publishWithoutCurrentItem(context, PlaybackConnectionState.Connected)
            updateTicker()
            return
        }
        val mediaId = item.mediaId
        val previous = _state.value.takeIf { it.mediaId == mediaId }
        val runtime = PlaybackRuntimeState.state.value.takeIf { it.queueEntryId == mediaId }
        val metadata = current.mediaMetadata
        val itemMetadata = item.mediaMetadata
        val duration = current.duration.takeIf { it != androidx.media3.common.C.TIME_UNSET && it >= 0 }
        val live = current.isCurrentMediaItemLive
        val seekable = current.isCurrentMediaItemSeekable && !live && duration != null
        val port = commandPort(current)
        val audioMissing = port.unavailableReason.isMissingPlaybackAudio()
        val gate = PlaybackCommandBoundary.gate(port, context, Player.COMMAND_PLAY_PAUSE)
        val seekEnabled =
            PlaybackCommandBoundary.gate(port, context, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, seekable) is PlaybackControlGate.Allowed
        val next = PlaybackPresentationState(
            miniPlayerDismissed = _state.value.miniPlayerDismissed,
            mediaId = mediaId,
            title = (metadata.title ?: itemMetadata.title)?.toString()?.let(::musicDisplayTitle) ?: previous?.title,
            artist = (metadata.artist ?: itemMetadata.artist)?.toString()?.let(::musicDisplayCredit) ?: previous?.artist,
            localTrackRefId = itemMetadata.extras?.getString("local_user_track_ref_id")
                ?: runtime?.localUserTrackRefId ?: previous?.localTrackRefId,
            positionMs = current.currentPosition.coerceAtLeast(0),
            bufferedPositionMs = current.bufferedPosition.coerceAtLeast(0),
            durationMs = duration,
            isLive = live,
            isSeekable = seekable,
            isPlaying = current.isPlaying,
            playWhenReady = current.playWhenReady,
            audioMissing = audioMissing,
            canContinueWave = audioMissing && current.repeatMode == Player.REPEAT_MODE_OFF &&
                PersonalWaveSession.isPersonalQueue((context as? ActiveQueueContext.Loaded)?.sourceContextId),
            vaultNetworkUnavailable = port.variantLookupFailed ||
                (current.playbackState == Player.STATE_IDLE && runtime?.unavailableReason == "NETWORK_RECOVERY_EXHAUSTED"),
            connection = PlaybackConnectionState.Connected,
            playbackStatus = when (current.playbackState) {
                Player.STATE_BUFFERING -> PlaybackStatus.Buffering
                Player.STATE_READY -> PlaybackStatus.Ready
                Player.STATE_ENDED -> PlaybackStatus.Ended
                else -> PlaybackStatus.Idle
            },
            source = when (itemMetadata.extras?.getString("selected_source") ?: metadata.extras?.getString("selected_source")) {
                "LOCAL_URI" -> PlaybackSourcePresentation.Local
                "MEDIA3_DOWNLOAD" -> PlaybackSourcePresentation.Download
                "VAULT_STREAM" -> PlaybackSourcePresentation.Vault
                else -> PlaybackSourcePresentation.Unknown
            },
            context = context,
            controls = gate,
            vaultRetryEnabled = PlaybackCommandBoundary.canRetryVariant(port, context),
            dismissEnabled = PlaybackCommandGate.evaluateDismissal(context, mediaId,
                current.isCommandAvailable(Player.COMMAND_PLAY_PAUSE)) is PlaybackControlGate.Allowed,
            previousMediaId = adjacentMediaId(current, context, forward = false),
            nextMediaId = adjacentMediaId(current, context, forward = true),
            seekEnabled = seekEnabled,
            shuffleEnabled = PlaybackCommandBoundary.gate(port, context, Player.COMMAND_SET_SHUFFLE_MODE) is PlaybackControlGate.Allowed,
            repeatEnabled = PlaybackCommandBoundary.gate(port, context, Player.COMMAND_SET_REPEAT_MODE) is PlaybackControlGate.Allowed,
            shuffleModeEnabled = current.shuffleModeEnabled,
            repeatOnce = PlaybackRuntimeState.state.value.let { it.queueEntryId == mediaId && it.repeatMode == "ONCE" },
            repeatMode = when (current.repeatMode) {
                Player.REPEAT_MODE_ONE -> RepeatModePresentation.One
                Player.REPEAT_MODE_ALL -> RepeatModePresentation.All
                else -> RepeatModePresentation.Off
            },
        )
        gesture = TimelineSeekGesture.reconcile(gesture, next)
        val pending = pendingSeekPosition(seekRefresh?.committed, next, positionChanged)
        if (pending == null) cancelSeekRefresh()
        _state.value = next.copy(seekPreviewPositionMs = (gesture as? TimelineSeekGesture.Dragging)?.targetMs ?: pending)
        updateTicker()
    }

    private fun adjacentMediaId(
        controller: MediaController,
        context: ActiveQueueContext,
        forward: Boolean,
    ): String? {
        if (!controller.isCommandAvailable(Player.COMMAND_GET_TIMELINE)) return null
        val command = if (forward) Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM else Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
        if (PlaybackCommandGate.evaluate(context, controller.currentMediaItem?.mediaId,
                controller.isCommandAvailable(command)) !is PlaybackControlGate.Allowed) return null
        val index = if (forward) controller.nextMediaItemIndex else controller.previousMediaItemIndex
        if (index !in 0 until controller.mediaItemCount) return null
        return controller.getMediaItemAt(index).mediaId.takeIf(String::isNotBlank)
    }

    private fun updateTicker() {
        val shouldTick = PlaybackPresentationCadence.shouldTick(
            foreground = foreground,
            hasObservingSurface = observingSurfaces.isNotEmpty(),
            isPlaying = controller?.isPlaying == true,
        )
        if (shouldTick && ticker == null) {
            ticker = scope.launch {
                while (true) {
                    delay(PRESENTATION_TICK_MS)
                    publishFromController()
                }
            }
        } else if (!shouldTick) {
            ticker?.cancel()
            ticker = null
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        lifecycle.removeObserver(this)
        ticker?.cancel()
        ticker = null
        foreground = false
        releaseController()
        scope.cancel()
    }

    private fun releaseController() {
        reconnectJob?.cancel()
        reconnectJob = null
        retryIndex = 0
        bindTimeout?.cancel()
        bindTimeout = null
        val future = connectionFuture
        connectionFuture = null
        future?.let { MediaController.releaseFuture(it) }
        val previous = controller
        controller = null
        previous?.removeListener(listener)
        previous?.release()
        publishDisconnected()
        updateTicker()
    }

    // Keep an active session attached through the transient error between Vault retry attempts.
    private fun canKeepControllerInBackground(): Boolean {
        val current = controller ?: return false
        if (!current.playWhenReady) return false
        return when (current.playbackState) {
            Player.STATE_READY, Player.STATE_BUFFERING -> true
            Player.STATE_IDLE -> current.playerError?.let(::isTransientPlaybackFailure) == true &&
                _state.value.source == PlaybackSourcePresentation.Vault &&
                _state.value.dismissEnabled
            else -> false
        }
    }

    private fun publishDisconnected() {
        val connection =
            if (connectionFuture != null) PlaybackConnectionState.Connecting else PlaybackConnectionState.Disconnected
        publishWithoutCurrentItem(queueContextRepository.context.value, connection)
    }

    private fun commandContext(controller: MediaController): ActiveQueueContext {
        val item = controller.currentMediaItem
        return PlaybackCommandGate.reconcileCurrentMedia(
            queueContextRepository.context.value,
            item?.mediaId,
            item?.takeIf { it.isResolvedPlaybackSource() }?.mediaMetadata?.extras
                ?.getString(AutPlayPlaybackService.EXTRA_QUEUE_SNAPSHOT_ID),
        )
    }

    private fun publishWithoutCurrentItem(context: ActiveQueueContext, connection: PlaybackConnectionState) {
        cancelSeekRefresh()
        gesture = TimelineSeekGesture.Idle
        val previous = _state.value
        val confirmed = previous.takeIf {
            it.mediaId != null && when (context) {
                is ActiveQueueContext.Loaded -> context.currentEntryId == it.mediaId
                ActiveQueueContext.Absent -> false
                ActiveQueueContext.Loading, ActiveQueueContext.Unavailable -> PlaybackRuntimeState.state.value.queueEntryId == it.mediaId
            }
        }
        _state.value = (confirmed ?: PlaybackPresentationState(miniPlayerDismissed = previous.miniPlayerDismissed)).copy(
            context = context,
            connection = connection,
            controls = PlaybackCommandGate.evaluate(context, confirmed?.mediaId, commandAvailable = false),
            vaultRetryEnabled = false,
            dismissEnabled = false,
            seekEnabled = false,
            shuffleEnabled = false,
            repeatEnabled = false,
            seekPreviewPositionMs = null,
            previousMediaId = null,
            nextMediaId = null,
        )
    }

    companion object {
        const val PRESENTATION_TICK_MS = PlaybackPresentationCadence.intervalMs
        private const val BIND_TIMEOUT_MS = 8_000L
        private val RECONNECT_DELAYS_MS = longArrayOf(500, 1_000, 2_000, 4_000, 8_000)
        private val dismissalPersistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
}

/** Device checkpoint is loaded before connecting, so a retained paused queue cannot flash on launch. */
internal class MiniPlayerDismissalCheckpoint(
    private val settingsStore: NonSecretSettingsStore,
    private val initialDismissed: Boolean = false,
) {
    suspend fun restore(): Boolean {
        val persisted = settingsStore.settings.first().miniPlayerDismissed
        val dismissed = initialDismissed || persisted
        if (dismissed != persisted) persist(dismissed)
        return dismissed
    }

    suspend fun persist(dismissed: Boolean) {
        settingsStore.mutate { it.copy(miniPlayerDismissed = dismissed) }
    }
}

/** A delayed discontinuity for an earlier seek must not erase the more recent target. */
internal fun pendingSeekPosition(
    previous: PlaybackPresentationState?,
    next: PlaybackPresentationState,
    positionChanged: Boolean,
): Long? {
    val target = previous?.seekPreviewPositionMs ?: return null
    if (!next.canSeek || previous.mediaId != next.mediaId || previous.durationMs != next.durationMs) return null
    if ((previous.context as? ActiveQueueContext.Loaded)?.snapshotId !=
        (next.context as? ActiveQueueContext.Loaded)?.snapshotId) return null
    val distance = kotlin.math.abs(next.positionMs - target)
    if (distance == 0L || (positionChanged && distance <= PlaybackPresentationCadence.intervalMs)) return null
    return target
}

internal fun shouldRestoreDismissedMiniPlayer(playWhenReady: Boolean, reason: Int): Boolean =
    playWhenReady && (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)

/** Pure cadence gate keeps lifecycle policy independently testable. */
object PlaybackPresentationCadence {
    const val intervalMs = 400L
    fun shouldTick(foreground: Boolean, hasObservingSurface: Boolean, isPlaying: Boolean): Boolean =
        foreground && hasObservingSurface && isPlaying
}
