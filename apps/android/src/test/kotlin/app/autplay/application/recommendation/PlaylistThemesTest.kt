package app.autplay.application.recommendation

import app.autplay.data.local.dao.PlaylistWaveMember
import app.autplay.data.local.entity.WaveSuitabilityEntity
import app.autplay.data.local.entity.WaveFit
import org.junit.Assert.*
import org.junit.Test

class PlaylistThemesTest {
    private val index = PlaylistThemes.Index(emptyMap())

    @Test fun everyAxisHasLocalizedNamesAndAllOfItsNeighborsArePlayable() {
        val genres = mapOf("rock" to "рок", "pop" to "поп", "electronic" to "электроника",
            "jazz" to "джаз", "classical" to "классика", "hip_hop" to "хип-хоп",
            "tag:metal" to "метал", "tag:folk" to "фолк", "tag:country" to "кантри",
            "tag:reggae" to "регги", "tag:r&b" to "ритм-энд-блюз", "tag:blues" to "блюз",
            "tag:latin" to "латина", "tag:ambient" to "эмбиент")
        assertEquals(PulsePalette.genres, genres.keys.map(PulsePalette::key).toSet())
        val themes = genres.keys + PulsePalette.moods + PulsePalette.activities + WaveActivities.vocabulary().keys
        for (id in themes) {
            val ru = genres[id] ?: PlaylistThemes.label(id, true) ?: if (id == "evening") "вечер" else error(id)
            val en = PlaylistThemes.label(id, false) ?: id.removePrefix("tag:")
            assertEquals(ru, setOf(id), index.direct("Моё / $ru — 2026"))
            assertEquals(en, setOf(id), index.direct(en.uppercase()))
            val weights = index.weights(ru)
            val peers = PlaylistThemes.neighbors.getValue(id)
            assertTrue(id, peers.isNotEmpty())
            assertEquals(id, peers + id, weights.keys)
            assertEquals(1.0, weights.getValue(id), 0.0)
            for (peer in peers) {
                assertTrue(peer, PlaylistThemes.supported(peer))
                assertTrue(peer, id in PlaylistThemes.neighbors.getValue(peer))
                assertTrue(peer, weights.getValue(peer) in 0.01..0.99)
            }
        }
        assertTrue(HomeWheelRanking.ring(11, playable = themes).containsAll(themes))
        val names = PlaylistThemes.searchNames(themes)
        assertTrue("melancholy" in WaveActivities.search("меланхолия", names))
        assertTrue("sport" in WaveActivities.search("спорт", names))
        assertEquals(listOf("workout"), WaveActivities.search("для подхода", names))
        assertEquals(listOf("workout", "running"), WaveActivities.search("тренировка", names))
    }

    @Test fun primaryPulseLabelsRoundTripWithoutInventingIntersections() {
        for (id in MueWheel.axes) for (ru in listOf(true, false)) {
            val title = requireNotNull(PlaylistThemes.label(id, ru)) { id }
            assertEquals(title, setOf(id), index.direct(title))
            assertTrue(id in WaveActivities.search(title, PlaylistThemes.searchNames(MueWheel.axes)))
        }
        assertEquals(setOf("electronic"), index.direct("Electronic"))
        assertEquals(setOf("sound_electronic"), index.direct("Электронное звучание"))
        for (ru in listOf(true, false)) for (id in listOf("dance", "tag:dance")) {
            assertEquals(setOf(id), index.direct(requireNotNull(PlaylistThemes.label(id, ru))))
        }
        assertTrue(index.weights("Рок для бега").keys.none { it in MueWheel.branches })
    }

    @Test fun exactCategoryWinsAndLongestPhraseConsumesOnlyItsOwnWords() {
        assertEquals(setOf("workout"), index.direct("Тренировка"))
        assertEquals(setOf("sport"), index.direct("спорт"))
        assertEquals(setOf("workout"), index.direct("Для подхода"))
        assertEquals(setOf("tag:punk rock", "running"), index.direct("панк-РОК / для_бега"))
        assertEquals(setOf("tag:drum and bass", "workout"), index.direct("Drum & Bass + GYM"))
        assertEquals(setOf("fun"), index.direct("веселое"))
        for (name in listOf("Не для бега", "без рока", "NO WORKOUT", "Любимое", "срок", "пробег", "")) {
            assertTrue(name, index.weights(name).isEmpty())
        }
    }

    @Test fun ampersandSeparatesThemesAndNegationsButPreservesGenrePhrases() {
        assertEquals(setOf("rock", "jazz"), index.direct("Рок&джаз"))
        for (title in listOf("Рок&не для бега", "rock＆without workout", "Jazz&not running")) {
            assertTrue(title, index.weights(title).isEmpty())
        }
        assertEquals(setOf("tag:r&b"), index.direct("R&B"))
        assertEquals(index.direct("R&B"), index.direct("R & B"))
        assertEquals(setOf("tag:drum and bass"), index.direct("Drum&Bass"))
    }

