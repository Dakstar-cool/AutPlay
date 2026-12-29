package app.autplay.application.recommendation

import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.WaveAnswerQueueEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.local.entity.WaveSuitabilityEntity
import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId

internal data class WaveAnswerTarget(val serverRecordingId: String, val theme: String) {
    override fun toString() = "WaveAnswerTarget(<redacted>)"
}

/** Require a server projection. Local recording ids, redirects and names are never substitutes. */
internal fun UserTrackRefEntity.matchesWaveTarget(profile: String, target: WaveAnswerTarget): Boolean =
    serverProfileId == profile && deletedAtMs == null && syncState == "CLEAN" &&
        resolutionStatus == "RESOLVED" && serverUserTrackRefId?.let(::canonicalWaveId) == true &&
        serverRecordingId == target.serverRecordingId && validWaveTarget(target.serverRecordingId, target.theme)

internal fun WaveAnswerMutation.asSuitability(profile: String, ref: String): WaveSuitabilityEntity? =
    choice?.let {
        WaveSuitabilityEntity(profile, ref, theme, it, "s:$recordingId", eventId, answeredAtMs, shownAtMs,
            algorithmVersion, position)
    }

/**
 * Each call ends before the caller starts I/O. current reads the verified M5 binding locally
 * under the existing authority gate. A network response must pass the same checks again.
 */
