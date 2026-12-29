package app.autplay.application.sync

import androidx.room3.withReadTransaction
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.RecommendationInteractionFactEntity
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** Debug-only, disposable projection. No preference write, account export or ranking input. */
internal data class RecommendationReaction(
    val eventId: String,
    val impressionId: String,
    val requestId: String,
    val recordingId: String,
    val rank: Int,
    val action: String,
)

internal suspend fun AutPlayDatabase.restoreReaction(
    binding: ClientEventBinding,
    eventId: String,
): RecommendationReaction? = withReadTransaction {
    val profile = binding.serverProfileId.value
    val cursor = syncDao().cursor(profile) ?: return@withReadTransaction null
    val lineage = journalDao().lineageById(cursor.journalLineageId) ?: return@withReadTransaction null
    if (cursor.deviceId != binding.deviceId.value || lineage.deviceId != cursor.deviceId ||
        lineage.userId != binding.userId.value || lineage.journalEpoch != cursor.journalEpoch ||
        (binding.journalEpoch != null && binding.journalEpoch.value != cursor.journalEpoch)
    ) return@withReadTransaction null
    val fact = syncDao().interactionFact(profile, eventId) ?: return@withReadTransaction null
    reactionFromFact(fact) { syncDao().interactionFact(profile, it) }
}

internal suspend fun reactionFromFact(
    fact: RecommendationInteractionFactEntity,
    lookup: suspend (String) -> RecommendationInteractionFactEntity?,
): RecommendationReaction? {
    if (fact.eventType != "RECOMMENDATION_FEEDBACK_RECORDED") return null
    val feedback = fact.payload() ?: return null
    val action = feedback.string("feedback_type") ?: return null
    if (action != "SELECTED" && action != "DISMISSED") return null
    val item = feedback["recommendation"] as? JsonObject ?: return null
    val local = item.uuid("impression_event_local_id")
    val server = item.uuid("impression_event_server_id")
    if (item.present("impression_event_local_id") && local == null ||
        item.present("impression_event_server_id") && server == null ||
        local != null && server != null && local != server
    ) return null
    val impressionId = server ?: local ?: return null
    val impression = lookup(impressionId) ?: return null
    if (impression.eventId != impressionId || impression.serverProfileId != fact.serverProfileId ||
        impression.eventType != "RECOMMENDATION_IMPRESSION_RECORDED"
    ) return null
    val shown = impression.payload()?.get("recommendation") as? JsonObject ?: return null
    val request = shown.uuid("recommendation_request_id") ?: return null
    val recording = shown.uuid("recording_id") ?: return null
    val presentation = shown.uuid("presentation_id") ?: return null
    val rank = shown.position("source_rank") ?: return null
    val position = shown.position("display_position") ?: return null
    if (item.uuid("recommendation_request_id") != request || item.uuid("recording_id") != recording ||
        item.position("source_rank") != rank ||
        item.present("display_position") && item.position("display_position") != position ||
        item.present("presentation_id") && item.uuid("presentation_id") != presentation
    ) return null
    return RecommendationReaction(fact.eventId, impressionId, request, recording, rank, action)
}

private fun RecommendationInteractionFactEntity.payload(): JsonObject? = try {
    P07PayloadCodec.canonicalize(payloadJson)
    (Json.parseToJsonElement(payloadJson) as? JsonObject)?.takeIf { it.string("interaction_type") == eventType }
} catch (_: IllegalArgumentException) {
    null
}

private fun JsonObject.present(key: String) = this[key] != null && this[key] !== JsonNull
private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.uuid(key: String) = string(key)?.takeIf {
    it.length == 36 && runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
}
private fun JsonObject.position(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }
    ?.intOrNull?.takeIf { it in 1..1000 }
