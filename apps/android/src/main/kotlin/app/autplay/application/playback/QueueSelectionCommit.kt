package app.autplay.application.playback

import app.autplay.data.local.entity.QueueSnapshotEntity
import app.autplay.domain.LocalId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serialize only the short publish step of explicit selections, never the source lookup. */
internal class QueueSelectionCommit(
    private val transaction: suspend (suspend () -> Unit) -> Unit,
    private val active: suspend () -> QueueSnapshotEntity?,
    private val snapshot: suspend (String) -> QueueSnapshotEntity?,
    private val save: suspend (QueueSnapshotEntity) -> Unit,
) {
    private val publishing = Mutex()
    private class Superseded : RuntimeException()

    suspend fun activate(id: LocalId, current: () -> Boolean, write: suspend () -> Unit): Boolean =
        publishing.withLock {
            var previous: String? = null
            try {
                transaction {
                    if (!current()) throw Superseded()
                    previous = active()?.queueSnapshotId
                    write()
                    // Throw inside Room so that deactivation and all new entries roll back together.
                    if (!current()) throw Superseded()
                }
            } catch (_: Superseded) {
                return@withLock false
            }
            if (current()) return@withLock true

            // Selection changed after the final transaction check, before returning to main.
            // Never undo a newer activation or overwrite a checkpoint saved by the old player.
            transaction {
                val stale = active() ?: return@transaction
                if (stale.queueSnapshotId != id.value || stale.activeListeningEventId != null) return@transaction
                val prior = previous?.let { snapshot(it) }
                save(stale.copy(isActive = false, activeSlot = null))
                if (prior != null) save(prior.copy(isActive = true, activeSlot = "ACTIVE"))
            }
            false
        }
}
