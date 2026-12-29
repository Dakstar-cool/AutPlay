package app.autplay.ui

import app.autplay.application.search.LibrarySearchKind
import app.autplay.ui.core.CoreProductSavedState
import app.autplay.ui.core.CoreProductUiState
import app.autplay.ui.core.initialLibrarySearchKind
import org.junit.Assert.*
import org.junit.Test

class VaultAutoResultsTest {
    private val artist = LibrarySearchKind.Artist
    private val track = LibrarySearchKind.Track
    private val album = LibrarySearchKind.Album
    private fun row(id: String, title: String, artist: String = "nebo7", album: String? = null) =
        VaultSearchUiItem(id, title, artist, "VAULT", "VAULT", true, album = album)

    private fun state(query: String, vararg rows: VaultSearchUiItem) =
        SearchScreenUiState(query, emptyList(), true, vaultAvailable = true, vaultSearched = true,
            vaultResults = rows.toList(), kind = LibrarySearchKind.All)

    private fun rank(state: SearchScreenUiState, vararg albums: CoreCollectionUiItem) =
        vaultAutoResults(state, albums.toList())

    @Test fun onlyVaultDefaultsToAutoAndManualSelectionSurvivesTypingAndRestore() {
        assertEquals(track, initialLibrarySearchKind(null))
        val defaults = initialLibrarySearchKind("profile")
        assertEquals(LibrarySearchCategory.Auto.field, defaults)
        assertEquals("all", defaults.wireValue)
        val holder = CoreProductUiState(CoreProductSavedState("first", searchKind = defaults))
        for (manual in listOf(artist, track, album)) {
            holder.searchKind = manual
            holder.query = "nebo7"
            assertEquals(manual, CoreProductSavedState.decode(holder.snapshot().encode())?.searchKind)
            assertEquals("nebo7", holder.query)
        }
        holder.searchKind = defaults
        assertEquals("nebo7", holder.query)
        val broad = state("nebo7", row("a", "One"))
        assertTrue(rank(broad.copy(vaultAvailable = false)).best.isEmpty())
        assertTrue(rank(broad.copy(kind = track)).best.isEmpty())
        assertTrue(rank(broad.copy(query = "   ")).best.isEmpty())
    }

    @Test fun exactArtistAppearsOnceAndOpensRealTargetWhenLocalDataArrives() {
        val early = state("  NEBO7 ", row("a", "One"), row("b", "Two", "Nebo7"), row("c", "nebo7 remix", "Other"))
        val first = rank(early)
        val credit = first.best.single() as VaultAutoHit.Collection
        assertEquals(artist, credit.kind)
        assertNull(credit.targetId)
        assertEquals(2, credit.members.size)
        val expanded = first.expand(credit.key)
        assertEquals(listOf(artist, track, track), expanded.best.map { it.kind })
        assertEquals(4, (expanded.best + expanded.more).map { it.key }.distinct().size)
        val local = CoreArtistUiItem("artist:1", "nebo7", null)
        val late = rank(early.copy(artistMatches = listOf(local, local)))
        assertEquals("artist:1", (late.best.single() as VaultAutoHit.Collection).targetId)
        assertTrue(late.more.none { it.kind == artist })
        assertEquals(late, late.expand(credit.key))
    }

    @Test fun combinedQueryBeatsPartialTitleAndWorksInEitherOrder() {
        val song = row("best", "Свет", "Группа Небо", "На юг")
        for (query in listOf("Группа НЕБО   свет", "Свет — Группа Небо", "Группа небо + Свет", "группа Небо све")) {
            val result = rank(state(query, row("other", "Свет", "Другие"), song))
            val hit = result.best.single() as VaultAutoHit.Track
            assertEquals(query, "best", hit.vault?.id)
        }
        val release = rank(state("группа небо На юг", song))
        assertEquals(album, release.best.single().kind)
        val target = CoreCollectionUiItem("release:1", "На юг", "Группа небо")
        val albums = vaultMatchingAlbums("На юг – Группа НЕБО", listOf(target, target.copy(id = "2", subtitle = "Other")))
        assertEquals(listOf(target), albums)
        val withAlbum = rank(state("группа небо На юг", song), target)
        assertEquals(target.id, (withAlbum.best.single() as VaultAutoHit.Collection).targetId)
    }

