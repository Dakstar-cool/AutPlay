package app.autplay.ui

import app.autplay.application.recommendation.HomeWheelMix
import app.autplay.application.recommendation.HomeWheelRanking
import app.autplay.application.recommendation.HomeWheelSuggestions
import app.autplay.application.recommendation.HomeWheelTaste
import app.autplay.application.recommendation.MueWheel
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.recommendation.PlaylistThemes
import app.autplay.application.recommendation.WaveActivities
import app.autplay.application.recommendation.WaveActivitySignal
import org.junit.Assert.*
import org.junit.Test

class MueWheelTest {
    private val aggressive = "aggressive"
    private val pair = "mue:aggressive+genre:rock"
    private val triple = "mue:aggressive+running+genre:rock"
    private fun mix(id: String) = HomeWheelMix(id, null, setOf("track1","track2"), durationMs = 3_600_000L)
    private val all = (MueWheel.axes + MueWheel.branches.keys).associateWith(::mix)

    @Test fun allPairAndTripleNamesAreSearchableWithoutRootsOrArtworkInBothLanguages() {
        val branches = all.filterKeys { it in MueWheel.branches }
        assertTrue(MueWheel.roots(12, HomeWheelSuggestions(mixes = branches)).isEmpty())
        val names = PlaylistThemes.searchNames(branches.keys)
        assertEquals(mapOf(2 to 40, 3 to 47), names.keys.groupingBy { MueWheel.branches.getValue(it).size }.eachCount())
        val playlists = PlaylistThemes.Index(emptyMap())
        for (russian in listOf(true, false)) {
            // Resolve every label and run the actual query before asking the UI to decode any signs.
            val titles = branches.keys.associateWith { id ->
                val title = requireNotNull(PlaylistThemes.label(id, russian)) { id }
                assertTrue(title.isNotBlank())
                assertTrue(title, id in WaveActivities.search(title.uppercase(), names))
                assertFalse(title, playlists.direct(title).any { it in MueWheel.branches })
                title
            }
            val art = loadPulseSigns(russian)
            for ((id, title) in titles) assertEquals(id, art.getValue(MueWheel.sign(id)).title, title)
        }
        assertEquals(setOf("rock"), playlists.direct("Heavy Rock"))
    }

    @Test fun eachChipOwnsBothSidesAcrossLocalesReorderingAndLevelChanges() {
        val ru = loadPulseSigns(true)
        val en = loadPulseSigns(false)
        fun contour(art: Map<String, PulseSign>, id: String): List<Float> {
            val peak = requireNotNull(art.getValue(MueWheel.sign(id)).peaks)
            return (-20..20).map { offset ->
                peak.height(offset).also { amplitude ->
                    if (offset in -5..5) assertEquals(0f, amplitude, 0f)
                    else assertTrue(amplitude in 1f..21f)
                }
            }
        }
        val shapes = all.keys.associateWith { contour(ru, it) }
        assertEquals(121, shapes.values.distinct().size)
        for (key in all.keys.reversed()) assertEquals(shapes.getValue(key), contour(en, key))
        assertTrue(shapes.getValue("workout").max() > 2 * shapes.getValue("sleep").max())
        assertEquals(shapes.getValue(pair), contour(en, MueWheel.level(pair, all).first()))
        assertEquals(shapes.getValue(triple), contour(en, MueWheel.children(pair, all).first { it == triple }))
    }

    @Test fun everyDirectionHasArtAndAllTriplesAreReachableFromAPlayablePair() {
        assertEquals(34, MueWheel.axes.size)
        assertEquals(99, MueWheel.directions.size)
        assertEquals(mapOf(1 to 12, 2 to 40, 3 to 47), MueWheel.directions.values.groupingBy { it.size }.eachCount())
        for (locale in listOf(true, false)) {
            val art = loadPulseSigns(locale)
            for (id in all.keys) assertTrue(id, !art[MueWheel.sign(id)]?.title.isNullOrBlank())
        }
        assertNotEquals(MueWheel.sign("electronic"), MueWheel.sign("sound_electronic"))
        val pairs = MueWheel.axes.flatMap { MueWheel.children(it,all) }.toSet()
        val triples = pairs.flatMap { MueWheel.children(it,all) }.toSet()
        assertEquals(MueWheel.branches.keys, pairs + triples)
        assertEquals(40, pairs.size)
        assertEquals(47, triples.size)
        assertTrue(MueWheel.children(triple, all).isEmpty())
        assertFalse(pair in MueWheel.children(aggressive, all - pair))
        assertEquals(aggressive, MueWheel.level(aggressive,all).first())
    }

    @Test fun aTrackMustMatchAllTermsAndItsQueueRestoresTheBranch() {
        val tags = HomeWheelRanking.mixTags(
            """{"revision":1,"state":"READY","fields":{"genres":["Rock"],"moods":["aggressive","running"]}}""")
        assertTrue(triple in tags && pair in tags && aggressive in tags)
        assertFalse(triple in MueWheel.matching(setOf("aggressive","rock")))
        for (id in MueWheel.branches.keys) {
            val queue = PersonalWaveSession.start("GENERAL", genre=id)
            assertEquals(id, PersonalWaveSession.restore(queue.queueContext(null),null)?.genre)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PersonalWaveSession.start("GENERAL",genre="mue:unknown+rock")
        }
    }