    @Test fun simultaneousThemesDoNotCascadeOrCountSharedNeighborsTwice() {
        val combined = index.weights("Рок для бега")
        assertEquals(setOf("running", "rock"), combined.filterValues { it == 1.0 }.keys)
        assertTrue(combined.keys.containsAll(setOf("tag:metal", "tag:punk", "tag:blues", "tag:alternative rock",
            "sport", "workout", "energy")))
        assertFalse("jazz" in combined)
        assertEquals(index.weights("Тренировка")["energy"], index.weights("Спорт / тренировка / бег")["energy"])
        assertTrue(index.weights("Перед сном").keys.containsAll(setOf("sleep", "calm", "meditation")))
        assertTrue(index.weights("Меланхолия").keys.containsAll(setOf("sad", "dreamy")))
    }

    @Test fun onlyPairedExplicitAnswersAdjustExistingConnections() {
        val answers = listOf("workout", "running", "sleep", "sport").map {
            WaveSuitabilityEntity("owner", "song", it, if (it != "sport") WaveFit.STRONG else WaveFit.NO)
        }
        val base = index.weights("Тренировка")
        val adjusted = PlaylistThemes.Index(emptyMap(), answers).weights("Тренировка")
        assertEquals(base.keys, adjusted.keys)
        assertFalse("sleep" in adjusted)
        assertTrue(adjusted.getValue("running") > base.getValue("running"))
        assertTrue(adjusted.getValue("sport") < base.getValue("sport"))
        assertEquals(base["workout"], adjusted["workout"])
        assertEquals(base["energy"], adjusted["energy"])
    }

    @Test fun aRejectedIntersectionLeavesTheParentAndItsNeighborsAlone() {
        val pair = "mue:aggressive+running"
        val answer = WaveSuitabilityEntity("owner", "song", pair, WaveFit.NO)
        val members = listOf(PlaylistWaveMember("gym", "song"))
        val lists = mapOf("gym" to index.weights("Тренировка"))
        val rejected = PlaylistWaveWeights.combine(lists, members, listOf(answer))
        assertTrue(rejected.rejects("song", pair))
        assertFalse(rejected.rejects("song", "running"))
        assertEquals(lists.getValue("gym"), rejected.byTrack.getValue("song"))
        val corrected = PlaylistWaveWeights.combine(lists, members, listOf(answer.copy(choice = WaveFit.STRONG)))
        assertEquals(1.25, corrected.forTheme(pair).getValue("song"), 0.0)
        assertFalse(corrected.rejects("song", pair))
    }

    @Test fun aPositiveTripleSupportsItsRegisteredParentsButCannotOverrideAVeto() {
        val triple = "mue:aggressive+running+genre:rock"
        val pair = "mue:aggressive+running"
        val yes = WaveSuitabilityEntity("owner", "song", triple, WaveFit.STRONG)
        val no = yes.copy(theme = pair, choice = WaveFit.NO)
        for (answers in listOf(listOf(yes, no), listOf(no, yes))) {
            val personal = PlaylistWaveWeights.combine(emptyMap(), emptyList(), answers)
            val expected = setOf("aggressive", "running", "rock", "mue:aggressive+genre:rock", "mue:running+genre:rock", triple)
            assertEquals(expected, personal.byTrack.getValue("song").keys)
            assertTrue(expected.all { personal.marks("song", it) })
            assertFalse(personal.marks("song", pair))
            assertFalse(personal.marks("song", "sport"))
        }
        val tags = index.matches("Панк-рок")
        assertEquals(setOf("tag:punk rock", "rock"), tags.direct)
        assertTrue("tag:metal" in tags.weights && "tag:metal" !in tags.direct)
    }

    @Test fun ownerGenresOnlyExtendTheirOwnDictionaryAndObservedPairsAreStronger() {
        val owner = PlaylistThemes.Index(mapOf("tag:space rock" to mapOf("tag:ambient" to 3.0),
            "tag:post rock" to emptyMap(), "tag:chillwave" to emptyMap()))
        assertTrue(index.direct("Chillwave").isEmpty())
        assertEquals(setOf("tag:chillwave"), owner.direct("Chillwave"))
        val weights = owner.weights("Space rock")
        assertEquals(1.0, weights.getValue("tag:space rock"), 0.0)
        assertTrue(weights.getValue("rock") > weights.getValue("tag:ambient"))
        assertTrue(weights.getValue("tag:ambient") > weights.getValue("tag:metal"))
        assertTrue("tag:post rock" in weights)
        assertFalse("meditation" in weights)
    }

    @Test fun duplicateSourcesUseMaximumAndRemovalRevealsTheRemainingSource() {
        val lists = mapOf("gym" to index.weights("Тренировка"), "run" to index.weights("Для бега"))
        val a = PlaylistWaveMember("gym", "a")
        val b = PlaylistWaveMember("gym", "b")
        val run = PlaylistWaveMember("run", "b")
        fun running(vararg rows: PlaylistWaveMember) =
            PlaylistWaveWeights.combine(lists, rows.toList()).forTheme("running")
        val both = running(a, b, run, b, run)
        assertEquals(1.0, both.getValue("b"), 0.0)
        assertTrue(both.getValue("a") < both.getValue("b"))
        val selection = WheelSelection("running", emptyList(), both)
        assertEquals(listOf("b", "a"), selection.order(listOf("a", "b", "c").filter(selection::contains)))
        assertEquals(both["a"], running(b)["b"])
        assertTrue(running().isEmpty())
    }
}
