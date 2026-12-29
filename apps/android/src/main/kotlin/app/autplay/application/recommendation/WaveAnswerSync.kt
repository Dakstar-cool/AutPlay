package app.autplay.application.recommendation

import app.autplay.application.selfpairing.SelfPairingJson
import app.autplay.application.selfpairing.SelfPairingProof
import app.autplay.data.local.entity.WaveFit
import app.autplay.domain.DeviceId
import java.util.UUID
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val ANSWER_ALGORITHM = "playlist-indirect-v1"

internal fun canonicalWaveId(value: String): Boolean = value.length == 36 &&
    value != "00000000-0000-0000-0000-000000000000" &&
    runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

internal fun validWaveTarget(recordingId: String, theme: String) =
    canonicalWaveId(recordingId) && (theme in MueWheel.axes || theme in MueWheel.branches)

/** Local authority snapshot. M5 can rotate the session without changing the binding commit. */
internal data class WaveAnswerBinding(
    val profileId: UUID, val ownerId: UUID, val sonaId: UUID, val bindingId: UUID,
    val deviceId: DeviceId, val identityEpoch: Long, val sessionId: String, val sessionGeneration: Long,
    val sessionFamilyId: String,
) {
    init {
        require(identityEpoch >= 1 && sessionGeneration >= 0)
        require(canonicalWaveId(sessionId) && canonicalWaveId(sessionFamilyId) && canonicalWaveId(deviceId.value))
        require(listOf(profileId, ownerId, sonaId, bindingId).all { it != UUID(0, 0) })
    }

    fun isNextSession(active: WaveAnswerBinding): Boolean =
        active.sessionId != sessionId && sessionGeneration < Long.MAX_VALUE &&
            active.sessionGeneration == sessionGeneration + 1 &&
            copy(sessionId = active.sessionId, sessionGeneration = active.sessionGeneration) == active

    override fun toString() = "WaveAnswerBinding(<redacted>)"
}

internal data class WaveAnswerSession(val binding: WaveAnswerBinding, val supported: Boolean)

internal data class WaveAnswerMutation(
    val eventId: String, val recordingId: String, val theme: String, val baseRevision: Long,
    val choice: WaveFit?, val answeredAtMs: Long, val shownAtMs: Long?,
    val algorithmVersion: String?, val position: Int?,
) {
    init {
        require(canonicalWaveId(eventId) && validWaveTarget(recordingId, theme) && baseRevision >= 0)
        if (choice == null) require(shownAtMs == null && algorithmVersion == null && position == null)
        else require(shownAtMs != null && algorithmVersion == ANSWER_ALGORITHM && position != null && position in 8..10)
    }

    // Clock adjustments can leave a valid personal decision with unusable wire timestamps.
    val validClock: Boolean get() = answeredAtMs > 0 && (shownAtMs == null || shownAtMs in 1..answeredAtMs)

    override fun toString() = "WaveAnswerMutation(<redacted>)"
}

internal data class WaveAnswerState(val revision: Long, val mutation: WaveAnswerMutation) {
    init {
        require(revision > 0 && revision - 1 == mutation.baseRevision && mutation.validClock)
    }

    override fun toString() = "WaveAnswerState(<redacted>)"
}

internal enum class WaveAnswerStatus { APPLIED, REPLAY, CONFLICT }

internal enum class WaveConflictAction { SHOW, KEEP_LOCAL, ACCEPT_REMOTE }

internal data class WaveAnswerConflict(val local: WaveAnswerMutation, val remote: WaveAnswerState) {
    val target get() = WaveAnswerTarget(local.recordingId, local.theme)
    override fun toString() = "WaveAnswerConflict(<redacted>)"
}

/** Local decisions may have invalid clock readings. Wire and acknowledged states reject them. */
private object AnswerJson {
    private val fields = setOf("event_id", "recording_id", "theme", "base_revision", "choice",
        "answered_at_ms", "shown_at_ms", "algorithm_version", "position")

    fun document(m: WaveAnswerMutation): JsonObject = buildJsonObject {
        put("event_id", m.eventId)
        put("recording_id", m.recordingId)
        put("theme", m.theme)
        put("base_revision", m.baseRevision)
        put("choice", m.choice?.name?.let(::JsonPrimitive) ?: JsonNull)
        put("answered_at_ms", m.answeredAtMs)
        put("shown_at_ms", m.shownAtMs?.let(::JsonPrimitive) ?: JsonNull)
        put("algorithm_version", m.algorithmVersion?.let(::JsonPrimitive) ?: JsonNull)
        put("position", m.position?.let(::JsonPrimitive) ?: JsonNull)
    }

