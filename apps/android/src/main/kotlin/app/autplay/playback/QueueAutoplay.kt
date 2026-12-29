package app.autplay.playback

import app.autplay.application.playback.QueueSelectionCommit
import app.autplay.domain.LocalId
import java.util.concurrent.atomic.AtomicLong

/**
 * Keep the order of the user's commands across Room, Binder and service initialization.
 * A pause revokes earlier play requests only. It never invalidates the queue being restored.
 */
internal class QueueAutoplay {
    private val sequence = AtomicLong()
    @Volatile var lastPause = 0L
        private set

    fun issue(): Long = sequence.incrementAndGet()

    fun orderFor(command: PlaybackCommand): Long =
        (command as? PlaybackCommand.StartQueue)?.autoplayOrder ?: issue()

    fun pendingSelection(): (LocalId) -> PlaybackCommand {
        val requested = issue()
        return { snapshot -> commandFor(snapshot, requested) }
    }

    fun commandFor(snapshot: LocalId, requested: Long): PlaybackCommand =
        if (requested <= lastPause) PlaybackCommand.PrepareQueue(snapshot)
        else PlaybackCommand.StartQueue(snapshot, autoplayOrder = requested)

    suspend fun activateSelected(
        commit: QueueSelectionCommit, snapshot: LocalId, requested: Long, stillSelected: () -> Boolean,
        activate: suspend () -> Unit,
    ): PlaybackCommand? {
        if (!commit.activate(snapshot, stillSelected, activate)) return null
        return commandFor(snapshot, requested)
    }

    fun afterRestore(requested: Long, current: Boolean, online: OnlinePlaybackDevice) {
        if (current && requested > lastPause) online.start()
    }

    // Both accepted pause paths run on the player looper.
    fun pause(online: OnlinePlaybackDevice, order: Long = issue()) {
        lastPause = maxOf(lastPause, order)
        online.cancelStart()
    }
}

internal val queueAutoplay = QueueAutoplay()
