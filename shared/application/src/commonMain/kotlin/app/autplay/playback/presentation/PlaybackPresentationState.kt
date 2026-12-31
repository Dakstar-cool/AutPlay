package app.autplay.playback.presentation

import app.autplay.application.playback.ActiveQueueContext

/** UI-safe projection with no native player handles or resolved source credentials. */
data class PlaybackPresentationState(
    val mediaId: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val positionMs: Long = 0,
    /** Absolute buffered position; this intentionally differs from legacy bufferedMs. */
    val bufferedPositionMs: Long = 0,
    val durationMs: Long? = null,
    val isLive: Boolean = false,
    val isSeekable: Boolean = false,
    val isPlaying: Boolean = false,
    val connection: PlaybackConnectionState = PlaybackConnectionState.Disconnected,
    val playbackStatus: PlaybackStatus = PlaybackStatus.Idle,
    val source: PlaybackSourcePresentation = PlaybackSourcePresentation.Unknown,
    val context: ActiveQueueContext = ActiveQueueContext.Loading,
    val controls: PlaybackControlGate = PlaybackControlGate.Locked(PlaybackControlLockReason.CONTEXT_LOADING),
    /** Safe pause needs a matching ordinary queue and command, even while its source is unresolved. */
    val dismissEnabled: Boolean = false,
    val seekEnabled: Boolean = false,
    val shuffleEnabled: Boolean = false,
    val repeatEnabled: Boolean = false,
    val shuffleModeEnabled: Boolean = false,
    val repeatMode: RepeatModePresentation = RepeatModePresentation.Off,
    val seekPreviewPositionMs: Long? = null,
    /** Queue-entry identities in the controller's actual shuffle/repeat navigation order. */
    val previousMediaId: String? = null,
    val nextMediaId: String? = null,
    val localTrackRefId: String? = null,
    /** Explicit dismissal survives queue/status refresh until a new user play request. */
    val miniPlayerDismissed: Boolean = false,
    val repeatOnce: Boolean = false,
    /** Media3 still intends to play while it buffers or retries the current item. */
    val playWhenReady: Boolean = false,
    val vaultNetworkUnavailable: Boolean = false,
    val audioMissing: Boolean = false,
    val canContinueWave: Boolean = false,
    /** Play may retry the current Vault lookup while general controls remain locked. */
    val vaultRetryEnabled: Boolean = false,
)

val PlaybackPresentationState.hasPlayIntent: Boolean
    get() = playbackStatus != PlaybackStatus.Ended && (playWhenReady || isPlaying)

val PlaybackPresentationState.canTogglePlayPause: Boolean
    get() = when {
        controls is PlaybackControlGate.Allowed -> true
        hasPlayIntent -> dismissEnabled
        else -> vaultRetryEnabled && controls == PlaybackControlGate.Locked(PlaybackControlLockReason.SOURCE_UNAVAILABLE)
    }

val PlaybackPresentationState.canNavigateQueue: Boolean
    get() = controls is PlaybackControlGate.Allowed ||
        (audioMissing && controls == PlaybackControlGate.Locked(PlaybackControlLockReason.SOURCE_UNAVAILABLE))

val PlaybackPresentationState.canSeek: Boolean
    get() = seekEnabled && isSeekable && durationMs != null && !isLive

enum class PlaybackConnectionState { Disconnected, Connecting, Connected }
enum class PlaybackStatus { Idle, Buffering, Ready, Ended }
enum class RepeatModePresentation { Off, One, All }
enum class PlaybackSourcePresentation { Local, Download, Vault, Unknown }

sealed interface PlaybackControlGate {
    data object Allowed : PlaybackControlGate
    data class Locked(val reason: PlaybackControlLockReason) : PlaybackControlGate
}

enum class PlaybackControlLockReason {
    CONTEXT_LOADING,
    CONTEXT_UNAVAILABLE,
    NO_ACTIVE_QUEUE,
    WAVE_QUEUE,
    UNSUPPORTED_QUEUE_TYPE,
    QUEUE_ENTRY_MISSING,
    MEDIA_ITEM_MISSING,
    QUEUE_MEDIA_MISMATCH,
    SOURCE_UNAVAILABLE,
    COMMAND_UNAVAILABLE,
    NOT_SEEKABLE,
}

/** Pure fail-closed policy shared by direct platform playback controls. */
object PlaybackCommandGate {
    private val ordinaryQueueTypes = setOf("USER", "SEARCH", "LIBRARY", "PLAYLIST")

    /** The player can advance inside an ordinary queue before its selection is persisted. */
    fun reconcileCurrentMedia(
        context: ActiveQueueContext,
        mediaId: String?,
        mediaSnapshotId: String?,
    ): ActiveQueueContext {
        val queue = context as? ActiveQueueContext.Loaded ?: return context
        if (queue.queueType !in ordinaryQueueTypes || queue.currentEntryId == null ||
            mediaSnapshotId != queue.snapshotId || mediaId.isNullOrBlank() || mediaId == queue.currentEntryId
        ) return queue
        return queue.copy(currentEntryId = mediaId)
    }

    fun evaluateDismissal(
        context: ActiveQueueContext,
        mediaId: String?,
        commandAvailable: Boolean,
    ): PlaybackControlGate = evaluate(context, mediaId, commandAvailable, sourceAvailable = true)

    fun evaluate(
        context: ActiveQueueContext,
        mediaId: String?,
        commandAvailable: Boolean,
        sourceAvailable: Boolean = true,
        seekable: Boolean? = null,
    ): PlaybackControlGate {
        val base = when (context) {
            ActiveQueueContext.Loading -> PlaybackControlLockReason.CONTEXT_LOADING
            ActiveQueueContext.Unavailable -> PlaybackControlLockReason.CONTEXT_UNAVAILABLE
            ActiveQueueContext.Absent -> PlaybackControlLockReason.NO_ACTIVE_QUEUE
            is ActiveQueueContext.Loaded -> when {
                context.queueType == "WAVE" -> PlaybackControlLockReason.WAVE_QUEUE
                context.queueType !in ordinaryQueueTypes -> PlaybackControlLockReason.UNSUPPORTED_QUEUE_TYPE
                context.currentEntryId == null -> PlaybackControlLockReason.QUEUE_ENTRY_MISSING
                mediaId == null -> PlaybackControlLockReason.MEDIA_ITEM_MISSING
                context.currentEntryId != mediaId -> PlaybackControlLockReason.QUEUE_MEDIA_MISMATCH
                !sourceAvailable -> PlaybackControlLockReason.SOURCE_UNAVAILABLE
                !commandAvailable -> PlaybackControlLockReason.COMMAND_UNAVAILABLE
                seekable == false -> PlaybackControlLockReason.NOT_SEEKABLE
                else -> null
            }
        }
        return base?.let(PlaybackControlGate::Locked) ?: PlaybackControlGate.Allowed
    }
}