    @Test fun trackAndAlbumTiesRemainLabelledAndLinkedLocalTrackIsNotRepeated() {
        val linked = row("server", "Signal", album = "Signal").copy(localTrackId = "local")
        val results = state("signal", linked, row("second", "After", album = "Signal")).copy(
            results = listOf(CoreTrackUiItem("local", "Signal", "nebo7")),
            offlineTrackIds = setOf("local"))
        val localAlbum = CoreCollectionUiItem("edition", "Signal", "Nebo7")
        val ranked = rank(results, localAlbum)
        assertEquals(listOf(track, album), ranked.best.map { it.kind })
        assertEquals("local", (ranked.best.first() as VaultAutoHit.Track).local?.id)
        assertEquals("edition", (ranked.best.last() as VaultAutoHit.Collection).targetId)
        assertEquals("second", (ranked.more.single() as VaultAutoHit.Track).vault?.id)
        assertEquals(listOf(track, album), rank(results).best.map { it.kind })
    }

    @Test fun exactVaultPairWinsOnMergedRowAndKeepsItsPlaybackRoute() {
        val local = CoreTrackUiItem("phone", "Alternate", "Another", recordingId = "same", album = "Night")
        val vault = row("remote", "Light", album = "Day").copy(recordingId = "same")
        val search = state("nebo7 Light", row("partial", "Light (Live)"), vault).copy(results = listOf(local))
        val tracks = search.vaultAutoTracks()
        val ranked = vaultAutoResults(search, emptyList(), tracks)
        val best = ranked.best.single() as VaultAutoHit.Track
        assertSame(tracks.single { it.local == local }.row, best.row)
        assertEquals("search-result:phone", best.key)
        assertEquals(vault, best.vault)
        assertEquals("search-vault-result:partial", ranked.more.single().key)
        var played: String? = null
        best.row.play({ played = "local:$it" }, { played = "vault:$it" })?.invoke()
        assertEquals("vault:remote", played)

        for ((query, title) in listOf("nebo7 Day" to "Day", "nebo7" to "nebo7", "Another Night" to "Night")) {
            val collection = rank(search.copy(query = query)).best.single() as VaultAutoHit.Collection
            assertEquals(title, collection.title)
            assertTrue(best in collection.members)
        }
    }

    @Test fun partialLocalCreditCannotBorrowTheVaultArtist() {
        val local = CoreTrackUiItem("phone", "Light", null, album = "Night")
        val vault = row("remote", "Other", album = "Day").copy(localTrackId = local.id)
        val search = state("nebo7 Light", vault, row("real", "Light (Live)")).copy(results = listOf(local))
        assertEquals("search-vault-result:real", rank(search).best.single().key)
        val mixed = rank(search.copy(query = "nebo7 Night"))
        assertTrue((mixed.best + mixed.more).none { it.kind == album })
    }

    @Test fun exactEditionLeadsItsGroupAndAllEditionNamesSuppressVirtualDuplicates() {
        val deluxe = CoreCollectionUiItem("deluxe", "Light (Deluxe)", "nebo7", releaseGroup = "group")
        val standard = deluxe.copy(id = "standard", title = "Light")
        val search = state("Light", row("one", "One", album = deluxe.title), row("two", "Two", album = standard.title))
        val ranked = rank(search, deluxe, standard)
        val best = ranked.best.single() as VaultAutoHit.Collection
        assertEquals("standard", best.targetId)
        assertEquals("Light", best.title)
        assertEquals(listOf(standard, deluxe), best.searchAlbum?.editions?.map { it.library.single() })
        assertTrue(ranked.more.all { it.kind == track })
        val homonym = standard.copy(id = "other", releaseGroup = "other-group")
        val all = rank(search, deluxe, standard, homonym)
        assertEquals(listOf("standard", "other"), (all.best + all.more)
            .filterIsInstance<VaultAutoHit.Collection>().map { it.targetId })
    }

