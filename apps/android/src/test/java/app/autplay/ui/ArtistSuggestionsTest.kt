package app.autplay.ui

import app.autplay.application.library.WelcomeArtist
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class ArtistSuggestionsTest {
    private fun cards(vararg ids: String) = ids.map { WelcomeArtist(it, it, "Track") }

    @Test fun portraitsAreOptionalAndDoNotChangeTheSelectionId() {
        val page = Json.parseToJsonElement("""{"artists":[
            {"id":"local","name":"One","track":"A","artist_mbid":"mb"},
            {"id":"legacy","name":"Two","track":"B"}
        ]}""").jsonObject
        val artists = WelcomeArtist.decode(page)
        assertEquals(listOf("local", "legacy"), artists.map { it.id })
        assertEquals("mb", artists.first().artistMbid)
        assertNull(artists.last().artistMbid)
    }

    @Test fun insertAfterWholeRowAndFilterDuplicateIdsIncludingWithinResponse() {
        val roots = cards("a", "b", "c", "d")
        val fresh = insertArtistSuggestions(roots, "b", cards("a", "e", "e", "f", "g", "h"), 3)
        assertEquals(cards("a", "b", "c", "e", "f", "g", "d"), fresh)
        assertSame(fresh, insertArtistSuggestions(fresh, "b", cards("g"), 3))
        assertSame(fresh, insertArtistSuggestions(fresh, "missing", cards("z"), 3))
    }

    @Test fun overlapRetriesOnlyTheStaleBranchWithCurrentIds() = runBlocking {
        val page = ArtistSuggestions(cards("a", "b", "c"))
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val requests = mutableListOf<List<String>>()
        val first = launch {
            page.expand("a", 3) { _, _, seen ->
                requests.add(seen)
                if (requests.size == 1) {
                    started.complete(Unit)
                    resume.await()
                    cards("d")
                } else cards("d", "e")
            }
        }
        started.await()
        page.expand("b", 3) { _, _, _ -> cards("d") }
        resume.complete(Unit)
        first.join()
        assertEquals(listOf(listOf("a", "b", "c"), listOf("a", "b", "c", "d")), requests)
        assertEquals(cards("a", "b", "c", "e", "d"), page.cards)
        assertFalse(page.expanding)
    }

    @Test fun emptyOrFailedResponseDoesNotSealBranchAndDepthIsNotLimitedToThree() = runBlocking {
        val page = ArtistSuggestions(cards("0"))
        page.expand("0", 3) { _, _, _ -> emptyList() }
        page.expand("0", 3) { _, _, _ -> error("offline") }
        assertEquals("0", page.retryId)
        for (index in 0..4) page.expand("$index", 3) { _, _, _ -> cards("${index + 1}") }
        assertEquals(cards("0", "1", "2", "3", "4", "5"), page.cards)
        assertNull(page.retryId)
    }

    @Test fun searchExpandsBothGridsWithoutSuggestingAlreadyVisibleArtists() = runBlocking {
        val main = ArtistSuggestions(cards("a", "b", "c"))
        val results = ArtistSuggestions(cards("c", "match", "other"))
        main.include(results.cards[1])
        var excluded = emptyList<String>()
        main.expand("match", 3, results) { _, _, seen ->
            excluded = seen
            cards("a", "other", "new", "new")
        }
        assertEquals(listOf("a", "b", "c", "match", "other"), excluded)
        assertEquals(cards("a", "b", "c", "match", "new"), main.cards)
        assertEquals(cards("c", "match", "other", "new"), results.cards)
        assertEquals("match", main.lastExpanded)
        assertEquals("match", results.lastExpanded)
    }

    @Test fun longSessionsKeepLateSelectionsInBoundedSavedState() {
        val page = ArtistSuggestions(List(800) { WelcomeArtist("$it", "Artist $it", "Song") })
        val restored = page.cardsForRestore(listOf("0", "450", "799")).map { it.id }
        assertEquals(350, restored.size)
        assertEquals("0", restored.first())
        assertEquals(listOf("450", "799"), restored.takeLast(2))
    }

    @Test fun deselectionCancelsThePendingBranch() = runBlocking {
        val page = ArtistSuggestions(cards("a"))
        val started = CompletableDeferred<Unit>()
        val request = launch {
            page.expand("a", 3) { _, _, _ ->
                started.complete(Unit)
                CompletableDeferred<List<WelcomeArtist>>().await()
            }
        }
        started.await()
        page.deselect("a")
        request.join()
        assertTrue(request.isCancelled)
        assertFalse(page.expanding)
        assertEquals(cards("a"), page.cards)
    }
}
