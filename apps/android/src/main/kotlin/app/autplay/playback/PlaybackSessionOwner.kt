package app.autplay.playback

import android.content.Context
import android.content.Intent
import androidx.media3.common.util.UnstableApi
import app.autplay.domain.LocalId
import app.autplay.application.wave.WavePlaybackExecutor
import app.autplay.application.wave.WavePreparation
import app.autplay.application.wave.WavePlaybackAnchor
import app.autplay.domain.wave.WaveAvailability
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Application boundary for playback ownership. P08 supplies the Media3 service implementation;
 * callers must not construct players, media sources, or download state directly.
 */
interface PlaybackSessionOwner {
    suspend fun dispatch(command: PlaybackCommand)
}

/** Sends stable-ID commands to the MediaSessionService; the Activity never owns a player. */
@UnstableApi
class ServicePlaybackSessionOwner(context: Context) : PlaybackSessionOwner, WavePlaybackExecutor {
    private val applicationContext = context.applicationContext

    override suspend fun dispatch(command: PlaybackCommand) = dispatchChecked(command, null)

    internal fun dispatchChecked(command: PlaybackCommand, requestId: String?) {
        val intent = Intent(applicationContext, AutPlayPlaybackService::class.java)
            .putExtra(PlaybackCommandAuthorization.EXTRA_PROCESS_TOKEN, PlaybackCommandAuthorization.processToken)
        if (requestId != null) intent.putExtra(PendingPlayback.EXTRA, requestId)
        if (command is PlaybackCommand.StartQueue || command == PlaybackCommand.Pause || command == PlaybackCommand.Stop) {
            intent.putExtra(AutPlayPlaybackService.EXTRA_AUTOPLAY_ORDER, queueAutoplay.orderFor(command))
        }
        when (command) {
            is PlaybackCommand.StartQueue -> intent.setAction(AutPlayPlaybackService.ACTION_START_QUEUE)
                .putExtra(AutPlayPlaybackService.EXTRA_QUEUE_SNAPSHOT_ID, command.queueSnapshotId.value)
                .also { command.queueEntryId?.let { id ->
                    // The persisted snapshot owns the current entry; explicit entry selection is
                    // intentionally deferred until it is applied transactionally by the repository.
                    require(id.value.isNotBlank())
                } }
            is PlaybackCommand.PrepareQueue -> intent
                .setAction(AutPlayPlaybackService.ACTION_PREPARE_QUEUE)
                .putExtra(
                    AutPlayPlaybackService.EXTRA_QUEUE_SNAPSHOT_ID,
                    command.queueSnapshotId.value,
                )
            is PlaybackCommand.RefreshQueue -> intent.setAction(AutPlayPlaybackService.ACTION_REFRESH_QUEUE)
                .putExtra(AutPlayPlaybackService.EXTRA_QUEUE_SNAPSHOT_ID, command.queueSnapshotId.value)
            is PlaybackCommand.SelectQueueEntry -> intent.setAction(AutPlayPlaybackService.ACTION_SELECT_QUEUE_ENTRY)
                .putExtra(AutPlayPlaybackService.EXTRA_QUEUE_SNAPSHOT_ID, command.queueSnapshotId.value)
                .putExtra(AutPlayPlaybackService.EXTRA_TARGET_QUEUE_ENTRY_ID, command.queueEntryId.value)
                .putExtra(AutPlayPlaybackService.EXTRA_EXPECTED_QUEUE_ENTRY_ID, command.expectedCurrent?.value)
            PlaybackCommand.Next -> intent.action = AutPlayPlaybackService.ACTION_NEXT
            is PlaybackCommand.NextIfCurrent -> intent.setAction(AutPlayPlaybackService.ACTION_NEXT_IF_CURRENT)
                .putExtra(AutPlayPlaybackService.EXTRA_EXPECTED_QUEUE_ENTRY_ID, command.expectedQueueEntryId.value)
            PlaybackCommand.Previous -> intent.action = AutPlayPlaybackService.ACTION_PREVIOUS
            PlaybackCommand.ObserveOnline -> intent.action = AutPlayPlaybackService.ACTION_OBSERVE_ONLINE
            PlaybackCommand.TransferOnline -> intent.action = AutPlayPlaybackService.ACTION_TRANSFER_ONLINE
            PlaybackCommand.Resume -> intent.action = AutPlayPlaybackService.ACTION_RESUME
            PlaybackCommand.Pause -> intent.action = AutPlayPlaybackService.ACTION_PAUSE
            PlaybackCommand.Stop -> intent.action = AutPlayPlaybackService.ACTION_STOP
            is PlaybackCommand.SeekTo -> intent.setAction(AutPlayPlaybackService.ACTION_SEEK)
                .putExtra(AutPlayPlaybackService.EXTRA_POSITION_MS, command.positionMs)
                .also { command.expectedEntry?.let { entry ->
                    it.putExtra(AutPlayPlaybackService.EXTRA_EXPECTED_QUEUE_ENTRY_ID, entry.value)
                } }
            is PlaybackCommand.SetShuffleEnabled -> intent.setAction(AutPlayPlaybackService.ACTION_SET_SHUFFLE)
                .putExtra(AutPlayPlaybackService.EXTRA_SHUFFLE_ENABLED, command.enabled)
            is PlaybackCommand.CycleTrackRepeat -> intent.setAction(AutPlayPlaybackService.ACTION_SET_REPEAT)
                .putExtra(AutPlayPlaybackService.EXTRA_EXPECTED_QUEUE_ENTRY_ID, command.entryId.value)
            is PlaybackCommand.SetRepeatMode -> intent.setAction(AutPlayPlaybackService.ACTION_SET_REPEAT)
                .putExtra(AutPlayPlaybackService.EXTRA_REPEAT_MODE, command.mode)
            is PlaybackCommand.ScheduledPlay -> intent.setAction(AutPlayPlaybackService.ACTION_SCHEDULED_PLAY)
                .putExtra(AutPlayPlaybackService.EXTRA_SCHEDULED_AT_MS, command.atMs)
            is PlaybackCommand.SynchronizeWave -> intent.setAction(AutPlayPlaybackService.ACTION_SYNCHRONIZE_WAVE)
                .putExtra(AutPlayPlaybackService.EXTRA_QUEUE_SNAPSHOT_ID, command.anchor.queueSnapshotId)
                .putExtra(AutPlayPlaybackService.EXTRA_EXPECTED_QUEUE_ENTRY_ID, command.anchor.queueEntryId)
                .putExtra(AutPlayPlaybackService.EXTRA_WAVE_SEQUENCE, command.anchor.commandSequence)
                .putExtra(AutPlayPlaybackService.EXTRA_SCHEDULED_AT_MS, command.anchor.startElapsedRealtimeMs)
                .putExtra(AutPlayPlaybackService.EXTRA_WAVE_VALID_UNTIL_MS, command.anchor.validUntilElapsedRealtimeMs)
                .putExtra(AutPlayPlaybackService.EXTRA_WAVE_START_PLAYBACK, command.startPlayback)
            is PlaybackCommand.ScheduleSleepTimer -> intent.setAction(AutPlayPlaybackService.ACTION_SCHEDULE_SLEEP_TIMER)
                .putExtra(AutPlayPlaybackService.EXTRA_SLEEP_TIMER_DURATION_MS, command.durationMs)
            is PlaybackCommand.StopAfterCurrentItem -> intent
                .setAction(AutPlayPlaybackService.ACTION_STOP_AFTER_CURRENT_ITEM)
                .putExtra(AutPlayPlaybackService.EXTRA_EXPECTED_QUEUE_ENTRY_ID, command.expectedQueueEntryId.value)
            PlaybackCommand.CancelSleepTimer -> intent.action = AutPlayPlaybackService.ACTION_CANCEL_SLEEP_TIMER
            is PlaybackCommand.SetSpeed -> intent.setAction(AutPlayPlaybackService.ACTION_SET_SPEED)
                .putExtra(AutPlayPlaybackService.EXTRA_SPEED, command.speed)
            is PlaybackCommand.SetCurrentListenTasteExcluded -> intent
                .setAction(AutPlayPlaybackService.ACTION_SET_CURRENT_LISTEN_TASTE_EXCLUDED)
                .putExtra(AutPlayPlaybackService.EXTRA_EXPECTED_QUEUE_ENTRY_ID, command.expectedQueueEntryId.value)
                .putExtra(AutPlayPlaybackService.EXTRA_EXPECTED_LISTENING_EVENT_ID, command.expectedListeningEventId.value)
                .putExtra(AutPlayPlaybackService.EXTRA_TASTE_EXCLUDED, command.excluded)
            is PlaybackCommand.SetSessionTasteExcluded -> intent
                .setAction(AutPlayPlaybackService.ACTION_SET_SESSION_TASTE_EXCLUDED)
                .putExtra(AutPlayPlaybackService.EXTRA_QUEUE_SNAPSHOT_ID, command.expectedQueueSnapshotId.value)
                .putExtra(AutPlayPlaybackService.EXTRA_TASTE_EXCLUDED, command.excluded)
        }
        if (command !is PlaybackCommand.StartQueue && command !is PlaybackCommand.PrepareQueue) {
            if (requestId == null && (command == PlaybackCommand.Next || command == PlaybackCommand.Previous ||
                command is PlaybackCommand.SelectQueueEntry
            )) {
                val expected = (command as? PlaybackCommand.SelectQueueEntry)?.expectedSelection
                val selection = if (expected == null) PlaybackRuntimeState.selection.incrementAndGet() else {
                    if (!PlaybackRuntimeState.selection.compareAndSet(expected, expected + 1)) return
                    expected + 1
                }
                if (command is PlaybackCommand.SelectQueueEntry) {
                    intent.putExtra(AutPlayPlaybackService.EXTRA_SELECTION, selection)
                }
            }
            applicationContext.startService(intent)
            return
        }
        // Android can run Service.onCreate well before it delivers the start intent.
        // Mark this request before crossing Binder so a cold start has only one restore.
        val snapshot = checkNotNull(intent.getStringExtra(AutPlayPlaybackService.EXTRA_QUEUE_SNAPSHOT_ID))
        PlaybackQueueLaunch.pending.set(snapshot)
        var started = false
        try {
            started = applicationContext.startService(intent) != null
            // A null component means Android accepted no service intent. The caller
            // needs the failure to roll back a queue already committed to Room.
            check(started) { "Playback service unavailable" }
        } finally {
            if (!started) PlaybackQueueLaunch.delivered(snapshot)
        }
    }

