package app.autplay.application.recommendation

import app.autplay.data.local.dao.WaveMetadataRow
import app.autplay.data.local.entity.TrackMetadataEntity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class Qa167Test {
    private val recording = "11111111-1111-4111-8111-111111111111"
    private val variant = "22222222-2222-4222-8222-222222222222"
    private val pair = "running+genre:rock"
    private val triple = "aggressive+running+genre:rock"

    private fun payload(
        axes: Collection<String>, waves: List<String> = emptyList(),
        fields: String = "{}", proof: String = "{}",
    ): String {
        val tags = JsonArray(axes.map(::JsonPrimitive))
        val labels = JsonArray(waves.map(::JsonPrimitive))
        return """{"revision":1,"state":"READY","fields":$fields,"provenance":$proof,
            "qa167_v1":{"recording_id":"$recording","audio_variant_id":"$variant","tags":$tags,"waves":$labels}}"""
    }

    private fun row(json: String, current: String? = recording) = WaveMetadataRow(
        TrackMetadataEntity("owner", "ref", 1, json, null, 0), current)

    @Test fun everyConfirmedCombinationRequiresItsOwnEvidence() {
        for ((key, axes) in MueWheel.branches) {
            val name = key.removePrefix("mue:")
            val json = payload(axes, listOf(name))
            val tags = HomeWheelRanking.mixTags(json)
            assertEquals(key, axes, HomeWheelRanking.cardTags(json))
            assertTrue(key, tags.containsAll(axes))
            assertEquals(key, setOf(key), tags.intersect(MueWheel.branches.keys))
            assertTrue(key, WheelSelection(key, listOf(row(json))).contains("ref"))
            assertFalse(key, key in HomeWheelRanking.mixTags(payload(axes)))
            assertFalse(key, key in HomeWheelRanking.mixTags(payload(axes.drop(1), listOf(name))))
        }
    }

    @Test fun rejectedIntersectionsStayAbsentUnlessIndependentlyTagged() {
        val axes = listOf("dance", "calm", "electronic", "sound_electronic")
        val json = payload(axes, listOf("g.electronic", "calm"))
        val tags = HomeWheelRanking.mixTags(json)
        assertTrue(tags.containsAll(axes + NamedWaveMix.available.keys))
        for (mood in listOf("dance", "calm")) {
            val key = "mue:$mood+genre:electronic"
            assertFalse(key in tags)
            assertFalse(WheelSelection(key, listOf(row(json))).contains("ref"))
            val oneField = payload(axes, fields = """{"genres":["Electronic"]}""")
            assertFalse(key in HomeWheelRanking.mixTags(oneField))
            val both = payload(axes, fields = """{"genres":["Electronic"],"moods":["$mood"]}""")
            assertTrue(key in HomeWheelRanking.mixTags(both))
        }
        for (key in NamedWaveMix.available.keys) {
            assertTrue(WheelSelection(key, listOf(row(json))).contains("ref"))
        }
        val metadata = requireNotNull(HomeWheelRanking.metadata(json))
        assertTrue(metadata.moods().isEmpty() && metadata.genres().isEmpty())
    }

    @Test fun userAndLockedFieldsIndependentlyOverrideOnlyTheirOwnAxes() {
        val axes = listOf("rock", "running", "focus")
        fun tags(proof: String) = HomeWheelRanking.mixTags(payload(axes, listOf(pair),
            fields = """{"genres":null,"moods":null}""", proof = proof))
        assertEquals(setOf("rock"), tags("""{"moods":{"source":"USER"}}"""))
        assertEquals(setOf("running", "focus", NamedWaveMix.Reading.key), tags("""{"genres":{"locked":true}}"""))
        assertTrue(tags("""{"genres":{"source":"USER"},"moods":{"locked":true}}""").isEmpty())
        assertTrue("mue:$pair" in tags("""{"genres":{"source":"EMBEDDED","source_id":"local-file"}}"""))
    }

    @Test fun staleRecordingAndMalformedLabelsNeverReplaceOrdinaryFields() {
        val json = payload(listOf("aggressive", "running", "rock", "focus"), listOf(pair, triple),
            fields = """{"genres":["Jazz"]}""")
        for (current in listOf(null, variant)) {
            val stale = row(json, current)
            assertEquals(setOf("jazz"), HomeWheelRanking.mixTags(requireNotNull(WheelCard.read(stale))))
            assertFalse(WheelSelection(NamedWaveMix.Reading.key, listOf(stale)).contains("ref"))
        }
        for (bad in listOf(json.replace(recording, "bad"), json.replace(variant, "bad"),
            json.replace("\"waves\"", "\"missing\""))) {
            assertEquals(setOf("jazz"), HomeWheelRanking.mixTags(bad))
        }
        val foreign = payload(listOf("tag:invented", "rock", "running"), listOf("invented", "mue:$pair"))
        assertEquals(setOf("rock", "running"), HomeWheelRanking.mixTags(foreign))
    }
}
