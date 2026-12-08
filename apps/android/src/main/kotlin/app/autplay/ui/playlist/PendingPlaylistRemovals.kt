package app.autplay.ui.playlist

import android.os.SystemClock
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Keeps an optimistic removal reversible before writing an irreversible sync tombstone. */
class PendingPlaylistRemovals internal constructor(
    private val scope: CoroutineScope,
    private val commit: suspend (String) -> Unit,
    private val onError: () -> Unit,
) {
    private data class Removal(val playlistId: String, val deadlineMs: Long, val committing: Boolean = false)
    private val removals = mutableStateMapOf<String, Removal>()

    internal fun hiddenEntries(playlistId: String): Set<String> =
        removals.entries.filter { it.value.playlistId == playlistId }.mapTo(mutableSetOf()) { it.key }

    internal fun canUndo(playlistId: String): Boolean =
        removals.values.any { it.playlistId == playlistId && !it.committing }

    internal fun request(playlistId: String, entryId: String) {
        if (entryId in removals) return
        val removal = Removal(playlistId, SystemClock.elapsedRealtime() + UNDO_MS)
        removals[entryId] = removal
        scope.launch {
            delay(UNDO_MS)
            if (removals[entryId] != removal) return@launch
            removals[entryId] = removal.copy(committing = true)
            try {
                commit(entryId)
            } catch (cancelled: CancellationException) {
                removals.remove(entryId)
                throw cancelled
            } catch (_: Exception) {
                removals.remove(entryId)
                onError()
            }
        }
    }

    internal fun undo(playlistId: String) {
        val now = SystemClock.elapsedRealtime()
        removals.entries.filter { (_, removal) ->
            removal.playlistId == playlistId && !removal.committing && removal.deadlineMs > now
        }.maxByOrNull { it.value.deadlineMs }?.let { removals.remove(it.key) }
    }

    internal fun reconcile(playlistId: String, activeEntryIds: Set<String>) {
        removals.entries.filter { (id, removal) -> removal.playlistId == playlistId && id !in activeEntryIds }
            .forEach { removals.remove(it.key) }
    }

    private companion object {
        const val UNDO_MS = 5_000L
    }
}