    @Test fun electronicSoundCannotStartAGenreWaveAndGenreNamesAreNotMoods() {
        fun tags(genres: String, moods: String) = HomeWheelRanking.mixTags(
            """{"revision":1,"state":"READY","fields":{"genres":[$genres],"moods":[$moods]}}""")
        val sound = tags("", "\"electronic\",\"dance\",\"calm\",\"rock\"")
        assertTrue("sound_electronic" in sound)
        assertFalse("electronic" in sound || "rock" in sound)
        assertTrue(sound.none { "genre:electronic" in it || "genre:rock" in it })
        val genre = tags("\"Electronic\"", "\"dance\",\"calm\"")
        assertTrue("electronic" in genre)
        assertFalse("sound_electronic" in genre)
        assertTrue("mue:dance+genre:electronic" in genre && "mue:calm+genre:electronic" in genre)
        val both = tags("\"Rock\",\"Electronic\"", "\"electronic\",\"running\"")
        assertTrue(both.containsAll(setOf("rock", "electronic", "sound_electronic",
            "mue:running+genre:rock", "mue:running+genre:electronic")))
        for ((key, terms) in MueWheel.branches) {
            assertEquals(key, key.removePrefix("mue:"), terms.joinToString("+") { MueWheel.sign(it) })
        }
    }

    @Test fun subwaveListensAreLocalAndSharedOnlyBetweenTheirOwnTags() {
        val wave = PersonalWaveSession.start("GENERAL", genre = triple)
        assertEquals(triple, WaveActivities.localCategoryOf(wave.queueContext(null)))
        val scores = MueWheel.byAxis(mapOf(triple to 6.0, "running" to 1.0, "genre_other" to 42.0))
        assertEquals(mapOf("running" to 3.0, "rock" to 2.0, "aggressive" to 2.0), scores)
        assertEquals("genre_other", WaveActivitySignal.fromLocal("WAVE",false,triple,wave.id.value,1,"AUTO")?.id)
        assertNull(WaveActivitySignal.fromLocal("WAVE",true,triple,wave.id.value,1,"AUTO"))
        assertNull(WaveActivitySignal.from("WAVE",false,triple,wave.id.value,1,"AUTO"))
        assertNull(WaveActivitySignal.fromLocal("WAVE",false,"mue:other",wave.id.value,1,"AUTO"))
        assertEquals("workout", WaveActivitySignal.fromLocal("WAVE",false,"workout",wave.id.value,1,"AUTO")?.id)
    }

    @Test fun namedMixesCompeteForTheSameTwelveSlotsWithoutCreatingExtraAxes() {
        val names = setOf("mix_groove_one", "mix_reading_one")
        val mixes = names.associateWith(::mix)
        val roots = MueWheel.roots(12, HomeWheelSuggestions(mixes = mixes))
        assertEquals(names, roots.toSet())
        for (key in names) assertTrue(MueWheel.children(key, all + mixes).isEmpty())
        assertTrue(MueWheel.roots(12, HomeWheelSuggestions(
            mixes = mixes.mapValues { it.value.copy(recordingCount = 1) })).isEmpty())
        val full = MueWheel.roots(12, HomeWheelSuggestions(names.associateWith { 1000.0 }, all + mixes))
        assertTrue(full.containsAll(names))
        assertEquals(12, full.distinct().size)
    }

    @Test fun rootsArePlayableSinglesAndTimeAndHistoryAreSeparateInputs() {
        val suggestions = HomeWheelSuggestions(mixes=all)
        assertTrue(MueWheel.roots(9, suggestions.copy(mixes=all.filterKeys { it in MueWheel.branches })).isEmpty())
        val small = all.filterKeys { it == "sleep" || it == "calm" || it in MueWheel.branches }
        assertEquals(listOf("sleep", "calm"), MueWheel.roots(23, suggestions.copy(mixes=small)))
        for (axis in MueWheel.axes) {
            val preference = HomeWheelTaste(activityScores = mapOf(axis to 12.0))
            assertEquals(axis, MueWheel.roots(11, suggestions.copy(taste=preference)).first())
        }
        for ((hour,lead) in listOf(6 to "wake_up", 12 to "focus", 18 to "workout", 23 to "sleep")) {
            val roots = MueWheel.roots(hour, suggestions)
            assertEquals(lead,roots.first())
            assertEquals(12, roots.size)
            assertEquals(roots.size, roots.distinct().size)
            assertTrue(roots.all { it in MueWheel.axes })
            assertFalse(roots.any { it in MueWheel.branches })
            val personal = MueWheel.roots(hour, suggestions.copy(
                taste=HomeWheelTaste(activityScores=mapOf("sad" to 2.0))))
            assertEquals("sad",personal.first())
            assertEquals(lead,personal[1])
            assertFalse(lead in MueWheel.roots(hour,suggestions.copy(mixes=all - lead)))
        }
    }
}