    override suspend fun schedulePreparedPlayAtElapsedRealtime(targetElapsedRealtimeMs: Long) =
        dispatch(PlaybackCommand.ScheduledPlay(targetElapsedRealtimeMs))

    override suspend fun synchronizePreparedPlayback(anchor: WavePlaybackAnchor, startPlayback: Boolean) =
        dispatch(PlaybackCommand.SynchronizeWave(anchor, startPlayback))

    override fun isWaveSynchronizationDegraded(): Boolean = PlaybackRuntimeState.state.value.waveSynchronizationDegraded

    override suspend fun seekPreparedTo(positionMs: Long) = dispatch(PlaybackCommand.SeekTo(positionMs))

    override suspend fun restoreQueueAfterRoom(snapshotId: String?) = restoreQueueAfterRoom(snapshotId, resume = false)

    override suspend fun restoreQueueAfterRoom(snapshotId: String?, resume: Boolean) = dispatch(when {
        snapshotId == null -> PlaybackCommand.Stop
        resume -> PlaybackCommand.StartQueue(LocalId(snapshotId))
        else -> PlaybackCommand.PrepareQueue(LocalId(snapshotId))
    })

    override fun hasPlayIntentFor(snapshotId: String): Boolean =
        PlaybackRuntimeState.state.value.let { it.queueSnapshotId == snapshotId && it.playWhenReady && !it.ended }

