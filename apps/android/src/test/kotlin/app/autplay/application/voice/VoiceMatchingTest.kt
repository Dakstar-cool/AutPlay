package app.autplay.application.voice

import app.autplay.application.playback.QueueEditFailure
import app.autplay.application.playback.QueueEditGuard
import app.autplay.application.recommendation.HomeWheelTags
import app.autplay.voice.LibraryChoice
import app.autplay.voice.LibraryMatches
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class VoiceMatchingTest {
    @Test fun creditAliasesRetainTheArtistAndTheFavoritesFilter() {
        val query = VoiceParser.parse("Включи любимые песни Короля и Шута") as VoiceIntent.Find
        assertEquals(VoiceIntent.Kind.Favorites, query.kind)
        for (spelling in listOf(query.query, "КиШ", "Король и Шут", "Королём и Шутом")) {
            assertEquals(0, VoiceNames.rank(spelling, "Король и Шут", artist = true))
        }
        assertNull(VoiceNames.rank(query.query, "Шут", artist = true))
        assertEquals(2, VoiceNames.rank("кино", "Kino", artist = true))
        assertEquals(1, VoiceNames.rank("Наутилуса", "Наутилус", artist = true))
    }

    @Test fun onlyOneExactAndCompleteMatchCanStartWithoutAChoice() {
        val item = LibraryChoice(VoiceIntent.Kind.Track, "a", "Трек", 0)
        assertEquals(item, LibraryMatches(listOf(item), false).automatic)
        assertNull(LibraryMatches(emptyList(), false).automatic)
        assertNull(LibraryMatches(listOf(item, item.copy(id = "b")), false).automatic)
        assertNull(LibraryMatches(listOf(item), true).automatic)
        assertNull(LibraryMatches(listOf(item.copy(score = 1)), false).automatic)
    }

    @Test fun originalGenreAndMoodOutrankGenreThenOnlyTheFamilyWithMood() {
        val punk = requireNotNull(HomeWheelTags.genre("панк-рок"))
        val rock = requireNotNull(HomeWheelTags.genre("Rock"))
        val seed = SimilarityTags.from(listOf("панк-рок", "grunge"), listOf("энергичный"))
        assertEquals(setOf(punk, "tag:grunge"), seed.genres)
        assertEquals(setOf("energy"), seed.moods)
        val candidates = listOf(
            SimilarityCandidate("only-family", SimilarityTags(setOf(rock), emptySet())),
            SimilarityCandidate("only-mood", SimilarityTags(setOf("jazz"), setOf("energy"))),
            SimilarityCandidate("family", SimilarityTags(setOf(rock), setOf("energy")), 1),
            SimilarityCandidate("genre", SimilarityTags(setOf(punk), setOf("calm")), 2),
            SimilarityCandidate("c", SimilarityTags(setOf(punk), setOf("energy")), 9),
            SimilarityCandidate("b", SimilarityTags(setOf(punk), setOf("energy")), 9),
            SimilarityCandidate("d", SimilarityTags(setOf(punk), setOf("energy")), 8),
            SimilarityCandidate("all", seed),
        )
        assertEquals(listOf("all", "d", "b", "c", "genre", "family"), seed.rankSimilar(candidates))
        assertEquals(emptyList<String>(), SimilarityTags(emptySet(), emptySet()).rankSimilar(candidates))
    }

    @Test fun exactOccurrenceAndCompleteOrderMustSurviveConfirmation() {
        var live = true
        val order = listOf("first", "second", "third")
        val guard = QueueEditGuard("first", order) { live }
        guard.verify("first", order)
        assertThrows(QueueEditFailure::class.java) { guard.verify("second", order) }
        assertThrows(QueueEditFailure::class.java) { guard.verify("first", listOf("first", "third", "second")) }
        assertThrows(QueueEditFailure::class.java) { guard.verify("first", order + "tail") }
        live = false
        assertThrows(QueueEditFailure::class.java) { guard.verify("first", order) }
    }
}
