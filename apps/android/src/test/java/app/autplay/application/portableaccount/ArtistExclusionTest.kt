package app.autplay.application.portableaccount

import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ArtistExclusionTest {
    private val fixture = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { it.resolve("contracts/portable-account/v1/artist-exclusions.examples.json") }
        .first { it.isFile }.readText().let { Json.parseToJsonElement(it).jsonObject }
    private val account = fixture.getValue("account_id").jsonPrimitive.content
    private val artist = fixture.getValue("artist_id").jsonPrimitive.content
    private val id = ArtistExclusionRule(artist, 1, true).recordId(account)

    private fun rule(counter: Long, excluded: Boolean) = ArtistExclusionRule(artist, counter, excluded)

    @Test fun bothClientsAgreeOnAccountIdentityAndEveryServerConflictFixture() {
        assertEquals(fixture.getValue("record_id").jsonPrimitive.content, id)
        assertNotEquals(id, rule(1, true).recordId(java.util.UUID(0, 0).toString()))
        for (case in fixture.getValue("cases").jsonArray) {
            fun side(key: String) = case.jsonObject.getValue(key).jsonArray.let {
                rule(it[0].jsonPrimitive.long, it[1].jsonPrimitive.boolean)
            }
            val left = side("old")
            val right = side("incoming")
            val winner = side("winner")
            assertEquals(winner, left.merge(right))
            assertEquals(winner, right.merge(left))
            assertEquals(winner, winner.merge(right))
            assertEquals(winner, ArtistExclusionRule.decode(Json.parseToJsonElement(winner.document().toString()).jsonObject))
        }
    }

    @Test fun wireIsClosedAndCannotCarryLocalIdentityNamesOrTimes() {
        val valid = rule(1, true)
        val invalid = listOf(
            "version" to JsonPrimitive(2), "artist_id" to JsonPrimitive("mb:" + java.util.UUID(0, 0)),
            "artist_id" to JsonPrimitive(artist.uppercase()), "artist_id" to JsonPrimitive(account),
            "excluded" to JsonPrimitive("true"), "counter" to JsonPrimitive(0),
            "counter" to JsonPrimitive(9_007_199_254_740_992L), "counter" to JsonPrimitive("1"),
            "updated_at_ms" to JsonPrimitive(1), "name" to JsonPrimitive("Artist"),
            "transcript" to JsonPrimitive("Test"), "path" to JsonPrimitive("local"),
        )
        invalid.forEach { field ->
            assertThrows(IllegalArgumentException::class.java) {
                ArtistExclusionRule.decode(JsonObject(valid.document() + field))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            valid.merge(valid.copy(artistId = "mb:$account"))
        }
    }

    @Test fun delayedDuplicatePagesAndConcurrentRemovalsConvergeForEveryDeliveryOrder() {
        val pages = listOf(rule(1, true), rule(2, false), rule(2, true), rule(3, false))
        for (one in pages) for (two in pages) for (three in pages) {
            assertEquals(one.merge(two).merge(three), one.merge(two.merge(three)))
            assertEquals(one.merge(two).merge(three), three.merge(one).merge(two).merge(two))
        }
    }
}
