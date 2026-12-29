package app.autplay.application.sync

import app.autplay.data.local.entity.RecommendationInteractionFactEntity
import kotlinx.serialization.json.Json

/** Insertion time is local to a replica. JSON object order may change on the wire. */
internal fun RecommendationInteractionFactEntity.matchesInteraction(
    other: RecommendationInteractionFactEntity,
): Boolean {
    if (serverProfileId != other.serverProfileId || eventId != other.eventId || eventType != other.eventType) return false
    if (payloadJson == other.payloadJson) return true
    return try {
        // Check duplicate keys and bounds before comparing, retaining exact numeric types.
        P07PayloadCodec.canonicalize(payloadJson)
        P07PayloadCodec.canonicalize(other.payloadJson)
        Json.parseToJsonElement(payloadJson) == Json.parseToJsonElement(other.payloadJson)
    } catch (_: IllegalArgumentException) {
        false
    }
}