    override val endedQueues: kotlinx.coroutines.flow.Flow<String>
        get() = PlaybackRuntimeState.state.map { if (it.ended) it.queueSnapshotId else null }
            .distinctUntilChanged().filterNotNull()

    override suspend fun prepareWaveQueue(
        queueSnapshotId: String,
        queueEntryId: String,
    ): WavePreparation {
        val existing = PlaybackRuntimeState.state.value
        if (existing.queueSnapshotId != queueSnapshotId || existing.queueEntryId != queueEntryId || !existing.isPrepared) {
            dispatch(PlaybackCommand.PrepareQueue(LocalId(queueSnapshotId)))
        }
        val state = withTimeoutOrNull(8_000) {
            PlaybackRuntimeState.state
                .filter { value ->
                    value.queueSnapshotId == queueSnapshotId && value.queueEntryId == queueEntryId &&
                        (value.isPrepared || value.unavailableReason != null)
                }
                .first()
        }
        val source = when (state?.source) {
            SelectedAudioSource.LOCAL_URI.name -> WaveAvailability.LOCAL_READABLE
            SelectedAudioSource.MEDIA3_DOWNLOAD.name -> WaveAvailability.DOWNLOADED
            SelectedAudioSource.VAULT_STREAM.name -> WaveAvailability.VAULT_STREAMABLE
            else -> WaveAvailability.UNAVAILABLE
        }
        return WavePreparation(
            ready = state?.isPrepared == true && state.unavailableReason == null,
            source = source,
            bufferedMs = state?.bufferedMs ?: 0,
        )
    }

