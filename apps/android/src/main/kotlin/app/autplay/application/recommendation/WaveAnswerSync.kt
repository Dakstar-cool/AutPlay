package app.autplay.application.recommendation

import app.autplay.application.selfpairing.SelfPairingJson
import app.autplay.data.local.entity.WaveFit
import app.autplay.domain.DeviceId
import java.util.UUID
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val ANSWER_ALGORITHM = "playlist-indirect-v1"

private fun canonicalId(value: String): Boolean = value.length == 36 &&
    value != "00000000-0000-0000-0000-000000000000" &&
    runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

private fun validTarget(recordingId: String, theme: String) =
    canonicalId(recordingId) && (theme in MueWheel.axes || theme in MueWheel.branches)

/** Local authority snapshot. M5 can rotate the session without changing the binding commit. */
internal data class WaveAnswerBinding(
    val profileId: UUID, val ownerId: UUID, val sonaId: UUID, val bindingId: UUID,
    val deviceId: DeviceId, val identityEpoch: Long, val sessionId: String, val sessionGeneration: Long,
) {
    init {
        require(identityEpoch >= 1 && sessionGeneration >= 0 && canonicalId(sessionId))
    }

    override fun toString() = "WaveAnswerBinding(<redacted>)"
}

internal data class WaveAnswerSession(val binding: WaveAnswerBinding, val supported: Boolean)

internal data class WaveAnswerMutation(
    val eventId: String, val recordingId: String, val theme: String, val baseRevision: Long,
    val choice: WaveFit?, val answeredAtMs: Long, val shownAtMs: Long?,
    val algorithmVersion: String?, val position: Int?,
) {
    init {
        require(canonicalId(eventId) && validTarget(recordingId, theme) && baseRevision >= 0)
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

/** No local profile or session identifiers, playlist names, listening facts or training signals. */
internal object WaveAnswerWire {
    private val fields = setOf("event_id", "recording_id", "theme", "base_revision", "choice",
        "answered_at_ms", "shown_at_ms", "algorithm_version", "position")

    private fun document(m: WaveAnswerMutation): JsonObject = buildJsonObject {
        require(m.validClock)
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

    fun encodeMutation(value: WaveAnswerMutation): String = document(value).toString()
    fun encodeState(state: WaveAnswerState?): String = if (state == null) "null" else buildJsonObject {
        put("revision", state.revision)
        put("mutation", document(state.mutation))
    }.toString()

    private fun JsonObject.string(key: String) =
        (getValue(key) as JsonPrimitive).also { require(it.isString) }.content

    private fun JsonObject.number(key: String): Long {
        val token = getValue(key) as JsonPrimitive
        require(!token.isString)
        return token.content.toLong().also { require(it.toString() == token.content) }
    }

    private fun mutation(obj: JsonObject): WaveAnswerMutation = with(obj) {
        require(keys == fields)
        WaveAnswerMutation(
            string("event_id"), string("recording_id"), string("theme"), number("base_revision"),
            if (getValue("choice") == JsonNull) null else WaveFit.valueOf(string("choice")),
            number("answered_at_ms"),
            if (getValue("shown_at_ms") == JsonNull) null else number("shown_at_ms"),
            if (getValue("algorithm_version") == JsonNull) null else string("algorithm_version"),
            if (getValue("position") == JsonNull) null else number("position").also { require(it in 8L..10L) }.toInt(),
        ).also { require(it.validClock) }
    }

    private inline fun <T> decode(raw: String, block: (JsonObject) -> T): T = try {
        require(raw.length <= 8192)
        // Reject duplicate keys before construction of the JsonObject. Keep Int64 lexemes intact.
        block(SelfPairingJson.parse(raw.encodeToByteArray(), maxDepth = 2))
    } catch (_: Exception) {
        throw IllegalArgumentException("WAVE_ANSWER_INVALID")
    }

    fun decodeMutation(raw: String): WaveAnswerMutation = decode(raw, ::mutation)
    fun decodeState(raw: String): WaveAnswerState? {
        if (raw.length <= 8192 && raw.trim(' ', '\n', '\r', '\t') == "null") return null
        return decode(raw) { obj ->
            require(obj.keys == setOf("revision", "mutation"))
            WaveAnswerState(obj.number("revision"), mutation(obj.getValue("mutation") as JsonObject))
        }
    }
}

/**
 * In-memory pilot for a single verified server recording and theme. No transport or persistence.
 * The caller serializes access and supplies the live binding again after each asynchronous operation.
 */
internal class WaveAnswerSync(
    private val binding: WaveAnswerBinding, private val serverRecordingId: String, private val theme: String,
) {
    init { require(validTarget(serverRecordingId, theme)) }

    private var confirmed: WaveAnswerState? = null
    private var pending: WaveAnswerMutation? = null
    private var sent: WaveAnswerMutation? = null
    // A competing GET cannot tell whether our outstanding POST was accepted or rejected.
    private var observed: WaveAnswerState? = null
    private var conflict = false
    private var blocked = false
    private val revision: Long get() = confirmed?.revision ?: 0L

    private fun allowed(session: WaveAnswerSession?) =
        !blocked && session != null && session.binding == binding && session.supported

    fun requiresRebind(active: WaveAnswerBinding?): Boolean = active == binding && blocked

    fun current(active: WaveAnswerBinding?): WaveAnswerMutation? =
        if (active == binding) pending ?: confirmed?.mutation else null

    fun conflict(active: WaveAnswerBinding?): WaveAnswerState? =
        confirmed?.takeIf { active == binding && conflict }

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

    /** Retain the same event while the outcome of an earlier request is unknown. */
    fun begin(session: WaveAnswerSession?): WaveAnswerMutation? {
        if (!allowed(session) || conflict || revision == Long.MAX_VALUE) return null
        sent?.let { return it }
        return pending?.takeIf { it.validClock }?.also { sent = it }
    }

    fun finish(
        session: WaveAnswerSession?, request: WaveAnswerMutation, status: WaveAnswerStatus, raw: String,
    ): Boolean {
        if (!allowed(session) || sent != request) return false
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
