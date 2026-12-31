package app.autplay.playback.presentation

import androidx.media3.common.Player
import androidx.media3.session.MediaController
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.playback.PlaybackUnavailableReason
import app.autplay.playback.isResolvedPlaybackSource

/** Narrow command port used to prove that fail-closed policy reaches the Media3 boundary. */
internal interface PlaybackCommandPort {
    val mediaId: String?
    val sourceAvailable: Boolean
    val unavailableReason: String?
    val variantLookupFailed: Boolean
        get() = unavailableReason == PlaybackUnavailableReason.VAULT_NETWORK_UNAVAILABLE.name
    val hasPlayIntent: Boolean
    var shuffleModeEnabled: Boolean
    fun cycleTrackRepeat(entry: String)

    fun isCommandAvailable(command: Int): Boolean
    fun seekTo(positionMs: Long)
    fun play()
    fun pause()
}

/** Media3 adapter kept private to the playback-presentation package. */
internal class MediaControllerCommandPort(
    private val controller: MediaController,
    private val sendSeek: (String, Long) -> Unit,
    private val sendRepeat: (String) -> Unit,
) : PlaybackCommandPort {
    override val mediaId: String?
        get() = controller.currentMediaItem?.mediaId
    override val sourceAvailable: Boolean
        get() = controller.currentMediaItem.isResolvedPlaybackSource()
    override val unavailableReason: String?
        get() = controller.currentMediaItem?.mediaMetadata?.extras?.getString("unavailable_reason")
    override val hasPlayIntent: Boolean
        get() = controller.playWhenReady && controller.playbackState != Player.STATE_ENDED
    override var shuffleModeEnabled: Boolean
        get() = controller.shuffleModeEnabled
        set(value) {
            controller.shuffleModeEnabled = value
        }
    override fun cycleTrackRepeat(entry: String) = sendRepeat(entry)

    override fun isCommandAvailable(command: Int): Boolean = controller.isCommandAvailable(command)

    override fun seekTo(positionMs: Long) {
        mediaId?.let { sendSeek(it, positionMs) }
    }

    override fun play() = controller.play()

    override fun pause() = controller.pause()
}

/**
 * Last in-process boundary before a direct Media3 command.
 *
 * Durable Wave, recovering/unknown, mismatched and unavailable-command contexts all stop here;
 * callers have no failure branch that can fall through to a local controller action.
 */
internal object PlaybackCommandBoundary {
    fun commitSeek(
        port: PlaybackCommandPort,
        context: ActiveQueueContext,
        commit: TimelineSeekGesture.Commit,
        seekable: Boolean,
    ): Boolean {
        val allowed = gate(port, context, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, seekable) is PlaybackControlGate.Allowed
        if (!allowed || port.mediaId != commit.mediaId) return false
        port.seekTo(commit.positionMs)
        return true
    }

    fun togglePlayPause(port: PlaybackCommandPort, context: ActiveQueueContext): Boolean =
        if (port.hasPlayIntent) pauseForDismissal(port, context) else playIfPaused(port, context)

    fun canRetryVariant(port: PlaybackCommandPort, context: ActiveQueueContext): Boolean =
        port.variantLookupFailed && !port.hasPlayIntent &&
            PlaybackCommandGate.evaluate(context, port.mediaId, port.isCommandAvailable(Player.COMMAND_PLAY_PAUSE)) is PlaybackControlGate.Allowed

    fun playIfPaused(port: PlaybackCommandPort, context: ActiveQueueContext): Boolean {
        if (port.hasPlayIntent) return false
        if (!isAllowed(port, context, Player.COMMAND_PLAY_PAUSE) && !canRetryVariant(port, context)) return false
        port.play()
        return true
    }

    /** Pause unconditionally, including while buffering; never toggle a dismissed player on. */
    fun pauseForDismissal(port: PlaybackCommandPort, context: ActiveQueueContext): Boolean {
        if (PlaybackCommandGate.evaluateDismissal(context, port.mediaId,
                port.isCommandAvailable(Player.COMMAND_PLAY_PAUSE)) !is PlaybackControlGate.Allowed) return false
        port.pause()
        return true
    }

    fun toggleShuffle(port: PlaybackCommandPort, context: ActiveQueueContext): Boolean {
        if (!isAllowed(port, context, Player.COMMAND_SET_SHUFFLE_MODE)) return false
        port.shuffleModeEnabled = !port.shuffleModeEnabled
        return true
    }

    fun cycleRepeatMode(port: PlaybackCommandPort, context: ActiveQueueContext): Boolean {
        if (!isAllowed(port, context, Player.COMMAND_SET_REPEAT_MODE)) return false
        port.cycleTrackRepeat(port.mediaId ?: return false)
        return true
    }

    internal fun gate(
        port: PlaybackCommandPort,
        context: ActiveQueueContext,
        command: Int,
        seekable: Boolean? = null,
    ): PlaybackControlGate = PlaybackCommandGate.evaluate(
        context = context,
        mediaId = port.mediaId,
        commandAvailable = port.isCommandAvailable(command),
        sourceAvailable = port.sourceAvailable,
        seekable = seekable,
    )

    private fun isAllowed(port: PlaybackCommandPort, context: ActiveQueueContext, command: Int): Boolean =
        gate(port, context, command) is PlaybackControlGate.Allowed
}
