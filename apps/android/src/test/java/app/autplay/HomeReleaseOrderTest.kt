package app.autplay

import app.autplay.application.library.CoreLibraryEntrySummary
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.recommendation.releaseListeningTimes
import app.autplay.data.local.dao.ArtistListeningTotal
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeReleaseOrderTest {
    private fun release(id: String, artist: String, day: Int, mb: String = artist) =
        CoreReleaseSummary(id, id, artist, "2026-12-$day", mbid = id, artistMbid = mb)

    private fun track(id: String, artist: String) = CoreLibraryEntrySummary(
        null, id, id, artist, 10, "LOCAL", false, false, loved = true, serverProfileId = "owner",
        serverRecordingId = id,
    )

    @Test fun likesAreUniqueByRecordingAndPerArtistAcrossTheCurrentProfile() {
        val one = track("1", "Amber feat. Pine")
        val rows = listOf(one, one.copy(localUserTrackRefId = "alias"), track("2", "AMBER"),
            track("3", "Pine").copy(removed = true), track("4", "Pine").copy(loved = false),
            track("5", "Amber").copy(serverProfileId = "other"))
        assertEquals(mapOf("amber" to 2, "pine" to 1), releaseLikes("owner", rows))
        assertEquals(emptyMap<String, Int>(), releaseLikes("different", rows))
    }

    @Test fun heartsThenDistinctLikesThenListeningTimeAndNewestFirstWithinEachArtist() {
        val cards = listOf(release("oak", "Oak", 29), release("pine-a", "Pine", 24),
            release("amber", "Amber", 26), release("pine-b", "Pine", 27), release("river", "River", 28))
        val taste = ReleaseTaste(setOf("mb:Pine"),
            mapOf("amber" to 3, "oak" to 1, "river" to 1),
            releaseListeningTimes(listOf(ArtistListeningTotal("Oak", 40_000L),
                ArtistListeningTotal("river", 35_000L), ArtistListeningTotal("River", 7_000L))))
        for (input in listOf(cards, cards.reversed())) {
            val result = orderReleases(input, input, taste)
            assertEquals(listOf("pine-b", "pine-a", "amber", "river", "oak"), result.map { it.stableId })
            assertEquals(listOf(0, 0, 1, 2, 3), result.map { it.artistRank })
        }
    }

    @Test fun verifiedArtistHeartsSurviveVaultAliasesAndDoNotLeakAcrossNamesakes() {
        val liked = release("album", "North", 25, "one").copy(libraryArtistId = "local")
        val other = release("other", "North", 29, "two")
        val third = release("third", "South", 28)
        val recent = listOf(other, third, liked, liked.copy(artistMbid = "guest", libraryArtistId = null))
        val cards = listOf(other, third, liked.copy(stableId = "saved", artistName = "Local label", artistMbid = null))
        for (heart in listOf("mb:one", "mb:guest", "local")) {
            val result = orderReleases(cards, recent, ReleaseTaste(setOf(heart), mapOf("north" to 40, "south" to 1)))
            assertEquals(listOf("saved", "third", "other"), result.map { it.stableId })
        }
    }

    @Test fun withoutSignalsGroupsUseTheNewestDateAndNoCandidatesAreLost() {
        val cards = listOf(release("older", "Pine", 24), release("first", "Pine", 29),
            release("second", "Oak", 27))
        val result = orderReleases(cards, cards, ReleaseTaste())
        assertEquals(listOf("first", "older", "second"), result.map { it.stableId })
        assertEquals(3, result.map { it.stableId }.distinct().size)
    }

    @Test fun collaborationsCanUseTheBestCreditAndTagsUseTheSamePunctuationAsTheLibrary() {
        val cards = listOf(release("oak", "Oak", 29),
            release("feat", "Amber feat. Pine", 25, "amber"), release("a", "One–Two", 24))
        val taste = ReleaseTaste(setOf(releaseHeartKey("tag:one—two")), mapOf("pine" to 3))
        assertEquals(listOf("a", "feat", "oak"), orderReleases(cards, cards, taste).map { it.stableId })
    }

    @Test fun namesakesWithoutVaultTracksStillPreventAmbiguousMatchesAndDatesHaveStableTies() {
        val cards = listOf(release("oak", "Oak", 29), release("z", "Pine", 24), release("a", "Pine", 24))
        val sources = cards + release("unavailable", "Pine", 27, "another")
        for (input in listOf(cards, cards.reversed())) {
            assertEquals(listOf("oak", "a", "z"),
                orderReleases(input, sources, ReleaseTaste(likes = mapOf("pine" to 9))).map { it.stableId })
        }
    }
}