    @Test fun exactRouteLeadsWithinEditionAndMergedCreditsExpandOnlyOnce() {
        val first = CoreCollectionUiItem("first", "Light (Deluxe)", "nebo7", releaseMbid = "release")
        val second = first.copy(id = "second", title = "Light")
        val local = CoreTrackUiItem("phone", "Track", "nebo7", album = "Light")
        val vault = row("remote", "Track", "NEBO7", "LIGHT").copy(localTrackId = local.id)
        val search = state("Light", vault).copy(results = listOf(local))
        val best = rank(search, first, second).best.single() as VaultAutoHit.Collection
        assertEquals(listOf(second, first), best.searchAlbum?.editions?.single()?.library)
        for (query in listOf("Light", "nebo7")) {
            val ranked = rank(search.copy(query = query))
            val card = ranked.best.single() as VaultAutoHit.Collection
            assertEquals("search-result:phone", card.members.single().key)
            val expanded = ranked.expand(card.key)
            assertEquals(listOf(card, card.members.single()), expanded.best)
            assertTrue(expanded.more.isEmpty())
        }
    }

    @Test fun separateArtistIdentitiesAndSameNamedAlbumsByDifferentArtistsStayReachable() {
        val homonyms = state("Rose", row("one", "Song", "Rose")).copy(artistMatches = listOf(
            CoreArtistUiItem("x", "Rose", "DE"), CoreArtistUiItem("y", "Rose", "UK")))
        val people = rank(homonyms)
        assertEquals(setOf("x", "y"), (people.best + people.more).filterIsInstance<VaultAutoHit.Collection>()
            .map { it.targetId }.toSet())
        val albums = rank(state("Moon", row("a", "One", "A", "Moon"), row("b", "Two", "B", "Moon")))
        assertEquals(setOf("A", "B"), (albums.best + albums.more).filterIsInstance<VaultAutoHit.Collection>()
            .map { it.subtitle }.toSet())
    }

    @Test fun latePagesPromoteExactHitAndOldSonaWithoutAlbumKeepsPlaybackTarget() {
        val first = state("light", row("a", "Light (Live)"), row("b", "Light (Remix)"))
        val late = rank(first.copy(vaultResults = first.vaultResults + row("c", "Light")))
        assertEquals("c", (late.best.single() as VaultAutoHit.Track).vault?.id)
        assertEquals(2, late.more.size)
        assertEquals(listOf("a", "b"), first.vaultResults.map { it.id })
        assertEquals(emptyList<VaultAutoHit>(), rank(state("absent")).best)
    }

    @Test fun knownOfflineCopyOutranksUnavailableAndKeepsTheLocalAction() {
        val unavailable = row("missing", "Light").copy(playable = false, availability = "PENDING")
        val local = CoreTrackUiItem("downloaded", "Light", "nebo7")
        val results = state("Light", unavailable, unavailable.copy(id = "linked", localTrackId = local.id))
            .copy(results = listOf(local), offlineTrackIds = setOf(local.id))
        val preferred = rank(results).best.single() as VaultAutoHit.Track
        assertEquals(local.id, preferred.trackId)
        assertTrue(preferred.offline)
        assertTrue(preferred.serverLinked)
        assertEquals(false, preferred.serverPlayable)
        val onlyOther = vaultAutoResults(results, emptyList(), results.vaultAutoTracks().filter { it.local == null })
        assertEquals("missing", (onlyOther.best.single() as VaultAutoHit.Track).vault?.id)
        assertTrue(onlyOther.more.isEmpty())
    }
}