internal class WaveAnswerQueue(
    private val db: AutPlayDatabase,
    private val current: suspend () -> WaveAnswerBinding?,
) {
    private val dao get() = db.waveAnswerQueueDao()

    private suspend fun owner(key: WaveAnswerBinding): ClientEventBinding? {
        val profile = key.profileId.toString()
        val cursor = db.syncDao().cursor(profile) ?: return null
        val lineage = db.journalDao().lineageById(cursor.journalLineageId) ?: return null
        if (lineage.userId != key.ownerId.toString() || cursor.deviceId != key.deviceId.value ||
            lineage.deviceId != cursor.deviceId || lineage.journalEpoch != cursor.journalEpoch ||
            !canonicalWaveId(cursor.journalEpoch)
        ) return null
        return ClientEventBinding(UserId(lineage.userId), key.deviceId, ServerProfileId(profile), LocalId(cursor.journalEpoch))
    }

    private suspend fun rows(key: WaveAnswerBinding) = dao.listForBinding(
        key.profileId.toString(), key.ownerId.toString(), key.sonaId.toString(), key.bindingId.toString(),
        key.deviceId.value, key.identityEpoch, key.sessionFamilyId,
    )

    private suspend fun find(key: WaveAnswerBinding, target: WaveAnswerTarget) = dao.find(
        key.profileId.toString(), key.ownerId.toString(), key.sonaId.toString(), key.bindingId.toString(),
        key.deviceId.value, key.identityEpoch, key.sessionFamilyId, target.serverRecordingId, target.theme,
    )

    private fun WaveAnswerQueueEntity.matches(key: WaveAnswerBinding) =
        sessionId == key.sessionId && sessionGeneration == key.sessionGeneration

    private fun WaveAnswerQueueEntity.restore(key: WaveAnswerBinding): WaveAnswerSync? =
        if (matches(key)) WaveAnswerSync.restore(key, serverRecordingId, theme, snapshot) else null

    private suspend fun store(
        key: WaveAnswerBinding, target: WaveAnswerTarget, previous: WaveAnswerQueueEntity?, state: WaveAnswerSync,
    ): WaveAnswerQueueEntity {
        val bytes = checkNotNull(state.snapshot(key))
        if (previous != null && previous.matches(key) && bytes.contentEquals(previous.snapshot)) return previous
        val row = WaveAnswerQueueEntity(
            key.profileId.toString(), key.ownerId.toString(), key.sonaId.toString(), key.bindingId.toString(),
            key.deviceId.value, key.identityEpoch, key.sessionFamilyId, target.serverRecordingId, target.theme,
            key.sessionId, key.sessionGeneration, bytes,
        )
        // An exception rolls back both the projection and the outbox, including a multi-row rotation.
        check(if (previous == null) dao.insert(row) != -1L else dao.replace(previous, row)) {
            "WAVE_ANSWER_QUEUE_CHANGED"
        }
        return row
    }

    /** Called by WaveQuestions.save only, while it holds BindingAuthorityWriteGate. */
    internal suspend fun activeForSave(database: AutPlayDatabase): WaveAnswerBinding? {
        check(database === db)
        return if (WaveQuestions.pilot) current() else null
    }

    /** No backfill. Only a fresh explicit decision on this exact audible queue can create an event. */
    internal suspend fun recordInTransaction(
        active: WaveAnswerBinding, before: WavePrompt, after: WavePrompt, eventId: String, now: Long,
    ): Boolean {
        val slot = before.slot
        if (!WaveQuestions.pilot || slot.profile != active.profileId.toString()) return false
        val ref = slot.refId ?: return false
        val entry = slot.entry ?: return false
        val snapshot = db.queueDao().activeSnapshotForEntry(entry) ?: return false
        val client = owner(active) ?: return false
        val wave = PersonalWaveSession.restore(snapshot.sourceContextId, client) ?: return false
        if (wave.id.value != slot.snapshot || wave.genre != slot.theme || snapshot.serverProfileId != slot.profile ||
            snapshot.sourceContextId != wave.queueContext(client)
        ) return false
        val recording = slot.recordingKey?.takeIf { it.startsWith("s:") }?.removePrefix("s:") ?: return false
        val target = WaveAnswerTarget(recording, slot.theme)
        val track = dao.tracks(slot.profile, recording).singleOrNull { it.localUserTrackRefId == ref } ?: return false
        if (!track.matchesWaveTarget(slot.profile, target)) return false
        val previous = find(active, target)
        val state = if (previous == null) {
            // Clearing a legacy, local-only choice must never delete an answer on another device.
            if (after.answer == null) return false
            WaveAnswerSync(active, target.serverRecordingId, target.theme)
        } else {
            checkNotNull(previous.restore(active)) { "WAVE_ANSWER_QUEUE_UNAVAILABLE" }
        }
        val old = state.current(active)
        if (old != null) {
            check(old.asSuitability(slot.profile, ref) == before.answer) { "WAVE_ANSWER_LOCAL_CHANGED" }
        } else if (after.answer == null) return false
        check(state.edit(active, eventId, after.answer?.choice, now, after.answer?.shownAtMs, after.answer?.queuePosition)) {
            "WAVE_ANSWER_RECONCILIATION_REQUIRED"
        }
        store(active, target, previous, state)
        return true
    }

    /**
     * Find the existing event by identity, not by device time. A different personal edit or
     * an unbound legacy row cannot be overwritten by a delayed response.
     */
    private suspend fun projectionRef(
        key: WaveAnswerBinding, target: WaveAnswerTarget, expected: WaveAnswerMutation?,
    ): String? {
        val profile = key.profileId.toString()
        var empty: String? = null
        var matching: String? = null
        for (track in dao.tracks(profile, target.serverRecordingId)) {
            if (!track.matchesWaveTarget(profile, target)) continue
            val ref = track.localUserTrackRefId
            val row = db.libraryDao().waveAnswer(profile, ref, target.theme)
            if (row == null) {
                if (empty == null) empty = ref
            } else if (row.recordingKey == "s:${target.serverRecordingId}") {
                if (matching != null || row != expected?.asSuitability(profile, ref)) return null
                matching = ref
            }
        }
        val ref = (if (expected?.choice == null) empty else matching) ?: return null
        // A removed entry can still have an explicit local choice on its live reference.
        // Never attach a competing projection to another alias of the same recording.
        return ref.takeUnless {
            db.libraryDao().hasOtherWaveAnswer(profile, it, target.theme, "s:${target.serverRecordingId}")
        }
    }

    suspend fun journalEpoch(start: WaveAnswerSession): String? {
        if (!WaveQuestions.pilot || !start.supported) return null
        return BindingAuthorityWriteGate.serialized {
            if (current() != start.binding) return@serialized null
            db.withReadTransaction { owner(start.binding)?.journalEpoch?.value }
        }
    }

    suspend fun targets(start: WaveAnswerSession, pendingOnly: Boolean = false): List<WaveAnswerTarget> {
        if (!WaveQuestions.pilot || !start.supported) return emptyList()
        val key = start.binding
        return BindingAuthorityWriteGate.serialized {
            if (current() != key) return@serialized emptyList()
            db.withReadTransaction {
                if (owner(key) == null) return@withReadTransaction emptyList()
                rows(key).mapNotNull { row ->
                    val state = row.restore(key) ?: return@mapNotNull null
                    if (state.requiresRebind(key) || pendingOnly && !state.hasPending(key)) return@mapNotNull null
                    val target = WaveAnswerTarget(row.serverRecordingId, row.theme)
                    target.takeIf { projectionRef(key, it, state.current(key)) != null }
                }
            }
        }
    }

    private suspend fun <T> update(
        start: WaveAnswerSession, target: WaveAnswerTarget, allowNew: Boolean = false,
        expectedJournalEpoch: String? = null,
        change: (WaveAnswerSync, WaveAnswerSession) -> T,
    ): T? {
        if (!WaveQuestions.pilot || !start.supported || !validWaveTarget(target.serverRecordingId, target.theme)) return null
        val key = start.binding
        return BindingAuthorityWriteGate.serialized {
            val live = current()?.takeIf { it == key } ?: return@serialized null
            db.withWriteTransaction {
                val client = owner(key) ?: return@withWriteTransaction null
                if (expectedJournalEpoch != null && client.journalEpoch?.value != expectedJournalEpoch) {
                    return@withWriteTransaction null
                }
                val previous = find(key, target)
                val state = if (previous == null && allowNew) {
                    WaveAnswerSync(key, target.serverRecordingId, target.theme)
                } else previous?.restore(key) ?: return@withWriteTransaction null
                val old = state.current(key)
                val ref = projectionRef(key, target, old) ?: return@withWriteTransaction null
                val result = change(state, WaveAnswerSession(live, supported = start.supported))
                val profile = key.profileId.toString()
                val answer = state.current(key)?.asSuitability(profile, ref)
                if (old?.asSuitability(profile, ref) != answer) {
                    if (answer != null) db.libraryDao().setWaveSuitability(answer)
                    else db.libraryDao().clearWaveSuitability(profile, ref, target.theme)
                }
                // A rollback conflict can return false and still install a durable rebind block.
                store(key, target, previous, state)
                result
            }
        }
    }

    suspend fun begin(
        start: WaveAnswerSession, target: WaveAnswerTarget, expectedJournalEpoch: String? = null,
    ): WaveAnswerMutation? = update(start, target, expectedJournalEpoch = expectedJournalEpoch) {
        state, live -> state.begin(live)
    }

    suspend fun finish(
        start: WaveAnswerSession, request: WaveAnswerMutation, status: WaveAnswerStatus, raw: String,
        expectedJournalEpoch: String? = null,
    ): Boolean = update(start, WaveAnswerTarget(request.recordingId, request.theme),
        expectedJournalEpoch = expectedJournalEpoch) { state, live ->
        state.finish(start, live, request, status, raw)
    } == true

    /** Register a verified local target first. A reply alone cannot recreate a deleted queue row. */
    suspend fun prepareRead(
        start: WaveAnswerSession, target: WaveAnswerTarget, expectedJournalEpoch: String? = null,
    ): Boolean = update(start, target, allowNew = true, expectedJournalEpoch = expectedJournalEpoch) { state, live ->
        !state.requiresRebind(live.binding)
    } == true

    suspend fun receive(
        start: WaveAnswerSession, target: WaveAnswerTarget, raw: String, expectedJournalEpoch: String? = null,
    ): Boolean = update(start, target, expectedJournalEpoch = expectedJournalEpoch) { state, live ->
        state.receive(start, live, raw)
    } == true

    suspend fun conflict(start: WaveAnswerSession, target: WaveAnswerTarget): WaveAnswerState? =
        update(start, target) { state, live -> state.conflict(live.binding) }

    suspend fun local(start: WaveAnswerSession, target: WaveAnswerTarget): WaveAnswerMutation? =
        update(start, target) { state, live -> state.current(live.binding) }

    suspend fun review(
        start: WaveAnswerSession, expected: WaveAnswerConflict, action: WaveConflictAction,
        raw: String, expectedJournalEpoch: String,
    ): Boolean = update(start, expected.target, expectedJournalEpoch = expectedJournalEpoch) { state, live ->
        state.review(live, expected, action, raw)
    } == true

    /** Use only after M5 verified the exact predecessor. Never infer rotation from a queue row. */
    suspend fun rotate(previous: WaveAnswerBinding, active: WaveAnswerBinding): Boolean =
        rotate(listOf(previous), active)

    suspend fun rotate(parents: List<WaveAnswerBinding>, active: WaveAnswerBinding): Boolean {
        if (!WaveQuestions.pilot || parents.isEmpty()) return false
        val chain = parents + active
        if (!chain.zipWithNext().all { (parent, child) -> parent.isNextSession(child) } ||
            chain.map { it.sessionId }.toSet().size != chain.size
        ) return false
        return BindingAuthorityWriteGate.serialized {
            if (current() != active) return@serialized false
            db.withWriteTransaction {
                if (owner(active) == null) return@withWriteTransaction false
                // Validate every row before writing. A restart may find different confirmed generations.
                val replacements = rows(active).map { row ->
                    val index = chain.indexOfFirst { row.matches(it) }
                    if (index < 0 || row.restore(chain[index]) == null) return@withWriteTransaction false
                    row to index
                }
                for ((original, start) in replacements) {
                    var row = original
                    val target = WaveAnswerTarget(row.serverRecordingId, row.theme)
                    for (i in start until chain.lastIndex) {
                        val next = chain[i + 1]
                        val state = checkNotNull(WaveAnswerSync.restoreAfterConfirmedRotation(
                            chain[i], next, row.serverRecordingId, row.theme, row.snapshot,
                        ))
                        row = store(next, target, row, state)
                    }
                }
                true
            }
        }
    }
}
