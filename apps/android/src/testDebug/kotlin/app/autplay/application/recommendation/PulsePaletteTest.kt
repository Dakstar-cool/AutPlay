package app.autplay.application.recommendation

import app.autplay.data.local.entity.TrackMetadataEntity
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PulsePaletteTest {
    @get:Rule val folder = TemporaryFolder()

    private fun card(fields: String, more: String = "") = requireNotNull(HomeWheelRanking.metadata(
        """{"revision":7,"state":"READY","fields":{$fields}$more}"""))

    private val peak = listOf("happy", "dance", "genre:rock")
    private val mean = listOf("calm", "sleep", "genre:hip_hop")
    private fun evidence(hits: List<Int>, agreed: Boolean = true, baseline: List<Int> = List(7) { 1 }) =
        PulseEvidence(7, 42, peak, mean, agreed, hits, baseline)

    @Test fun explicitGenreWinsAndSupportIsRecountedForTheRemainingPair() {
        val album = card(""""genres":["synthpop"]""")
        val scored = evidence(listOf(4, 4, 3, 3, 2, 2, 1))
        assertTrue("happy+dance+genre:pop" in PulsePalette.labels(album, scored))
        assertTrue(PulsePalette.labels(album, scored).none { "genre:rock" in it })
        val noGenre = card("")
        assertTrue("calm+sleep+genre:hip_hop" in PulsePalette.labels(noGenre, scored))
        assertTrue("happy+dance" in PulsePalette.labels(noGenre, scored))
        assertTrue(PulsePalette.labels(card(""""genres":null"""), scored).none { "genre:" in it })
        assertTrue(PulsePalette.labels(card(""""genres":["rock","pop"]"""), scored).none { "genre:" in it })
    }

    @Test fun aPairNeedsJointEvidenceEvenWhenBothAxesWinOften() {
        val song = card(""""genres":["hip-hop"]""")
        val disjoint = evidence(listOf(7, 7, 1, 3, 1, 1, 1), baseline = listOf(4, 4, 0, 3, 1, 1, 0))
        assertFalse(PulsePalette.labels(song, disjoint).any { it.count { c -> c == '+' } == 2 })
        val peakDisputed = evidence(List(7) { 4 }, agreed = false)
        assertTrue("calm+sleep+genre:hip_hop" in PulsePalette.labels(song, peakDisputed))
        assertTrue("calm+sleep+genre:hip_hop" in PulsePalette.labels(song, evidence(List(7) { 2 })))
    }

    @Test fun explicitAliasesNeverCreatePlaybackTagsAndManualClearWins() {
        val more = ""","audio_moods_v1":["dream","meditative"]"""
        val fields = """"genres":["хип-хоп"],"moods":["dream","meditative"]"""
        val song = card(fields)
        val expected = "dreamy+meditation+genre:hip_hop"
        assertTrue(expected in PulsePalette.labels(song, null))
        assertEquals(setOf("hip_hop"), HomeWheelRanking.mixTags(song.payload.toString()))
        assertTrue(PulsePalette.labels(card(fields, more), null).isEmpty())
        assertTrue(expected in PulsePalette.labels(card(fields,
            more + ""","provenance":{"moods":{"source":"EMBEDDED"}}"""), null))
        assertTrue(PulsePalette.labels(card(""""genres":["pop"],"moods":null""",
            ""","provenance":{"moods":{"locked":true}}"""), evidence(List(7) { 4 })).isEmpty())
    }

    @Test fun sadAndHappyNeedExplicitEvidenceForNamedMixesAndArtwork() {
        for ((mood, other) in listOf("sad" to "happy", "happy" to "sad")) {
            val fields = """"genres":["rock"],"moods":["$mood"]"""
            val inferred = ""","audio_moods_v1":["$mood"]"""
            val automatic = card(fields, inferred)
            assertTrue(PulsePalette.labels(automatic, null).isEmpty())
            assertTrue(NamedWaveMix.explicitTags(automatic).isEmpty())

            val conflicting = listOf(other, "dance", "genre:pop")
            val scores = PulseEvidence(7, 42, conflicting, conflicting, true, List(7) { 4 }, List(7) { 4 })
            val manual = inferred + ""","provenance":{"moods":{"source":"USER","locked":true}}"""
            val chosen = card(fields, manual)
            assertEquals(setOf("$mood+genre:rock"), PulsePalette.labels(chosen, scores))
            assertEquals(setOf(mood), NamedWaveMix.explicitTags(chosen))
            for (clear in listOf("[]", "null")) {
                val cleared = card(""""genres":["rock"],"moods":$clear""", manual)
                assertTrue(PulsePalette.labels(cleared, scores).isEmpty())
                assertTrue(NamedWaveMix.explicitTags(cleared).isEmpty())
            }
        }
    }

    @Test fun snapshotRequiresCurrentScopeRevisionConsentAndExpiry() {
        val file = folder.newFile()
        val (header, line) = requireNotNull(javaClass.getResourceAsStream("/pulse-palette-v1.jsonl"))
            .bufferedReader().use { it.readLines() }
        fun read() = PulsePalette.read(file, "scope", 21)
        file.writeText("$header\n$line\n")
        val row = TrackMetadataEntity("p", "t", 7, "{}", null, 42)
        val labels = requireNotNull(read()).tracks.getValue("t")
        assertTrue(labels.matches(row))
        assertFalse(labels.matches(row.copy(revision = 8)))
        assertFalse(labels.matches(row.copy(updatedAtMs = 43)))
        assertEquals(peak, labels.choose(7))
        val song = card(""""genres":["synthpop"]""")
        assertTrue("happy+dance+genre:pop" in PulsePalette.labels(song, labels))
        file.writeText(header + "\n" + line.replace("3,3,3,3,3,3,3", "2,2,2,2,2,2,2"))
        val short = requireNotNull(read()).tracks.getValue("t")
        assertTrue("calm+sleep+genre:pop" in PulsePalette.labels(song, short))
        file.writeText(header + "\n" + line.replace("3,3,3,3,3,3,3", "3,3,1,3,3,3,3"))
        assertNull(read())
        file.writeText("$header\n$line\n")
        assertNull(PulsePalette.read(file, "other", 21))
        assertNull(PulsePalette.read(file, "scope", 40))
        assertNull(PulsePalette.read(file, "scope", 19))
        file.writeText(header.replace("true", "false") + "\n$line")
        assertNull(read())
        file.writeText("$header\n$line\n$line")
        assertNull(read())
        file.writeText("$header\n{}")
        assertNull(read())
        file.delete()
        assertNull(read())
    }
}
