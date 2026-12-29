package app.autplay.ui

import app.autplay.application.artist.artistSearchKey
import app.autplay.application.artist.displayArtists
import app.autplay.application.artist.isPlaceholderArtist
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.server.InternetMetadataDiscoveryCard

/** The wire field 'all' retrieves candidates. Only the Vault bar asks for this presentation. */
internal sealed interface VaultAutoHit {
    val key: String
    val kind: LibrarySearchKind

    data class Track(val row: SearchTrackRow, val sourceKey: String? = null) : VaultAutoHit {
        override val kind = LibrarySearchKind.Track
        override val key = sourceKey ?: row.libraryKey
        val local get() = row.local
        val vault get() = row.vault
        val title get() = local?.title ?: vault?.title
        val artist get() = if (row.local != null) row.local.artist else row.vault?.artist
        val album get() = if (row.local != null) row.local.album else row.vault?.album
        val trackId get() = row.trackId
        val offline get() = row.offline
        val serverLinked get() = row.serverLinked
        val serverPlayable get() = row.serverPlayable
    }

    /** Without a local destination, show the matching rows in place. Never navigate by display text. */
    data class Collection(
        override val key: String,
        override val kind: LibrarySearchKind,
        val title: String,
        val subtitle: String?,
        val targetId: String? = null,
        val members: List<Track> = emptyList(),
        val searchAlbum: SearchAlbum? = null,
        val searchArtist: SearchArtist? = null,
    ) : VaultAutoHit
}

internal data class VaultAutoResults(val best: List<VaultAutoHit>, val more: List<VaultAutoHit>) {
    fun expand(key: String?): VaultAutoResults {
        if (key == null) return this
        val all = best + more
        val selected = all.firstOrNull { it.key == key } as? VaultAutoHit.Collection ?: return this
        if (selected.members.isEmpty()) return this
        val keys = selected.members.mapTo(hashSetOf()) { it.key }
        fun insertAfterCard(rows: List<VaultAutoHit>) = buildList<VaultAutoHit> {
            for (hit in rows) {
                if (hit.key !in keys) add(hit)
                if (hit == selected) addAll(selected.members)
            }
        }
        // An equally named online result can arrive while a Vault group is already open.
        // Keep the open group beside it instead of moving those tracks below the provider list.
        val peer = best.indexOfFirst { hit ->
            hit is VaultAutoHit.Collection && hit.kind == selected.kind && hit.targetId == null &&
                (hit.searchArtist != null || hit.searchAlbum != null) &&
                normalized(hit.title) == normalized(selected.title) &&
                (hit.kind == LibrarySearchKind.Artist || normalized(hit.subtitle) == normalized(selected.subtitle))
        }
        if (peer >= 0 && selected in more) {
            val adjacent = best.toMutableList().apply { add(peer + 1, selected) }
            return VaultAutoResults(insertAfterCard(adjacent), insertAfterCard(more - selected))
        }
        return VaultAutoResults(insertAfterCard(best), insertAfterCard(more))
    }
}

private enum class Strength { Other, Contains, Word, Prefix, PairPrefix, Exact, Pair }

private val separator = Regex("""\s+[-+]\s+""")
private fun normalized(value: String?) = artistSearchKey(value.orEmpty()).replace('ё', 'е').replace(separator, " ")

private fun match(query: String, title: String, artist: String = ""): Strength {
    if (query.isEmpty() || title.isEmpty()) return Strength.Other
    if (title == query) return Strength.Exact
    if (artist.isNotEmpty() && ' ' in query) {
        if ("$artist $title" == query || "$title $artist" == query) return Strength.Pair
        if (query.startsWith("$artist ") && title.startsWith(query.drop(artist.length + 1)) ||
            query.endsWith(" $artist") && title.startsWith(query.dropLast(artist.length + 1))) return Strength.PairPrefix
    }
    return when {
        title.startsWith(query) -> Strength.Prefix
        " $query" in title -> Strength.Word
        query in title -> Strength.Contains
        else -> Strength.Other
    }
}

private data class AlbumKey(val title: String, val artist: String)
internal fun autoCatalogMatches(query: String, card: InternetMetadataDiscoveryCard): Boolean =
    match(normalized(query), normalized(card.title), normalized(card.artist)) != Strength.Other

private data class Candidate(val hit: VaultAutoHit, val strength: Strength, val available: Boolean = true)
private class TrackGroup(val title: String, val artist: String? = null) {
    val members = mutableListOf<VaultAutoHit.Track>()
    fun add(track: VaultAutoHit.Track) {
        // Both credits on a merged row can resolve to the same group.
        if (members.lastOrNull()?.key != track.key) members.add(track)
    }
}

internal fun vaultMatchingAlbums(rawQuery: String, albums: List<CoreCollectionUiItem>): List<CoreCollectionUiItem> {
    val query = normalized(rawQuery)
    return albums.filter { match(query, normalized(it.title), normalized(it.subtitle)) != Strength.Other }
}

/** Single adapter for the library's visible track rows, including their original playback targets. */
internal fun SearchScreenUiState.vaultAutoTracks(): List<VaultAutoHit.Track> =
    mergeSearchTracks(results, visibleVaultTracks, offline = offlineTrackIds, serverLinked = serverLinkedTrackIds)
        .map { VaultAutoHit.Track(it) }

