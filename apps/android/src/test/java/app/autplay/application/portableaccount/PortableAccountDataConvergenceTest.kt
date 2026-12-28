package app.autplay.application.portableaccount

import app.autplay.data.local.PortableLocalListeningRow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PortableAccountDataConvergenceTest {
    @Test fun onlyExplicitPreferencesAreCapturedLocallyAndLegacyTastesStillRoundTrip() {
        assertTrue("PREFERENCE" in PortableAccountDataRepository.localKinds)
        assertFalse("TASTE" in PortableAccountDataRepository.localKinds)
        assertTrue("tastes" in PortableAccountDataCodec.sources)
        for ((index, interaction) in listOf("LIKE", "DISLIKE", "SKIP", "COMPLETE", "EXCLUDE").withIndex()) {
            val original = PortableDataRecord(id(30 + index), "TASTE", buildJsonObject {
                put("version", 1); put("updated_at_ms", 7); put("track_key", id(20))
                put("interaction", interaction); put("weight", if (interaction == "LIKE") 1000 else -1000)
            })
            val imported = PortableAccountDataCodec.decode(original.wire())
            assertEquals(original, imported)
            assertEquals(original, PortableAccountDataCodec.merge(original, imported))
        }
    }

    @Test fun activitySurvivesLegacyAliasesButNeverOverridesAnExclusion() {
        val row = PortableLocalListeningRow(id(10), id(20), id(30), null, null, null, 1, 1000, null,
            false, "WAVE", "GENERAL", 1001, "sleep", id(31), 7, "MANUAL_NEXT")
        val codec = PortableAccountDataCodec
        for (category in listOf("mix_groove_one", "mix_reading_one")) {
            val mix = codec.listening(row.copy(waveActivityId = category))
            val relay = codec.listening(row.copy(waveActivityId = null, eventId = id(20)))
            assertEquals(category, mix.document.getValue("wave_activity").jsonObject.getValue("id").jsonPrimitive.content)
            assertEquals(mix, codec.merge(relay, mix))
            assertEquals(mix, codec.merge(mix, relay))
        }
        val wave = codec.listening(row)
        val old = codec.listening(row.copy(waveActivityId = null, eventId = id(20)))
        assertTrue("wave_activity" in wave.document)
        assertEquals(wave, codec.merge(old, wave))
        assertEquals(wave, codec.merge(wave, old))
        val private = codec.listening(row.copy(excluded = true))
        assertFalse("wave_activity" in private.document)
        assertEquals(private, codec.merge(wave, private))
        assertEquals(private, codec.merge(private, wave))
        assertTrue(runCatching { codec.merge(wave, codec.listening(row.copy(waveEndReason = "AUTO"))) }.isFailure)
    }

    @Test fun twoServerCopiesAbsorbRepeatedRoundtripsWithStableHashAndAllAliases() {
        val a = listening(id(10), id(20), id(50), "Zulu", "\uE000", 60000, "SEARCH", "SLEEP", false, 300, listOf("\uE000", "Jazz"))
        val b = listening(id(20), id(30), id(40), "Alpha", "😀", 90000, "ORGANIC", "GENERAL", true, 200, listOf("😀", "Ambient"))
        val merged = PortableAccountDataCodec.merge(a, b)
        val expectedHash = PortableAccountDataCodec.hash(merged.document)
        assertEquals(expectedHash, PortableAccountDataCodec.hash(PortableAccountDataCodec.merge(b, a).document))
        var current = merged
        listOf(a, b, a, b, merged).forEach { remote ->
            current = PortableAccountDataCodec.merge(current, remote)
            assertEquals(expectedHash, PortableAccountDataCodec.hash(current.document))
        }
        assertEquals(listOf(id(10), id(20), id(30)), current.document["event_ids"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("Alpha", current.document["title"]!!.jsonPrimitive.content)
        assertEquals("\uE000", current.document["artist"]!!.jsonPrimitive.content)
        assertEquals(60000L, current.document["duration_ms"]!!.jsonPrimitive.long)
        assertEquals("GENERAL", current.document["context"]!!.jsonPrimitive.content)
        assertEquals("ORGANIC", current.document["event_origin"]!!.jsonPrimitive.content)
        assertEquals(id(40), current.document["track_key"]!!.jsonPrimitive.content)
        assertTrue(current.document["excluded_from_taste"]!!.jsonPrimitive.boolean)
        // Native legacy playlist limit and Unicode code-point length match Python validation.
        val playlist = PortableAccountDataCodec.checked(id(60), "PLAYLIST", buildJsonObject {
            put("version", 1); put("updated_at_ms", 0); put("name", "😀".repeat(500)); put("description", JsonNull); put("deleted", false)
        })
        assertEquals(500, playlist.document["name"]!!.jsonPrimitive.content.codePointCount(0, 1000))
    }

    @Test fun legacyPreferenceEditsKeepTheOriginalLikeAndUnlikeClearsIt() {
        fun preference(time: Long, state: String = "LIKED", likedAt: Long? = null) =
            PortableAccountDataCodec.checked(id(10), "PREFERENCE", buildJsonObject {
                put("version", 1); put("updated_at_ms", time); put("track_key", id(20))
                put("title", "Favorite"); put("artist", JsonNull); put("rating", JsonNull)
                put("preference", state); put("excluded_from_taste", time > 10)
                likedAt?.let { put("liked_at_ms", it) }
            })
        val original = preference(10, likedAt = 3)
        val edit = preference(20)
        val expected = preference(20, likedAt = 3)
        assertEquals(expected, PortableAccountDataCodec.merge(original, edit))
        assertEquals(expected, PortableAccountDataCodec.merge(edit, original))
        assertEquals(expected, PortableAccountDataCodec.merge(expected, edit))
        val removed = preference(30, "NEUTRAL")
        assertEquals(removed, PortableAccountDataCodec.merge(expected, removed))
        val again = preference(40, likedAt = 40)
        assertEquals(again, PortableAccountDataCodec.merge(removed, again))
        assertEquals(again, PortableAccountDataCodec.merge(again, original))
        assertTrue(runCatching { preference(40, "DISLIKED", 10) }.isFailure)
        assertTrue(runCatching { preference(40, likedAt = -1) }.isFailure)
    }

    private fun listening(event: String, alias: String, track: String, title: String, artist: String, duration: Long,
        origin: String, context: String, excluded: Boolean, updated: Long, genres: List<String>): PortableDataRecord {
        val base = PortableAccountDataCodec.listening(PortableLocalListeningRow(event, alias, track, title, artist, null, 1, 30000, duration, excluded, origin, context, updated))
        return PortableAccountDataCodec.checked(base.recordId, base.kind, JsonObject(base.document + ("genres" to JsonArray(genres.map(::JsonPrimitive)))))
    }
    private fun id(number: Int): String = "00000000-0000-0000-0000-%012d".format(number)
}
