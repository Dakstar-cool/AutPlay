package app.autplay.ui

import app.autplay.application.library.TrackMetadata
import app.autplay.application.recommendation.HomeWheelRanking
import app.autplay.application.recommendation.PulsePalette
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class PulseTest {
    @Test fun speedChangesWithEnergyAndReturnsToRest() {
        val speed = PulseSpeed()
        fun sample(level: Float): Float {
            repeat(90) { speed.update(level, 0f, 1f / 30) }
            return speed.update(level, 0f, 1f / 30)
        }
        val quiet = sample(.02f)
        val loud = sample(.88f)
        assertTrue(quiet in .55f.. .65f)
        assertTrue(loud > 1f && loud <= 1.2f)
        assertTrue(sample(0f) < .75f)
    }

    @Test fun layersFadeInContinuouslyAcrossTheSevenBands() {
        assertEquals(42, MaxCoverRings)
        for (count in MinCoverRings + 1..MaxCoverRings) {
            val level = .12f + .55f * (count - MinCoverRings - .25f) / (MaxCoverRings - MinCoverRings)
            assertEquals(count, (0 until MaxCoverRings).count { coverRingOpacity(it, level) > 0f })
            assertTrue(coverRingOpacity(count - 1, level) in .8f.. .9f)
        }
    }

    @Test fun sharedTagsAreDisplayOnlyAndLoseUnsupportedAssociations() {
        var shared: Set<String>? = null
        fun add(moods: String) {
            val payload = """{"revision":1,"state":"READY","fields":{"genres":["hip-hop"],"moods":[$moods]}}"""
            val tags = HomeWheelRanking.mixTags(payload)
            assertEquals(setOf("hip_hop"), tags)
            val card = TrackMetadata.decode(Json.parseToJsonElement(payload).jsonObject)
            val labels = PulsePalette.labels(card, null).filterTo(mutableSetOf()) { "genre:hip_hop" in it.split('+') }
            shared = shared?.intersect(labels) ?: labels
        }
        add("\"dreamy\",\"meditation\"")
        add("\"dream\",\"meditative\"")
        assertTrue("dreamy+meditation+genre:hip_hop" in shared.orEmpty())
        add("\"dream\"")
        assertEquals(setOf("dreamy+genre:hip_hop"), shared)
        add("")
        assertEquals(emptySet<String>(), shared)
    }
}
