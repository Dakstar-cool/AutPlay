package app.autplay.application.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SyncRatingProjectionTest {
    @Test fun replayKeepsTheRatingUnlessTheAccountExplicitlyChangesIt() {
        val legacy = Json.parseToJsonElement("""{"preference":"NEUTRAL"}""").jsonObject
        assertNull(legacy.projectTrackRating(null))
        for (rating in 1..5) {
            val update = Json.parseToJsonElement("""{"rating":$rating}""").jsonObject
            val saved = update.projectTrackRating(3)
            assertEquals(rating, saved)
            assertEquals(rating, legacy.projectTrackRating(legacy.projectTrackRating(saved)))
            assertNull(Json.parseToJsonElement("""{"rating":null}""").jsonObject.projectTrackRating(saved))
        }
    }

    @Test fun invalidRatingsCannotBecomeAnEraseOrWrapToAValidScore() {
        for (value in listOf("0", "6", "-1", "4294967297", "1.5", "true", "\"5\"", "\"null\"", "[]", "{}")) {
            val event = Json.parseToJsonElement("""{"rating":$value}""").jsonObject
            assertThrows(IllegalArgumentException::class.java) { event.projectTrackRating(5) }
        }
    }
}