    private fun JsonObject.string(key: String) =
        (getValue(key) as JsonPrimitive).also { require(it.isString) }.content

    private fun JsonObject.number(key: String): Long {
        val token = getValue(key) as JsonPrimitive
        require(!token.isString)
        return token.content.toLong().also { require(it.toString() == token.content) }
    }

    fun mutation(obj: JsonObject): WaveAnswerMutation = with(obj) {
        require(keys == fields)
        WaveAnswerMutation(
            string("event_id"), string("recording_id"), string("theme"), number("base_revision"),
            if (getValue("choice") == JsonNull) null else WaveFit.valueOf(string("choice")),
            number("answered_at_ms"),
            if (getValue("shown_at_ms") == JsonNull) null else number("shown_at_ms"),
            if (getValue("algorithm_version") == JsonNull) null else string("algorithm_version"),
            if (getValue("position") == JsonNull) null else number("position").also { require(it in 8L..10L) }.toInt(),
        )
    }

    fun state(obj: JsonObject): WaveAnswerState = with(obj) {
        require(keys == setOf("revision", "mutation"))
        WaveAnswerState(number("revision"), mutation(getValue("mutation") as JsonObject))
    }
}

/** No local profile or session identifiers, playlist names, listening facts or training signals. */
internal object WaveAnswerWire {
    fun encodeMutation(value: WaveAnswerMutation): String {
        require(value.validClock)
        return AnswerJson.document(value).toString()
    }

    fun encodeState(state: WaveAnswerState?): String = if (state == null) "null" else buildJsonObject {
        put("revision", state.revision)
        put("mutation", AnswerJson.document(state.mutation))
    }.toString()

    private inline fun <T> decode(raw: String, block: (JsonObject) -> T): T = try {
        require(raw.length <= 8192)
        // Reject duplicate keys before construction of the JsonObject. Keep Int64 lexemes intact.
        block(SelfPairingJson.parse(raw.encodeToByteArray(), maxDepth = 2))
    } catch (_: Exception) {
        throw IllegalArgumentException("WAVE_ANSWER_INVALID")
    }

    fun decodeMutation(raw: String): WaveAnswerMutation = decode(raw) { obj ->
        AnswerJson.mutation(obj).also { require(it.validClock) }
    }

    fun decodeState(raw: String): WaveAnswerState? {
        if (raw.length <= 8192 && raw.trim(' ', '\n', '\r', '\t') == "null") return null
        return decode(raw, AnswerJson::state)
    }
}

/**
 * A single verified server recording and theme. No transport or database access.
 * The caller serializes access and supplies the live binding again after each asynchronous operation.
 */
