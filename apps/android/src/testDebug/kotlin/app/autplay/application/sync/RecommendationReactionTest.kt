package app.autplay.application.sync

import app.autplay.data.local.entity.RecommendationInteractionFactEntity
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationReactionTest {
    private val request = UUID(0, 1).toString()
    private val recording = UUID(0, 2).toString()
    private val presentation = UUID(0, 3).toString()
    private val impression = UUID(0, 4).toString()
    private val event = UUID(0, 5).toString()
    private val shown = "RECOMMENDATION_IMPRESSION_RECORDED"
    private val action = "RECOMMENDATION_FEEDBACK_RECORDED"
    private val identity = """"recommendation_request_id":"$request","recording_id":"$recording","source_rank":7,"surface":"home","source":"pack""""
    private val original = RecommendationInteractionFactEntity("profile", impression, shown,
        """{"interaction_type":"$shown","recommendation":{$identity,"presentation_id":"$presentation","display_position":1}}""", 1)
    private val feedback = RecommendationInteractionFactEntity("profile", event, action,
        """{"interaction_type":"$action","feedback_type":"SELECTED","recommendation":{$identity,"impression_event_local_id":"$impression"}}""", 2)

    @Test fun replayKeepsOneImmutableFactAndIgnoresTransportFormatting() {
        val reordered = feedback.payloadJson.replace(
            """"interaction_type":"$action","feedback_type":"SELECTED"""",
            """"feedback_type":"SELECTED", "interaction_type":"$action"""",
        )
        assertTrue(feedback.matchesInteraction(feedback.copy(createdAtMs = 3, payloadJson = reordered)))
        assertFalse(feedback.matchesInteraction(feedback.copy(serverProfileId = "other")))
        assertFalse(feedback.matchesInteraction(feedback.copy(eventType = shown)))
        assertFalse(feedback.matchesInteraction(feedback.copy(payloadJson = reordered.replace("SELECTED", "DISMISSED"))))
        assertFalse(feedback.matchesInteraction(feedback.copy(payloadJson = "{")))
    }

    @Test fun restoreWaitsForItsOwnImpressionAndDoesNotConvertActionsToRatings(): Unit = runBlocking {
        assertNull(reactionFromFact(feedback) { null })
        for (verb in listOf("SELECTED", "DISMISSED")) {
            val fact = feedback.copy(payloadJson = feedback.payloadJson.replace("SELECTED", verb))
            val projected = RecommendationReaction(event, impression, request, recording, 7, verb)
            repeat(2) { assertEquals(projected, reactionFromFact(fact) { if (it == impression) original else null }) }
        }
        assertNull(reactionFromFact(feedback) { original.copy(serverProfileId = "other") })
        assertNull(reactionFromFact(feedback) { original.copy(eventId = event) })
        assertNull(reactionFromFact(feedback) { original.copy(payloadJson = "[]") })
    }

    @Test fun malformedOrContradictoryAttributionIsNeverGuessed(): Unit = runBlocking {
        val raw = feedback.payloadJson
        for (changed in listOf(
            raw.replace(request, recording), raw.replace(recording, request),
            raw.replace(":7", ":true"), raw.replace(":7", ":8"), raw.replace(":7", ":\"7\""),
            raw.replace("SELECTED", "RATING"), raw.replace(action, shown),
            raw.replace(identity, """$identity,"presentation_id":"$event""""),
            raw.replace(identity, """$identity,"display_position":2"""),
            raw.replace(identity, """$identity,"impression_event_server_id":"$event""""),
            raw.replace(identity, """$identity,"impression_event_server_id":false"""),
            "{",
        )) assertNull(reactionFromFact(feedback.copy(payloadJson = changed)) { original })
        assertNull(reactionFromFact(feedback) {
            original.copy(payloadJson = original.payloadJson.replace(":1}", ":false}"))
        })
    }

    @Test fun serverAndLocalReferencesResolveOnlyWhenConsistent(): Unit = runBlocking {
        val raw = feedback.payloadJson
        val server = raw.replace("impression_event_local_id", "impression_event_server_id")
        val both = raw.replace(identity, """$identity,"impression_event_server_id":"$impression"""")
        val absent = raw.replace(identity, """$identity,"impression_event_server_id":null""")
        for (payload in listOf(server, both, absent)) {
            val restored = reactionFromFact(feedback.copy(payloadJson = payload)) { original }
            assertEquals(impression, restored?.impressionId)
        }
    }
}