    override suspend fun pause() = dispatch(PlaybackCommand.Pause)
}

internal object PlaybackQueueLaunch {
    val pending = java.util.concurrent.atomic.AtomicReference<String?>()

    fun delivered(snapshot: String?) {
        // Intent extras may be deserialized into a different String instance.
        val current = pending.get() ?: return
        if (current == snapshot) pending.compareAndSet(current, null)
    }
}

/** Process-local capability prevents other apps from invoking the exported session service actions. */
internal object PlaybackCommandAuthorization {
    const val EXTRA_PROCESS_TOKEN = "app.autplay.playback.PROCESS_COMMAND_TOKEN"
    val processToken: String = UUID.randomUUID().toString()
}

data class PlaybackUiState(
    val queueSnapshotId: String? = null,
    val queueEntryId: String? = null,
    val localUserTrackRefId: String? = null,
    val title: String? = null,
    val source: String? = null,
    val unavailableReason: String? = null,
    val positionMs: Long = 0,
    val isPlaying: Boolean = false,
    val isPrepared: Boolean = false,
    val waveSynchronizationDegraded: Boolean = false,
    val bufferedMs: Long = 0,
    val shuffleEnabled: Boolean = false,
    val repeatMode: String = "OFF",
    /** Process-local monotonic deadline; null means no sleep timer is active. */
    val sleepTimerDeadlineElapsedRealtimeMs: Long? = null,
    /** Queue entry armed to pause exactly at its end; null means this mode is inactive. */
    val stopAfterQueueEntryId: String? = null,
    val listeningEventId: String? = null,
    val listenExcludedFromTaste: Boolean = false,
    val sessionExcludedFromTaste: Boolean = false,
    val tasteExclusionError: String? = null,
    val playWhenReady: Boolean = false,
    val ended: Boolean = false,
    val reflectedEntries: List<String> = emptyList(),
)

/** Process-local projection for Compose; Media3/Room remain the execution and persistence owners. */
object PlaybackRuntimeState {
    /** A manual selection wins over pending wave requests even within the same queue. */
    internal val selection = java.util.concurrent.atomic.AtomicLong()
    private val mutable = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = mutable.asStateFlow()
    internal fun publish(value: PlaybackUiState) { mutable.value = value }
    internal val online = MutableStateFlow(OnlinePlaybackUi())
}

/** Commands describe user intent using durable local identities, never paths or media URLs. */
sealed interface PlaybackCommand {
    data object ObserveOnline : PlaybackCommand
    data object TransferOnline : PlaybackCommand
    data class StartQueue(
        val queueSnapshotId: LocalId,
        val queueEntryId: LocalId? = null,
        internal val autoplayOrder: Long? = null,
    ) : PlaybackCommand

    data class PrepareQueue(val queueSnapshotId: LocalId) : PlaybackCommand

    data class RefreshQueue(val queueSnapshotId: LocalId) : PlaybackCommand

    data class SelectQueueEntry(
        val queueSnapshotId: LocalId,
        val queueEntryId: LocalId,
        val expectedCurrent: LocalId? = null,
        val expectedSelection: Long? = null,
    ) : PlaybackCommand