internal class WaveAnswerSync(
    private val binding: WaveAnswerBinding, private val serverRecordingId: String, private val theme: String,
) {
    init { require(validWaveTarget(serverRecordingId, theme)) }

    private var confirmed: WaveAnswerState? = null
    private var pending: WaveAnswerMutation? = null
    private var sent: WaveAnswerMutation? = null
    // A competing GET cannot tell whether our outstanding POST was accepted or rejected.
    private var observed: WaveAnswerState? = null
    private var conflict = false
    private var blocked = false
    // A previous session may have submitted this event. Only a fresh begin can retry it.
    private var replayRequired = false
    private val revision: Long get() = confirmed?.revision ?: 0L

    private fun allowed(session: WaveAnswerSession?) =
        !blocked && session != null && session.binding == binding && session.supported

    fun requiresRebind(active: WaveAnswerBinding?): Boolean = active == binding && blocked

    fun hasPending(active: WaveAnswerBinding?): Boolean =
        active == binding && !blocked && !conflict && (pending != null || sent != null)

    fun current(active: WaveAnswerBinding?): WaveAnswerMutation? =
        if (active == binding) pending ?: confirmed?.mutation else null

    fun conflict(active: WaveAnswerBinding?): WaveAnswerState? =
        confirmed?.takeIf { active == binding && conflict }

    /**
     * Private Room payload. Persist it in the same transaction as the active session key, including
     * after begin and after a rejected finish that raised requiresRebind. Never log or upload it.
     * State revision is exactly baseRevision + 1, so only its mutation needs storage.
     */
    fun snapshot(active: WaveAnswerBinding?): ByteArray? {
        if (active != binding) return null
        return buildJsonObject {
            put("version", 1)
            put("scope", scope(binding, serverRecordingId, theme))
            put("confirmed", confirmed?.mutation?.let(AnswerJson::document) ?: JsonNull)
            put("pending", pending?.let(AnswerJson::document) ?: JsonNull)
            put("sent", sent?.let(AnswerJson::document) ?: JsonNull)
            put("observed", observed?.mutation?.let(AnswerJson::document) ?: JsonNull)
            put("conflict", conflict)
            put("blocked", blocked)
            put("replay_required", replayRequired)
        }.toString().encodeToByteArray()
    }

    private fun validateRestored(stored: WaveAnswerBinding) {
        val local = pending
        val request = sent
        val remote = confirmed?.mutation
        val latest = observed
        for (m in listOfNotNull(remote, local, request)) {
            require(m.recordingId == serverRecordingId && m.theme == theme)
        }
        if (local != null) {
            require(local.eventId != remote?.eventId)
            require(local.baseRevision <= revision)
        }
        require(conflict == (local != null && local.baseRevision < revision))
        if (request == null) {
            require(latest == null && !blocked && !replayRequired)
            return
        }
        require(local != null && !conflict && request.validClock)
        require(request.baseRevision == revision && revision < Long.MAX_VALUE)
        require(request.eventId != remote?.eventId)
        require(request.eventId != local.eventId || request == local)
        if (replayRequired) require(!blocked && stored.sessionGeneration > 0)
        if (latest != null) require(latest.revision > revision && consistent(latest))
    }

    companion object {
        private val snapshotFields = setOf(
            "version", "scope", "confirmed", "pending", "sent", "observed", "conflict", "blocked", "replay_required",
        )

        // Detect a row filed under the wrong key without duplicating raw account identifiers.
        // This digest is not a credential. The caller supplies live, independently verified authority.
        private fun scope(key: WaveAnswerBinding, recordingId: String, theme: String): String {
            val fields = listOf(
                "wave-answer-local-v1", key.profileId, key.ownerId, key.sonaId, key.bindingId,
                key.deviceId.value, key.identityEpoch, key.sessionFamilyId, key.sessionId,
                key.sessionGeneration, recordingId, theme,
            )
            return SelfPairingProof.hash(fields.joinToString("\u0000").encodeToByteArray())
        }

        /** Invalid or foreign rows return null. Do not silently overwrite such a row with an empty state. */
        fun restore(
            active: WaveAnswerBinding?, serverRecordingId: String, theme: String, snapshot: ByteArray,
        ): WaveAnswerSync? {
            if (active == null) return null
            return read(active, active, serverRecordingId, theme, snapshot)
        }

        /** Only after M5 verified the exact predecessor and committed this successor. */
        fun restoreAfterConfirmedRotation(
            previous: WaveAnswerBinding, active: WaveAnswerBinding?, serverRecordingId: String, theme: String,
            snapshot: ByteArray,
        ): WaveAnswerSync? {
            if (active == null || !previous.isNextSession(active)) return null
            return read(previous, active, serverRecordingId, theme, snapshot)
        }

        private fun read(
            stored: WaveAnswerBinding, active: WaveAnswerBinding, recordingId: String, theme: String, bytes: ByteArray,
        ): WaveAnswerSync? = try {
            val result = WaveAnswerSync(active, recordingId, theme)
            val obj = SelfPairingJson.parse(bytes, maxDepth = 2)
            require(obj.keys == snapshotFields && obj.getValue("version") == JsonPrimitive(1))
            require(obj.getValue("scope") == JsonPrimitive(scope(stored, recordingId, theme)))
            fun flag(name: String): Boolean = when (obj.getValue(name)) {
                JsonPrimitive(true) -> true
                JsonPrimitive(false) -> false
                else -> throw IllegalArgumentException()
            }
            fun mutation(name: String): WaveAnswerMutation? = when (val value = obj.getValue(name)) {
                JsonNull -> null
                is JsonObject -> AnswerJson.mutation(value)
                else -> throw IllegalArgumentException()
            }
            fun state(name: String): WaveAnswerState? = mutation(name)?.let {
                require(it.baseRevision < Long.MAX_VALUE)
                WaveAnswerState(it.baseRevision + 1, it)
            }
            result.apply {
                confirmed = state("confirmed")
                pending = mutation("pending")
                sent = mutation("sent")
                observed = state("observed")
                conflict = flag("conflict")
                blocked = flag("blocked")
                replayRequired = flag("replay_required")
                validateRestored(stored)
                if (stored != active && sent != null && !blocked) replayRequired = true
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Passing the exact conflicting revision is an explicit decision to replace it with a new event. */
    fun edit(
        active: WaveAnswerBinding?, eventId: String, choice: WaveFit?, answeredAtMs: Long,
        shownAtMs: Long? = null, position: Int? = null, resolveRevision: Long? = null,
    ): Boolean {
        if (blocked || active != binding || resolveRevision != (if (conflict) revision else null)) return false
        if (eventId == observed?.mutation?.eventId) return false
        if (eventId == confirmed?.mutation?.eventId || eventId == pending?.eventId || eventId == sent?.eventId) return false
        pending = WaveAnswerMutation(eventId, serverRecordingId, theme, revision, choice, answeredAtMs,
            shownAtMs, if (choice == null) null else ANSWER_ALGORITHM, position)
        conflict = false
        return true
    }

    fun acceptRemote(active: WaveAnswerBinding?, resolveRevision: Long): Boolean {
        if (blocked || active != binding || !conflict || resolveRevision != revision) return false
        pending = null
        conflict = false
        return true
    }

    /** A fresh /read must still authorize the exact pair the user saw. Adopt a newer
     * remote revision as an unresolved conflict, never as the user's choice. */
    fun review(
        session: WaveAnswerSession, expected: WaveAnswerConflict, action: WaveConflictAction, raw: String,
    ): Boolean {
        if (conflict(session.binding) != expected.remote || pending != expected.local) return false
        if (!receive(session, session, raw) || confirmed != expected.remote) return false
        val local = expected.local
        return when (action) {
            WaveConflictAction.SHOW -> true
            WaveConflictAction.ACCEPT_REMOTE -> acceptRemote(session.binding, expected.remote.revision)
            WaveConflictAction.KEEP_LOCAL -> edit(
                session.binding, UUID.randomUUID().toString(), local.choice, local.answeredAtMs,
                local.shownAtMs, local.position, resolveRevision = expected.remote.revision,
            )
        }
    }

    /** Retain the same event while the outcome of an earlier request is unknown. */
    fun begin(session: WaveAnswerSession?): WaveAnswerMutation? {
        if (!allowed(session) || conflict || revision == Long.MAX_VALUE) return null
        sent?.let {
            replayRequired = false
            return it
        }
        return pending?.takeIf { it.validClock }?.also { sent = it }
    }

    fun finish(
        start: WaveAnswerSession?, end: WaveAnswerSession?, request: WaveAnswerMutation,
        status: WaveAnswerStatus, raw: String,
    ): Boolean {
        if (!allowed(start) || !allowed(end) || replayRequired || sent != request) return false
        val head = try { WaveAnswerWire.decodeState(raw) } catch (_: IllegalArgumentException) { return false }
        if (head != null && !consistent(head)) return false
        if (status == WaveAnswerStatus.CONFLICT && (head == null || head.revision < revision)) {
            // The server lost an acknowledged revision. Never replay a decision against an older history.
            blocked = true
            return false
        }
        if (head == null || head.revision <= revision) return false
        when (status) {
            WaveAnswerStatus.APPLIED -> if (head.mutation != request) return false
            WaveAnswerStatus.REPLAY -> if (head.mutation != request && head.revision - 1 <= request.baseRevision) return false
            WaveAnswerStatus.CONFLICT -> if (head.mutation.eventId == request.eventId) return false
        }
        return merge(head, accepted = status != WaveAnswerStatus.CONFLICT)
    }

    fun receive(start: WaveAnswerSession?, end: WaveAnswerSession?, raw: String): Boolean {
        if (!allowed(start) || !allowed(end)) return false
        val head = try { WaveAnswerWire.decodeState(raw) } catch (_: IllegalArgumentException) { return false }
        if (head == null) return confirmed == null && observed == null
        if (head.revision <= revision) return head == confirmed
        if (!consistent(head)) return false
        if (sent != null) {
            // Even a matching GET may predate a newer tombstone returned by a POST retry.
            if (head.revision < (observed?.revision ?: 0L)) return false
            observed = head
            return true
        }
        return merge(head, accepted = false)
    }

    private fun consistent(head: WaveAnswerState): Boolean {
        val remote = head.mutation
        if (remote.recordingId != serverRecordingId || remote.theme != theme) return false
        val latest = observed
        if (latest != null && head != latest &&
            (head.revision == latest.revision || remote.eventId == latest.mutation.eventId)) return false
        if (remote.eventId == confirmed?.mutation?.eventId ||
            (remote.eventId == sent?.eventId && remote != sent) ||
            (remote.eventId == pending?.eventId && remote != sent)) return false
        return true
    }

    private fun merge(reply: WaveAnswerState, accepted: Boolean): Boolean {
        val head = observed?.takeIf { it.revision > reply.revision } ?: reply
        when {
            head.mutation == sent -> {
                // A correction made during the request depends on its acknowledged revision.
                pending = pending?.takeUnless { it == sent }?.copy(baseRevision = head.revision)
            }
            accepted && pending == sent -> pending = null // A newer remote decision supersedes the acknowledged POST.
            pending != null -> conflict = true
        }
        confirmed = head
        sent = null
        observed = null
        return true
    }
}
