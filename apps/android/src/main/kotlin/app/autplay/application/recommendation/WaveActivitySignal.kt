package app.autplay.application.recommendation

import java.util.UUID
import kotlinx.serialization.json.*

/** The two sync paths carry the same optional attribution for a single listening event. */
internal class WaveActivitySignal private constructor(
    val id: String,
    val sessionId: String,
    val metadataRevision: Long?,
    val endReason: String,
) {
    fun wire(): JsonObject = buildJsonObject {
        put("id", id)
        put("session_id", sessionId)
        put("metadata_revision", metadataRevision?.let(::JsonPrimitive) ?: JsonNull)
        put("end_reason", endReason)
    }

    companion object {
        const val KEY = "wave_activity"
        private val fields = setOf("id", "session_id", "metadata_revision", "end_reason")
        private val reasons = setOf("MANUAL_NEXT", "AUTO", "SLEEP_TIMER", "ERROR", "EXIT")

        fun fromLocal(
            origin: String, excluded: Boolean, id: String?, session: String?, revision: Long?, reason: String?,
        ): WaveActivitySignal? {
            val wireId = if (id != null && !WaveActivities.isHistoryId(id) &&
                (id in MueWheel.axes || id in MueWheel.branches)) "genre_other" else id
            return from(origin, excluded, wireId, session, revision, reason)
        }

        fun from(
            origin: String, excluded: Boolean, id: String?, session: String?, revision: Long?, reason: String?,
        ): WaveActivitySignal? {
            if (excluded || (origin != "WAVE" && origin != "RECOMMENDED")) return null
            if (id == null || id.length > 50 || !WaveActivities.isHistoryId(id) || reason == null || reason !in reasons) return null
            if (session?.length != 36 || runCatching { UUID.fromString(session).toString() }.getOrNull() != session) return null
            if (revision != null && revision !in 0..9_007_199_254_740_991L) return null
            return WaveActivitySignal(id, session, revision, reason)
        }

        fun read(document: JsonObject): WaveActivitySignal? {
            val signal = document[KEY] as? JsonObject ?: return null
            if (signal.keys != fields || document["excluded_from_taste"] != JsonPrimitive(false)) return null
            fun text(value: JsonElement?) = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            val revision = when (val value = signal["metadata_revision"]) {
                JsonNull -> null
                is JsonPrimitive -> value.takeUnless { it.isString }?.longOrNull ?: return null
                else -> return null
            }
            return from(text(document["event_origin"]) ?: return null, false, text(signal["id"]),
                text(signal["session_id"]), revision, text(signal["end_reason"]))
        }
    }
}