    data object Next : PlaybackCommand

    /** Skip feedback must never advance an item that replaced the one the user rated. */
    data class NextIfCurrent(val expectedQueueEntryId: LocalId) : PlaybackCommand

    data object Previous : PlaybackCommand


    data object Resume : PlaybackCommand

    data object Pause : PlaybackCommand

    data object Stop : PlaybackCommand

    data class SeekTo(val positionMs: Long, val expectedEntry: LocalId? = null) : PlaybackCommand {
        init {
            require(positionMs >= 0) { "Playback position must not be negative." }
        }
    }

    data class SetShuffleEnabled(val enabled: Boolean) : PlaybackCommand

    data class CycleTrackRepeat(val entryId: LocalId) : PlaybackCommand

    data class SetRepeatMode(val mode: String) : PlaybackCommand {
        init { require(mode in setOf("OFF", "ONE", "ALL", "ONCE")) }
    }

    /** Wave-only execution action; caller must cancel it when room authority is lost. */
    data class ScheduledPlay(val atMs: Long) : PlaybackCommand

    data class SynchronizeWave(val anchor: WavePlaybackAnchor, val startPlayback: Boolean) : PlaybackCommand

    /** Stops active playback at the monotonic deadline without altering the persisted queue. */
    data class ScheduleSleepTimer(val durationMs: Long) : PlaybackCommand {
        init { require(durationMs in SleepTimerPolicy.MIN_DURATION_MS..SleepTimerPolicy.MAX_DURATION_MS) }
    }

    /** Pauses before Media3 advances beyond the expected current queue entry. */
    data class StopAfterCurrentItem(val expectedQueueEntryId: LocalId) : PlaybackCommand

    data object CancelSleepTimer : PlaybackCommand

    data class SetSpeed(val speed: Float) : PlaybackCommand { init { require(speed in .98f..1.02f || speed == 1f) } }

    data class SetCurrentListenTasteExcluded(
        val expectedQueueEntryId: LocalId,
        val expectedListeningEventId: LocalId,
        val excluded: Boolean,
    ) : PlaybackCommand

    data class SetSessionTasteExcluded(
        val expectedQueueSnapshotId: LocalId,
        val excluded: Boolean,
    ) : PlaybackCommand
}

/**
 * Pure fail-closed policy for the process-local sleep timer. Wave queues are controlled by room
 * authority, so a device-local timer must never interfere with their synchronized playback.
 */
internal object SleepTimerPolicy {
    const val MIN_DURATION_MS = 60_000L
    const val MAX_DURATION_MS = 12 * 60 * 60 * 1_000L
    const val MAX_WAIT_SLICE_MS = 30_000L
    private val ordinaryQueueTypes = setOf("USER", "SEARCH", "LIBRARY", "PLAYLIST")

    fun allows(queueType: String?): Boolean = queueType in ordinaryQueueTypes

    fun stopAfterCurrentItemDecision(
        queueType: String?,
        expectedQueueEntryId: String?,
        currentQueueEntryId: String?,
    ): StopAfterCurrentItemDecision = when {
        !allows(queueType) -> StopAfterCurrentItemDecision.CLEAR_UNSUPPORTED_QUEUE
        expectedQueueEntryId.isNullOrBlank() || expectedQueueEntryId != currentQueueEntryId ->
            StopAfterCurrentItemDecision.REJECT_STALE
        else -> StopAfterCurrentItemDecision.ARM
    }

    fun deadline(nowElapsedRealtimeMs: Long, durationMs: Long): Long {
        require(nowElapsedRealtimeMs >= 0)
        require(durationMs in MIN_DURATION_MS..MAX_DURATION_MS)
        return nowElapsedRealtimeMs + durationMs
    }

    fun nextDelay(deadlineElapsedRealtimeMs: Long, nowElapsedRealtimeMs: Long): Long =
        (deadlineElapsedRealtimeMs - nowElapsedRealtimeMs).coerceIn(0L, MAX_WAIT_SLICE_MS)
}

internal enum class StopAfterCurrentItemDecision {
    ARM,
    REJECT_STALE,
    CLEAR_UNSUPPORTED_QUEUE,
}
