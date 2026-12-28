package app.autplay.application.recommendation

import app.autplay.data.local.dao.ActivityListen
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class NamedWaveHistoryTest {
    @Test fun ordinaryListensStayGeneralAndThemedQueuesSendOnlyKnownIds() {
        fun id(genre: String? = null, mode: String = "GENERAL") =
            WaveActivities.categoryOf(PersonalWaveSession.start(mode, genre = genre).queueContext(null))
        assertNull(id())
        assertNull(WaveActivities.categoryOf("LIBRARY"))
        for (genre in listOf("energy", "rock", "pop", "electronic", "hip_hop", "jazz", "classical")) {
            assertEquals(genre, id(genre))
        }
        assertEquals("genre_other", id("tag:metalcore"))
        assertEquals("genre_other", id("aggressive"))
        assertEquals("work_mode", id(mode = "WORK"))
        assertEquals("sleep_mode", id(mode = "SLEEP"))
        assertFalse(WaveActivities.isHistoryId("tag:metalcore"))
        assertNull(WaveActivities.fromTag("genre_other"))
    }

    @Test fun skippedMixIsNeverAMoodOrAGlobalOutcome() {
        for (mix in NamedWaveMix.entries) {
            val wave = PersonalWaveSession.start("GENERAL", genre = mix.key)
            val context = wave.queueContext(null)
            val id = WaveActivities.categoryOf(context)
            assertEquals(mix.key, id)
            assertNull(WaveActivities.fromTag(mix.key))
            val outcome = requireNotNull(WaveActivitySignal.from("WAVE", false, id, wave.id.value, 3, "MANUAL_NEXT"))
            val document = buildJsonObject {
                put("wave_activity", outcome.wire())
                put("event_origin", "WAVE")
                put("excluded_from_taste", false)
            }
            val restored = requireNotNull(WaveActivitySignal.read(document))
            assertEquals(outcome.wire(), restored.wire())
            assertNull(WaveActivitySignal.from("WAVE", true, id, wave.id.value, 3, "MANUAL_NEXT"))
            assertNull(WaveActivitySignal.from("WAVE", false, mix.key + "_future", wave.id.value, 3, "MANUAL_NEXT"))
            val play = ActivityListen("event", "track", restored.sessionId, restored.id, restored.endReason, 5000, 1000, 180000)
            val merged = listOf(play, play)
            val penalty = ActivityListening.penalties(merged, mix.key, 5000)
            assertEquals(mapOf("track" to 1.0), penalty)
            for (base in listOf("dance", "pop", "energy", "calm", "focus")) {
                assertTrue(ActivityListening.penalties(merged, base, 5000).isEmpty())
            }
            assertTrue(ActivityListening.preferences(merged, 5000).isEmpty())
        }
    }

    @Test fun controlRotationHandlesDepletionOverlapsAndRefill() {
        val tags = linkedMapOf<String, Set<String>>()
        fun add(part: String, n: Int) = repeat(n) { tags["$part-$it"] = setOf(part) }
        fun ordered() = NamedWaveMix.Groove.order(tags.keys.toList(), tags)
        for (part in listOf("dance", "pop", "energy")) add(part, 8)
        val balanced = ordered()
        assertTrue(balanced.chunked(3).all { it.map { id -> id.substringBefore('-') } == listOf("dance", "pop", "energy") })
        tags.keys.removeAll { it.startsWith("pop-") && it != "pop-0" }
        val scarce = ordered()
        assertEquals(17, scarce.size)
        assertEquals(balanced.take(3), scarce.take(3))
        assertTrue(scarce.drop(3).chunked(2).all { it.first().startsWith("dance-") && it.last().startsWith("energy-") })
        tags["joint"] = setOf("dance", "pop", "energy")
        val extended = ordered()
        assertEquals(1, extended.count { it == "joint" })
        assertEquals(tags.size, extended.toSet().size)
        val remaining = tags.filterKeys { it !in scarce.take(3) }.toMutableMap()
        remaining["new"] = setOf("pop")
        assertEquals(remaining.keys, NamedWaveMix.Groove.order(remaining.keys.toList(), remaining).toSet())
        val quiet = mapOf("a" to setOf("calm"), "b" to setOf("focus", "instrumental"), "c" to setOf("focus"))
        assertEquals(listOf("b", "a", "c"), NamedWaveMix.Reading.order(quiet.keys.toList(), quiet))
    }

    @Test fun localHourChangesAcrossMidnightWhileAQueueRetainsItsMix() {
        val instant = Instant.parse("2026-12-18T23:10:00Z")
        val night = instant.atZone(ZoneId.of("UTC")).toLocalDateTime()
        val morning = instant.atZone(ZoneId.of("Asia/Tokyo")).toLocalDateTime()
        val old = PersonalWaveSession.start("GENERAL", night, NamedWaveMix.Reading.key)
        val fresh = PersonalWaveSession.start("GENERAL", morning, NamedWaveMix.Reading.key)
        assertNotEquals(old.date, fresh.date)
        assertEquals("sleep", HomeWheelRanking.ring(old.hour).first())
        assertEquals("wake_up", HomeWheelRanking.ring(fresh.hour).first())
        assertEquals(old, PersonalWaveSession.restore(old.queueContext(null), null))
        assertEquals(old.genre, fresh.genre)
        assertNotEquals(old.id, fresh.id)
    }
}
