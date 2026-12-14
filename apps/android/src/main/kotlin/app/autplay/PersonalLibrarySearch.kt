package app.autplay

import app.autplay.application.artist.artistSearchKey
import app.autplay.application.artist.musicSearchKey
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.artist.TrackTitleQuery
import app.autplay.application.library.CoreProductRepository
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.observeCollectionFavorites
import app.autplay.application.artist.artistScope
import app.autplay.ui.CoreArtistUiItem
import app.autplay.ui.CoreCollectionUiItem
import app.autplay.ui.CoreTrackUiItem
import app.autplay.ui.LibraryScreenUiState
import app.autplay.ui.core.LibraryFilter
import app.autplay.ui.core.LibrarySection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

internal class PersonalLibrarySearch(
    private val database: AutPlayDatabase,
    private val library: CoreProductRepository,
    private val artists: RoomArtistCatalogPort,
    private val profile: String?,
    private val preferenceOwner: String = profile ?: "legacy-unscoped",
    private val ownerUserId: String? = null,
) {
    fun find(section: LibrarySection, filter: LibraryFilter, query: String): Flow<LibraryScreenUiState> {
        val state = LibraryScreenUiState(localMode = profile == null, tracks = emptyList(), section = section, filter = filter)
        val owner = profile ?: "legacy-unscoped"
        val titleQuery = musicSearchKey(query)
        val trackQuery = TrackTitleQuery(query)
        val artistQuery = artistSearchKey(app.autplay.application.artist.StageCredits.display(query.trim()))
        fun matches(value: String?) = value != null && titleQuery in musicSearchKey(value)
        fun matchesCredit(credit: String?) = credit != null && artistQuery in artistSearchKey(credit)
        val results = when (section) {
            LibrarySection.Tracks -> {
                val tracks = if (filter == LibraryFilter.Removed) library.removedLibraryEntries(profile)
                    else library.libraryEntries(profile, ownerUserId = ownerUserId)
                tracks.map { rows ->
                state.copy(tracks = rows.filter { (filter != LibraryFilter.Loved || it.loved) &&
                    (filter != LibraryFilter.OnDevice || it.onDevice) &&
                    (trackQuery.matches(it.title) || matchesCredit(it.artistName)) }.map {
                        CoreTrackUiItem(it.localUserTrackRefId, it.title.orEmpty(), it.artistName, loved = it.loved)
                    })
                }
            }
            LibrarySection.Artists -> artists.search(artistScope(profile), query, personal = true).map { rows ->
                state.copy(artists = rows.map { artist -> CoreArtistUiItem(artist.key.artistId.value, artist.name, artist.disambiguation, artist.portraitTrackIds, artist.portraitArtistIds) })
            }
            LibrarySection.Albums -> library.releaseSummaries(profile, Int.MAX_VALUE).map { rows ->
                state.copy(albums = rows.filter { matches(it.title) || matchesCredit(it.artistName) }.map {
                    CoreCollectionUiItem(it.stableId, it.title, it.artistName, it.ownedTrackCount, it.artworkTrackId, it.mbid, it.releaseDateText)
                })
            }
            LibrarySection.Playlists -> database.playlistDao().libraryPlaylists(owner, Int.MAX_VALUE).map { rows ->
                state.copy(playlists = rows.filter { matches(it.playlist.name) }.map {
                    CoreCollectionUiItem(it.playlist.localPlaylistId, it.playlist.name, it.playlist.description, artworkTrackId = it.artworkTrackId)
                })
            }
            else -> flowOf(state)
        }
        return kotlinx.coroutines.flow.combine(results, database.observeCollectionFavorites(preferenceOwner, profile)) { rows, saved ->
            rows.withSavedCollections(saved.filter {
                if (it.kind == "artist") app.autplay.application.artist.artistNameMatches(it.label.orEmpty(), query) else matches(it.label)
            })
        }.flowOn(Dispatchers.Default)
    }
}

internal fun LibraryScreenUiState.withSavedCollections(
    saved: List<app.autplay.data.local.CollectionPreferenceEvent>,
    likedAlbumsOnly: Boolean = false,
): LibraryScreenUiState {
    val artistsById = artists.associateBy { it.id }
    val artistsSaved = saved.filter { it.kind == "artist" }.mapNotNull { item ->
        val name = item.label ?: return@mapNotNull null
        item.route?.let { artistsById[it] ?: CoreArtistUiItem(it, name, null) }
    }
    val favorites = saved.filter { it.kind == "album" && it.liked }
    val routes = favorites.flatMap { listOfNotNull(it.target, it.route) }.toSet()
    val matching = if (!likedAlbumsOnly) albums else albums.filter { album ->
        album.id in routes || album.releaseMbid?.let { "mb:$it" in routes } == true
    }
    // Preserve local artwork and navigation when a catalog like also has a library release.
    val shown = matching.flatMap { listOfNotNull(it.id, it.releaseMbid?.let { id -> "mb:$id" }) }.toSet()
    val extra = favorites.mapNotNull { item ->
        if (item.target in shown || item.route in shown) return@mapNotNull null
        val title = item.label ?: return@mapNotNull null
        item.route?.let { CoreCollectionUiItem(it, title, null) }
    }
    val visible = (matching + extra).distinctBy { it.id }
    val art = (overview.sectionArtwork - LibrarySection.Albums).toMutableMap()
    visible.firstNotNullOfOrNull { it.artworkTrackId }?.let { art[LibrarySection.Albums] = it }
    return copy(likedArtists = artistsSaved.distinctBy { it.id }, albums = visible,
        overview = overview.copy(sectionArtwork = art))
}
