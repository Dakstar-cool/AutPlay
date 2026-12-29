package app.autplay.ui

import app.autplay.application.server.InternetMetadataDiscoveryCodec
import app.autplay.application.server.InternetMetadataDiscoveryKind
import app.autplay.application.server.InternetMusicCandidate
import app.autplay.application.search.LibrarySearchKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SearchResultsTest {
    private val artist = CoreArtistUiItem("library", "Nebo7", null)
    private val sparse = card(1, "nebo7")
    private val described = card(2, "Nebo7", description = "russian abstract hip-hop artist")
    private val song = CoreTrackUiItem("local", "Song", "Artist", durationMs = 180_000, recordingId = "studio")
    private val vault = VaultSearchUiItem("entry", "Song", "Artist", "VAULT", "VAULT", true, "local",
        durationMs = 180_000, recordingId = "studio", serverTrackRefId = "remote")
    private val source = InternetMusicCandidate("audio", " song ", "ARTIST", "First", 181_000)

    @Test fun onlineAutoTiesKeepOneSourceRowOneArtistAndAllAlbumEditions() {
        val state = SearchScreenUiState("Song", emptyList(), true, vaultAvailable = true)
        val edition = card(10, "Song", credit = "Artist", group = "public")
        val deluxe = card(11, "Song (Deluxe)", credit = "Artist", group = "public")
        val catalog = InternetAutoCatalog(listOf(card(12, "Song")), listOf(deluxe, edition, edition))
        val rows = mergeSearchTracks(emptyList(), emptyList(), listOf(
            source.copy(id = "alt", title = "Song (Live)"), source, source.copy(id = "other", provider = "Second")))
        val keys = listOf("preview:live", "preview:studio")
        assertTrue(state.autoTracks(rows).isEmpty())
        val tracks = state.autoTracks(rows, keys)
        val ranked = vaultAutoResults(state, emptyList(), tracks, catalog)
        val placed = ranked.placeTracks(rows, null, keys)
        assertEquals(listOf(LibrarySearchKind.Artist, LibrarySearchKind.Track, LibrarySearchKind.Album),
            placed.rows.best.map { it.kind })
        assertEquals(mapOf("preview:studio" to 1), placed.inline)
        assertTrue(placed.rows.more.isEmpty())
        assertEquals(2, (placed.rows.best[1] as VaultAutoHit.Track).row.sources.size)
        assertEquals(listOf(edition, deluxe), (placed.rows.best.last() as VaultAutoHit.Collection)
            .searchAlbum?.editions?.map { it.catalog })
        val reset = VaultRankInput(emptyList(), emptyList(), emptyList()).retain(ranked)
        assertTrue(reset.best.isEmpty() && reset.more.isEmpty())
    }

    @Test fun onlineAutoRanksPairsAndDropsTheOldPreviewWhenTheFinalPageChanges() {
        val state = SearchScreenUiState("Artist — Song", emptyList(), true, vaultAvailable = true)
        val rows = mergeSearchTracks(emptyList(), emptyList(), listOf(source))
        val keys = listOf("preview:studio")
        val track = vaultAutoResults(state, emptyList(), state.autoTracks(rows, keys))
        assertEquals(keys, track.best.map { it.key })
        val final = state.autoTracks(rows, listOf("final:studio"))
        assertTrue(VaultRankInput(final, emptyList(), emptyList()).retain(track).best.isEmpty())
        val edition = card(10, "Song", credit = "Artist")
        for (query in listOf("Artist — Song", "Song + Artist")) {
            assertTrue(autoCatalogMatches(query, edition))
            val ranked = vaultAutoResults(state.copy(query = query), emptyList(),
                catalog = InternetAutoCatalog(albums = listOf(edition)))
            assertEquals(LibrarySearchKind.Album, ranked.best.single().kind)
        }
        assertFalse(autoCatalogMatches("Other — Song", edition))
    }

    @Test fun onlineAutoEnrichesExistingTargetsAndLeavesManualModesAlone() {
        val state = SearchScreenUiState("Nebo7", listOf(song.copy(artist = "Nebo7")), true,
            vaultAvailable = true, artistMatches = listOf(artist))
        val release = card(10, "Nebo7", credit = "Nebo7")
        val library = listOf(CoreCollectionUiItem("owned", "Nebo7", "Nebo7", releaseMbid = release.entityId))
        val catalog = InternetAutoCatalog(listOf(sparse, described), listOf(release))
        val result = vaultAutoResults(state, library, catalog = catalog)
        val hits = result.best.filterIsInstance<VaultAutoHit.Collection>()
        assertEquals(listOf("library", "owned"), hits.map { it.targetId })
        assertEquals(listOf(described, sparse), hits.first().searchArtist?.catalog)
        assertEquals(release, hits.last().searchAlbum?.first?.catalog)
        assertEquals(LibrarySearchKind.Track, result.more.single().kind)
        for (kind in listOf(LibrarySearchKind.Artist, LibrarySearchKind.Album, LibrarySearchKind.Track)) {
            assertTrue(vaultAutoResults(state.copy(kind = kind), library, catalog = catalog).best.isEmpty())
        }
    }

    @Test fun lateCatalogNamesCannotRemoveAnExpandedVaultCollection() {
        val candidate = vault.copy(title = "Other", artist = "Nebo7", album = "Night")
        val catalog = InternetAutoCatalog(listOf(described), listOf(card(12, "Night", credit = "Nebo7")))
        for (query in listOf("Nebo7", "Night")) {
            val state = SearchScreenUiState(query, emptyList(), true, vaultAvailable = true, vaultResults = listOf(candidate))
            val selected = vaultAutoResults(state, emptyList()).best.single() as VaultAutoHit.Collection
            val after = vaultAutoResults(state, emptyList(), catalog = catalog).expand(selected.key)
            val hits = after.best + after.more
            assertTrue(after.best.containsAll(listOf(selected) + selected.members))
            assertEquals(2, hits.filterIsInstance<VaultAutoHit.Collection>().size)
            assertEquals(selected.members.single(), hits[hits.indexOf(selected) + 1])
            assertEquals(candidate, hits.filterIsInstance<VaultAutoHit.Track>().single().vault)
            assertEquals(hits.size, hits.distinctBy { it.key }.size)
        }
    }

    @Test fun unsupportedDiscoveryCannotMasqueradeAsEmptyOrExposeAnAction() = runBlocking {
        val page = discoveryPage(20, "Nebo7")
        val unknown = InternetMetadataDiscoveryCodec.decode(JsonObject(page.rawPayload +
            ("contract_version" to JsonPrimitive("music-discovery-v2"))))
        assertFalse(unknown.knownActionsAllowed)
        val failed = internetAutoPage("Nebo7", InternetMetadataDiscoveryKind.ARTIST) { _, _ -> unknown }
        assertEquals("UNAVAILABLE", failed.error)
        assertTrue(failed.cards.isEmpty())
        val empty = internetAutoPage("Another", InternetMetadataDiscoveryKind.ARTIST) { _, _ -> page }
        assertNull(empty.error)
        assertTrue(empty.cards.isEmpty())
        val retry = internetAutoPage("Nebo7", InternetMetadataDiscoveryKind.ARTIST) { _, _ -> page }
        assertNull(retry.error)
        assertNotNull(retry.cards.single().browseTarget)
    }

    @Test fun onlineAutoKeepsFailureSeparateFromCancellation() = runBlocking {
        val failed = internetAutoPage("  Song ", InternetMetadataDiscoveryKind.ALBUM) { query, field ->
            assertEquals("Song", query)
            assertEquals(InternetMetadataDiscoveryKind.ALBUM, field)
            throw java.io.IOException("older server")
        }
        assertEquals("UNAVAILABLE", failed.error)
        assertTrue(failed.cards.isEmpty())
        val cancelled = CancellationException("changed query")
        try {
            internetAutoPage("Song", InternetMetadataDiscoveryKind.ARTIST) { _, _ -> throw cancelled }
            fail("Cancellation must not be presented as a failed category")
        } catch (error: CancellationException) {
            assertSame(cancelled, error)
        }
    }

    @Test fun artistGainsCatalogActionsWithoutChangingLocalIdentity() {
        val early = mergeSearchArtists(listOf(artist), emptyList()).single()
        assertTrue(early.catalog.isEmpty())
        for (page in listOf(listOf(sparse), listOf(sparse, described), listOf(described, sparse, described))) {
            val result = mergeSearchArtists(listOf(artist, artist), page).single()
            assertEquals(early.key, result.key)
            assertEquals(artist, result.library)
            assertEquals(page.distinct().size, result.catalog.size)
            if (described in page) {
                assertEquals(described.entityId, result.catalog.first().entityId)
                assertEquals("RU · russian abstract hip-hop artist", result.subtitle)
            }
        }
        assertEquals(1, mergeSearchArtists(emptyList(), listOf(sparse, described)).size)
    }

    @Test fun namesakesOnlyReceiveTheirOwnDiscographies() {
        val first = artist.copy(country = "RU")
        val second = artist.copy(id = "another", country = "DE")
        val german = card(3, "Nebo7", "DE")
        val results = mergeSearchArtists(listOf(first, second), listOf(german, described))
        assertEquals(listOf(described, german), results.map { it.catalog.single() })
        assertEquals(2, mergeSearchArtists(emptyList(), listOf(sparse, card(3, "Nebo7"))).size)
        assertEquals(2, mergeSearchArtists(emptyList(), listOf(described, card(4, "nebo7", description = "composer"))).size)
        assertEquals(3, mergeSearchArtists(listOf(artist), listOf(sparse, german)).size)
    }

    @Test fun confirmedIdsAndRecordingOrReleaseLinksTakePrecedenceOverNames() {
        val linked = artist.copy(portraitArtistIds = listOf("credit"))
        val other = artist.copy(id = "other")
        val cards = listOf(sparse, described)
        val links = mapOf(sparse.entityId to SearchArtistEvidence(setOf("credit")),
            described.entityId to SearchArtistEvidence(setOf("other")))
        val separate = mergeSearchArtists(listOf(linked, other), cards, links)
        assertEquals(cards, separate.map { it.catalog.single() })
        val disjoint = mapOf(sparse.entityId to SearchArtistEvidence(releases = setOf("album-1")),
            described.entityId to SearchArtistEvidence(releases = setOf("album-2")))
        assertEquals(2, mergeSearchArtists(emptyList(), cards, disjoint).size)
        val bare = listOf(sparse, card(5, "nebo7"))
        for (shared in listOf(SearchArtistEvidence(releases = setOf("album")),
            SearchArtistEvidence(recordings = setOf("one", "two")))) {
            assertEquals(1, mergeSearchArtists(emptyList(), bare, bare.associate { it.entityId to shared }).size)
            val guests = listOf(sparse, card(6, "Nebo7", country = "DE"))
            assertEquals(2, mergeSearchArtists(emptyList(), guests, guests.associate { it.entityId to shared }).size)
        }
    }

    @Test fun latePagesKeepOneOfflineRecordingWithAllReceiptsAndTheLocalPlayTarget() {
        val local = listOf(song, song.copy(id = "download"))
        val remote = listOf(vault, vault.copy(id = "later"))
        val sources = listOf(source, source.copy(id = "another", provider = "Second"), source)
        for (page in listOf(emptyList(), remote.take(1), remote, remote + remote)) {
            val result = mergeSearchTracks(local, page, sources, setOf("download")).single()
            val calls = mutableListOf<String>()
            result.play({ calls += it }, { fail("Unexpected Vault play") })!!.invoke()
            assertEquals(listOf("download"), calls)
            assertTrue(result.offline)
            assertEquals(listOf("audio", "another"), result.sources.map { it.id })
        }
        assertEquals(2, local.size)
        assertEquals(2, remote.size)
    }

    @Test fun vaultUsesFirstPlayableReferenceAndNeverSendsItsLocalIdToTheLibraryQueue() {
        val unavailable = vault.copy(id = "pending", playable = false)
        val row = mergeSearchTracks(emptyList(), listOf(unavailable, vault, vault.copy(id = "more")), listOf(source)).single()
        val calls = mutableListOf<String>()
        row.play({ fail("Unexpected local play") }, { calls += it })!!.invoke()
        assertEquals(listOf("entry"), calls)
        assertNull(mergeSearchTracks(listOf(song), listOf(unavailable)).single().play({}, {}))
        val offline = mergeSearchTracks(emptyList(), listOf(unavailable), offline = setOf("local")).single()
        offline.play(null, { calls += it })!!.invoke()
        assertEquals(listOf("entry", "pending"), calls)
    }

    @Test fun differentVersionsAndAmbiguousDurationsCannotBridgeDistinctRecordings() {
        val versions = listOf(song, song.copy(id = "second", recordingId = "live"), song.copy(id = "third", recordingId = "remix"))
        assertEquals(4, mergeSearchTracks(versions, listOf(vault), listOf(source)).size)
        val ambiguous = mergeSearchTracks(versions, listOf(vault), listOf(source, source.copy(id = "another")))
        assertEquals(4, ambiguous.size)
        assertNull(ambiguous.single { it.sources.size == 2 }.play({}, {}))
        val labeled = listOf(source, source.copy(title = "Song (Live)"), source.copy(title = "Song (Remix)"))
        assertEquals(3, mergeSearchTracks(listOf(song), emptyList(), labeled).size)
        val chain = (0..2).map { source.copy(id = it.toString(), durationMs = 180_000L + it * 2_000) }
        assertEquals(3, mergeSearchTracks(emptyList(), emptyList(), chain).size)
        assertEquals(2, mergeSearchTracks(listOf(song.copy(durationMs = null)), emptyList(), listOf(source)).size)
        assertEquals(2, mergeSearchTracks(emptyList(), emptyList(), listOf(source, source.copy(title = "Different"))).size)
        val local = song.copy(recordingId = null, localRecordingId = "studio")
        assertEquals(2, mergeSearchTracks(listOf(local, local.copy(id = "2", localRecordingId = "live")), emptyList()).size)
    }

    @Test fun weakVaultMatchCannotDisableLocalPlaybackAndRepeatedPreviewsKeepTheirReceipt() {
        val unavailable = vault.copy(playable = false, localTrackId = null, recordingId = null)
        val preview = source.copy(actionSearchId = "receipt")
        val match = mergeSearchTracks(listOf(song), listOf(unavailable), listOf(source, preview)).single()
        val played = mutableListOf<String>()
        match.play({ played += it }, { fail("Unexpected server play") })!!.invoke()
        assertEquals(listOf("local"), played)
        assertNull(match.serverPlayable)
        assertEquals("receipt", match.sources.single().actionSearchId)
    }

    @Test fun labelsWithoutDurationsAreInsufficientButStableRefsSurviveTitleChanges() {
        val another = vault.copy(id = "unlinked", localTrackId = null, recordingId = null, durationMs = null, serverTrackRefId = "another")
        assertEquals(2, mergeSearchTracks(listOf(song), listOf(vault, another)).size)
        assertEquals(1, mergeSearchTracks(listOf(song.copy(serverTrackRefId = "another")),
            listOf(another.copy(title = "Renamed"))).size)
        val mbid = song.copy(recordingId = null, recordingMbid = "recording")
        assertEquals(1, mergeSearchTracks(listOf(mbid, mbid.copy(id = "next", title = "Other name")), emptyList()).size)
    }

    @Test fun releaseGroupsKeepAllEditionTargetsIncludingBonusTracks() {
        val standard = card(10, "Album", credit = "Artist", group = "public")
        val extra = card(11, "Album (Deluxe)", credit = "Artist", group = "public")
        val library = CoreCollectionUiItem("owned", "Album", "Artist", releaseMbid = standard.entityId, releaseGroup = "sona")
        val localOnly = library.copy(id = "other", releaseMbid = null)
        val tracks = mapOf(standard.entityId to listOf("A", "B"), extra.entityId to listOf("A", "B", "Bonus"))
        val results = mergeSearchAlbums(listOf(library, localOnly, library), listOf(standard, standard, extra, extra)).single()
        assertEquals(listOf("owned", "other"), results.editions.flatMap { it.library }.map { it.id })
        assertEquals(listOf(listOf("A", "B"), listOf("A", "B", "Bonus")),
            results.editions.mapNotNull { it.catalog?.browseTarget?.entityId }.map { tracks.getValue(it) })
        val saved = CoreCollectionUiItem("mb:" + standard.entityId, "Album", null)
        assertEquals(standard, mergeSearchAlbums(listOf(saved), listOf(standard)).single().first.catalog)
        assertEquals(saved, mergeSearchAlbums(listOf(saved), emptyList()).single().first.library.single())
    }

    @Test fun independentReleasesAndDifferentArtistsKeepSeparateCards() {
        val cards = listOf(card(10, "Album", credit = "Artist", group = "first"),
            card(11, "Album", credit = "Artist", group = "second"),
            card(12, "Album", credit = "Another", group = "first"),
            card(13, "Album", credit = "Artist"), card(14, "Album", credit = "Artist"))
        assertEquals(5, mergeSearchAlbums(emptyList(), cards + cards).size)
        val local = CoreCollectionUiItem("local", "Album", "Artist", releaseGroup = "first")
        assertEquals(6, mergeSearchAlbums(listOf(local), cards).size)
    }

    private fun card(number: Int, name: String, country: String = "RU", description: String? = null,
        credit: String? = null, group: String? = null) =
        discoveryPage(number, name, country, description, credit, group).items.single()

    private fun discoveryPage(number: Int, name: String, country: String = "RU", description: String? = null,
        credit: String? = null, group: String? = null) = InternetMetadataDiscoveryCodec.decode(buildJsonObject {
        val id = "00000000-0000-0000-0000-" + number.toString().padStart(12, '0')
        val type = if (credit == null) "artist" else "release"
        put("contract_version", "music-discovery-v1"); put("source", "MusicBrainz"); put("source_scope", "INTERNET")
        put("availability", "METADATA_ONLY"); put("acquisition_allowed", false)
        put("capabilities", buildJsonObject { put("direct_acquisition", false); put("track_source_search", true) })
        put("limit", 25); put("offset", 0); put("total_count", 1); put("next_offset", JsonNull); put("truncated", false)
        put("items", buildJsonArray { add(buildJsonObject {
            put("id", "musicbrainz:$type:$id"); put("entity_type", type); put("entity_id", id); put("title", name)
            put("artist", JsonPrimitive(credit)); put("country", country); put("disambiguation", JsonPrimitive(description))
            put("release_id", if (credit != null) JsonPrimitive(id) else JsonNull)
            if (group != null) put("release_group_id", group)
            listOf("recording_id", "release_date", "duration_ms", "disc_number", "track_number", "recording_title",
                "download_search_query").forEach { put(it, JsonNull) }
            put("source", "MusicBrainz"); put("availability", "METADATA_ONLY")
            put("acquisition_allowed", false); put("can_browse_tracks", true)
        }) })
    })
}