/** SearchAlbumCard opens the first library route of the first edition. Keep every other route accessible. */
private fun SearchAlbum.rank(query: String): Candidate? {
    var strength = Strength.Other
    var winner: SearchEdition? = null
    var route: CoreCollectionUiItem? = null
    for (edition in editions) {
        fun compare(title: String, artist: String?, item: CoreCollectionUiItem?) {
            val key = AlbumKey(normalized(title), normalized(artist))
            val score = match(query, key.title, key.artist)
            if (score > strength) {
                strength = score
                winner = edition
                route = item
            }
        }
        for (item in edition.library) compare(item.title, item.subtitle, item)
        edition.catalog?.let { compare(it.title, it.artist, null) }
    }
    val edition = winner ?: return null
    val primary = route?.let { edition.copy(library = listOf(it) + (edition.library - it)) } ?: edition
    val ordered = SearchAlbum(listOf(primary) + (editions - edition))
    val id = primary.library.firstOrNull()?.id
    val key = if (id == null) "auto:catalog-album:${primary.key}" else "auto:album:$id"
    return Candidate(VaultAutoHit.Collection(key, LibrarySearchKind.Album,
        primary.title, primary.artist, id, searchAlbum = ordered), strength)
}

/** Rank only the current owner's projected page(s). No lookup, acquisition or mutation happens here. */
internal fun vaultAutoResults(
    state: SearchScreenUiState,
    albums: List<CoreCollectionUiItem>,
    tracks: List<VaultAutoHit.Track> = state.vaultAutoTracks(),
    catalog: InternetAutoCatalog = InternetAutoCatalog(),
): VaultAutoResults {
    val query = normalized(state.query)
    if (!state.vaultAvailable || state.kind != LibrarySearchKind.All || query.isBlank()) {
        return VaultAutoResults(emptyList(), emptyList())
    }
    val candidates = mutableListOf<Candidate>()
    val knownArtists = hashSetOf<String>()
    // Only local routes supersede an expandable Vault group. A catalogue label proves no identity.
    val knownAlbums = albums.mapTo(hashSetOf()) { AlbumKey(normalized(it.title), normalized(it.subtitle)) }
    for (artist in mergeSearchArtists(state.artistMatches, catalog.artists, catalog.evidence)) {
        val target = artist.library
        val name = normalized(artist.name)
        if (name.isEmpty()) continue
        val strength = match(query, name)
        if (target == null && strength == Strength.Other) continue
        if (target != null) knownArtists += name
        val key = if (target == null) "auto:catalog-artist:${artist.key}" else "auto:artist:${target.id}"
        candidates += Candidate(VaultAutoHit.Collection(key, LibrarySearchKind.Artist,
            artist.name, artist.subtitle.ifBlank { null }, target?.id, searchArtist = artist), strength)
    }
    mergeSearchAlbums(albums, catalog.albums).mapNotNullTo(candidates) { it.rank(query) }

    val artistGroups = linkedMapOf<String, TrackGroup>()
    val albumGroups = linkedMapOf<AlbumKey, TrackGroup>()
    for (track in tracks) {
        // Compare intact source credits. A local title and a Vault artist may never have occurred together.
        fun score(title: String?, credit: String?, album: String?): Strength {
            val artist = normalized(credit)
            for (name in displayArtists(credit.orEmpty())) {
                val label = normalized(name)
                if (label !in knownArtists && !isPlaceholderArtist(name) && match(query, label) != Strength.Other) {
                    artistGroups.getOrPut(label) { TrackGroup(name) }.add(track)
                }
            }
            if (!album.isNullOrBlank()) {
                val key = AlbumKey(normalized(album), artist)
                if (key !in knownAlbums && match(query, key.title, artist) != Strength.Other) {
                    albumGroups.getOrPut(key) { TrackGroup(album, credit) }.add(track)
                }
            }
            return match(query, normalized(title), artist)
        }
        val local = track.local?.let { score(it.title, it.artist, it.album) } ?: Strength.Other
        val vault = track.vault?.let { score(it.title, it.artist, it.album) } ?: Strength.Other
        val online = track.row.sources.maxOfOrNull { match(query, normalized(it.title), normalized(it.artist)) }
            ?: Strength.Other
        candidates += Candidate(track, maxOf(local, vault, online), track.serverPlayable != false || track.offline)
    }
    for ((name, group) in artistGroups) {
        candidates += Candidate(VaultAutoHit.Collection("auto:credit:$name", LibrarySearchKind.Artist,
            group.title, null, members = group.members), match(query, name))
    }
    for ((album, group) in albumGroups) {
        candidates += Candidate(VaultAutoHit.Collection("auto:release:${album.title.length}:${album.title}:${album.artist}",
            LibrarySearchKind.Album, group.title, group.artist, members = group.members),
            match(query, album.title, album.artist))
    }

    // Preserve the provider's order among equally strong, equally playable hits.
    val ranked = candidates.sortedWith(compareByDescending<Candidate> { it.strength }
        .thenByDescending { it.available }
        .thenBy { when (it.hit.kind) {
            LibrarySearchKind.Artist -> 0
            LibrarySearchKind.Track -> 1
            else -> 2
        } })
    // Keep an ambiguous track and album together without burying the existing Internet preview.
    val strongest = ranked.firstOrNull()?.strength
    val top = ranked.takeWhile { it.strength == strongest }
        .filterNot { it.strength == Strength.Other && (it.hit as? VaultAutoHit.Track)?.sourceKey != null }
        .distinctBy { it.hit.kind }
    val keys = top.mapTo(hashSetOf()) { it.hit.key }
    return VaultAutoResults(top.map { it.hit }, ranked.map { it.hit }.filterNot { it.key in keys })
}
