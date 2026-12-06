package app.autplay.application.sync

import androidx.room3.withWriteTransaction
import app.autplay.application.server.RemoteHistoryEntry
import app.autplay.application.server.RemoteHistoryPage
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.OfflineJournalEventEntity
import app.autplay.data.security.BindingAuthorityWriteGate
import java.time.Instant
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Resolves a rejected journal entry once the owner's server history proves it is already saved. */
internal class ListeningSyncRecovery(
    private val database: AutPlayDatabase,
    private val historyPage: suspend (Int, String?) -> RemoteHistoryPage,
    private val checkBinding: suspend () -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun reconcile(binding: ClientEventBinding) {
        checkBinding()
        val profile = binding.serverProfileId.value
        val bound = database.syncDao().cursor(profile) ?: return
        val journal = database.journalDao()
        val candidates = journal.rejectedListeningEvents(bound.journalLineageId, profile)
            .filter { it.userId == binding.userId.value && it.deviceId == binding.deviceId.value }
            .mapNotNull { event -> listeningFact(event)?.let { event.eventId to it } }
            .toMap().toMutableMap()
        if (candidates.isEmpty()) return

        val oldest = candidates.values.minOf { it.startedAt }
        val confirmed = mutableListOf<String>()
        val visitedCursors = mutableSetOf<String>()
        val checked = withTimeoutOrNull(45_000L) {
            var cursor: String? = null
            do {
                val page = historyPage(100, cursor)
                for (entry in page.items) {
                    if (candidates[entry.listeningEventId]?.matches(entry) == true) {
                        candidates.remove(entry.listeningEventId)
                        confirmed.add(entry.listeningEventId)
                    }
                }
                cursor = page.nextCursor
                if (cursor != null) check(visitedCursors.add(cursor)) { "SERVER_HISTORY_CURSOR_REPEATED" }
            } while (cursor != null && page.items.isNotEmpty() &&
                page.items.last().startedAt >= oldest && candidates.isNotEmpty())
            true
        }
        check(checked == true) { "SERVER_HISTORY_CHECK_TIMEOUT" }
        if (confirmed.isEmpty()) return

        BindingAuthorityWriteGate.serialized {
            checkBinding()
            database.withWriteTransaction {
                val current = database.syncDao().cursor(profile)
                check(current != null && current.journalLineageId == bound.journalLineageId &&
                    current.deviceId == binding.deviceId.value && current.journalEpoch == bound.journalEpoch &&
                    (binding.journalEpoch == null || current.journalEpoch == binding.journalEpoch.value)
                ) { "SERVER_PROFILE_LINEAGE_MISMATCH" }
                val ackedAt = nowMs()
                for (batch in confirmed.chunked(100)) {
                    journal.acknowledgeSavedListeningEvents(bound.journalLineageId, profile, batch, ackedAt)
                }
            }
        }
    }

    private fun listeningFact(event: OfflineJournalEventEntity): ListeningFact? {
        val payload = runCatching { Json.parseToJsonElement(event.payloadJson) }.getOrNull() as? JsonObject ?: return null
        val started = payload.number("started_at_ms") ?: return null
        val played = payload.number("played_ms") ?: return null
        val ref = payload.text("server_user_track_ref_id")
        val recording = payload.text("recording_id")
        if (ref == null && recording == null) return null
        return ListeningFact(Instant.ofEpochMilli(started), played, ref, recording)
    }

    private fun JsonObject.number(name: String): Long? =
        (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

    private fun JsonObject.text(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private data class ListeningFact(
        val startedAt: Instant,
        val playedMs: Long,
        val userTrackRefId: String?,
        val recordingId: String?,
    ) {
        fun matches(entry: RemoteHistoryEntry): Boolean =
            entry.startedAt == startedAt && entry.playedMs == playedMs &&
                (entry.userTrackRefId == userTrackRefId || (recordingId != null && entry.recordingId == recordingId))
    }
}
