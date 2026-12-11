package app.autplay.application.recommendation

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeWheelRankingTest {
    @Test fun topThreeOccupyCenterAndItsTwoNeighborsWithoutLosingOtherChoices() {
        val morning = HomeWheelRanking.ring(8)
        assertEquals(listOf("energy", "running", "pop"), listOf(morning.first(), morning[1], morning.last()))
        val night = HomeWheelRanking.ring(23)
        assertEquals(listOf("sleep", "calm", "jazz"), listOf(night.first(), night[1], night.last()))
        val personal = HomeWheelRanking.ring(8, mapOf("rock" to 12.0, "jazz" to 5.0))
        assertEquals(listOf("rock", "jazz", "energy"), listOf(personal.first(), personal[1], personal.last()))
        assertEquals(morning.toSet(), personal.toSet())
        assertEquals(morning.size, personal.toSet().size)
    }
    @Test fun metadataKeysSurviveRestartsAndKeepDistinctSubgenres() {
        val deathcore = requireNotNull(HomeWheelTags.genre("Deathcore"))
        assertEquals(deathcore, HomeWheelTags.genre("  Дэткор "))
        val tripHop = requireNotNull(HomeWheelTags.genre("Trip‑Hop"))
        assertEquals(tripHop, HomeWheelTags.genre("трип хоп"))
        val keys = listOf(deathcore, tripHop, HomeWheelTags.genre("post rock"), HomeWheelTags.genre("rock"),
            HomeWheelTags.genre("R&B"), HomeWheelTags.genre("2-step"), HomeWheelTags.genre("竹樂")).filterNotNull()
        assertEquals(7, keys.toSet().size)
        for (genre in keys) {
            val wave = PersonalWaveSession.start("GENERAL", genre = genre)
            assertEquals(genre, PersonalWaveSession.restore(wave.queueContext(null), null)?.genre)
        }
        assertEquals(null, HomeWheelTags.genre("a|b"))
        assertEquals(null, HomeWheelTags.genre("unknown"))
        assertEquals(null, HomeWheelTags.genre("123"))
        assertEquals(true, deathcore in HomeWheelRanking.ring(12, playable = setOf(deathcore)))
        assertEquals(false, deathcore in HomeWheelRanking.ring(12))
        assertEquals(setOf(deathcore, "focus"), HomeWheelRanking.cardTags(
            """{"revision":1,"state":"READY","fields":{"genres":["дэткор","Deathcore"],"moods":["Focus"]}}"""))
    }

    @Test fun leadingGenreHasRelatedPlayableChoicesOnBothSides() {
        val playable = setOf("rock", "pop", "hip_hop", "tag:post rock", "tag:indie rock", "tag:alternative")
        val taste = HomeWheelTaste(mapOf("pop" to 12.0, "rock" to 30.0, "tag:indie rock" to 4.0))
        val ring = HomeWheelRanking.ring(3, playable = playable, taste = taste)
        assertEquals("rock", ring.first())
        assertEquals(setOf("tag:post rock", "tag:indie rock"), setOf(ring[1], ring.last()))
        assertEquals(ring.size, ring.distinct().size)
        val withoutRock = HomeWheelRanking.ring(3, playable = setOf("pop"), taste = taste)
        assertEquals("pop", withoutRock.first())
        val coTagged = HomeWheelTaste(mapOf("tag:chamber" to 10.0),
            mapOf("tag:chamber" to mapOf("tag:neofolk" to 2.0)))
        val independent = HomeWheelRanking.ring(3, playable = setOf("tag:chamber", "pop", "tag:neofolk"), taste = coTagged)
        assertEquals(listOf("tag:chamber", "tag:neofolk"), independent.take(2))
    }
}
