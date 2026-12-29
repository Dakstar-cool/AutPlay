package app.autplay.ui

import app.autplay.application.server.InternetMusicCandidate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class VaultSearchRowsTest {
    private val song = CoreTrackUiItem("local", "Light", "Nova", durationMs = 180_000)
    private val source = InternetMusicCandidate("audio", "Light", "Nova", "Source", 180_000)
    private val state = SearchScreenUiState("Light", listOf(song), true, vaultAvailable = true)

    @Test fun morePagesKeepVisibleHitAndImmediatelyDropRevokedTargets() {
        val album = CoreCollectionUiItem("release", "Light", "Nova")
        val before = vaultAutoResults(state, listOf(album))
        val next = state.copy(results = listOf(song, song.copy(id = "alt", title = "Light live")),
            offlineTrackIds = setOf(song.id))
        val input = VaultRankInput(next.vaultAutoTracks(), emptyList(), emptyList())
        val retained = input.retain(before)
        assertEquals(song, (retained.best.single() as VaultAutoHit.Track).local)
        assertTrue((retained.best.single() as VaultAutoHit.Track).offline)
        assertTrue(retained.more.isEmpty())
        val reset = input.copy(tracks = emptyList()).retain(before)
        assertTrue(reset.best.isEmpty() && reset.more.isEmpty())
    }

    @Test fun playlistAddUsesTheSamePlayableCopyAsPlayOrPreparesItsVaultId() {
        val local = song.copy(recordingId = "r")
        val unavailable = VaultSearchUiItem("a", "Light", "Nova", "VAULT", "PENDING", false,
            localTrackId = song.id, recordingId = "r")
        val available = unavailable.copy(id = "b", playable = true, availability = "VAULT", localTrackId = "better")
        fun merged(copy: VaultSearchUiItem, offline: Set<String> = emptySet()) =
            mergeSearchTracks(listOf(local), listOf(unavailable, copy), offline = offline).single()
        val row = merged(available)
        var played: String? = null
        checkNotNull(row.play({ fail("Blocked local target") }, { played = it })).invoke()
        assertEquals("b", played)
        assertEquals("better", row.playlistTrackId)
        assertNull(merged(available.copy(localTrackId = null)).playlistTrackId)
        assertEquals(song.id, merged(available, setOf(song.id)).playlistTrackId)
    }

    @Test fun chosenProviderSurvivesAReorderedFinalPageButNotRemoval() {
        val second = source.copy(id = "b")
        val third = source.copy(id = "c")
        fun chosen(vararg candidates: InternetMusicCandidate) =
            mergeSearchTracks(emptyList(), emptyList(), candidates.toList()).single().source(listOf(second.searchKey()), emptySet())
        assertEquals(second, chosen(source, second))
        assertEquals(second, chosen(third, source, second))
        assertEquals(third, chosen(third, source))
        val other = third.copy(title = "Other")
        assertEquals(other, chosen(other, second.copy(title = "Other")))
        val complete = second.copy(actionSearchId = "final")
        assertEquals(complete, chosen(third, complete))
    }

    @Test fun delayedVaultResultCannotReplaceALaterLocalSelection() = runBlocking {
        for (result in listOf("earlier", null)) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val opened = mutableListOf<String>()
            val target = SearchPlaylistTarget(this)
            target.select(null, "old", {
                started.complete(Unit)
                withContext(NonCancellable) { release.await() }
                result
            }) { opened.add(it) }
            started.await()
            target.select("current", null, { error("Local track was already resolved") }) { opened.add(it) }
            release.complete(Unit)
            kotlinx.coroutines.yield()
            assertEquals(listOf("current"), opened)
        }
    }

    @Test fun exactLibraryHitKeepsBothActionsAheadOfWeakPrefixAndDoesNotDuplicate() {
        val prefix = song.copy(id = "alt", title = "Light (Live)")
        val mixed = state.copy(results = listOf(prefix, song))
        val rows = mergeSearchTracks(mixed.results, emptyList(), listOf(source.copy(id = "other", title = "Dark"), source))
        val ranked = vaultAutoResults(mixed, emptyList(), mixed.autoTracks(rows))
        val placed = ranked.placeTracks(rows, null)
        val first = placed.rows.best.single() as VaultAutoHit.Track
        assertEquals(song, first.local)
        assertEquals(prefix, (placed.rows.more.single() as VaultAutoHit.Track).local)
        assertEquals(mapOf(first.key to 1), placed.inline)
        val original = rows.filter { it.sources.isNotEmpty() }[placed.inline.getValue(first.key)]
        assertEquals(source, original.sources.single())
        var played: String? = null
        checkNotNull(original.play({ played = it }, null)).invoke()
        assertEquals("local", played)
    }

    @Test fun expandingVirtualArtistMovesTheProviderRowOnceAndCollapseReturnsIt() {
        val artist = state.copy(query = "Nova")
        val rows = mergeSearchTracks(artist.results, emptyList(), listOf(source))
        val ranked = vaultAutoResults(artist, emptyList(), artist.autoTracks(rows))
        val card = ranked.best.single() as VaultAutoHit.Collection
        val closed = ranked.placeTracks(rows, null)
        assertTrue(closed.inline.isEmpty())
        assertTrue(closed.rows.more.isEmpty())
        val expanded = ranked.placeTracks(rows, card.key)
        assertEquals(listOf(card, card.members.single()), expanded.rows.best)
        assertEquals(mapOf(card.members.single().key to 0), expanded.inline)
        assertTrue(expanded.rows.more.isEmpty())
        assertEquals(closed, ranked.placeTracks(rows, null))
    }

    @Test fun sourceDurationCanSplitAWeakMatchAndRestoreBothLibraryRows() {
        val other = song.copy(id = "other", durationMs = 182_000)
        val mixed = state.copy(results = listOf(song, other))
        assertEquals(1, mixed.vaultAutoTracks().size)
        val rows = mergeSearchTracks(mixed.results, emptyList(), listOf(source.copy(durationMs = 184_000)))
        val tracks = mixed.autoTracks(rows)
        assertEquals(listOf(song, other), tracks.map { it.local })
        val placed = vaultAutoResults(mixed, emptyList(), tracks).placeTracks(rows, null)
        assertTrue(placed.inline.isEmpty())
        assertEquals(tracks, placed.rows.best + placed.rows.more)
    }
}
