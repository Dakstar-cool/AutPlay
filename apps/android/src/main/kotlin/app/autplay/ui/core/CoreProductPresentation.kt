package app.autplay.ui.core

import android.text.format.DateUtils
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.download.DownloadIntentPresentation
import app.autplay.application.library.CoreHomePlaylistSummary
import app.autplay.application.library.CoreHomeTrackSummary
import app.autplay.application.library.CoreLibraryEntrySummary
import app.autplay.application.library.CoreLocalAudioSummary
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.library.CoreResumeQueueSummary
import app.autplay.application.statistics.OwnerTopArtist
import app.autplay.ui.CoreCollectionUiItem
import app.autplay.ui.CoreArtistUiItem
import app.autplay.ui.CoreTrackUiItem
import app.autplay.ui.HomeContinueUiItem
import app.autplay.ui.HomeProblemUiItem
import app.autplay.ui.HomeRecommendationUiItem
import app.autplay.ui.HomeReleaseUiItem
import app.autplay.ui.HomeScreenUiState
import app.autplay.ui.HomeTrackUiItem
import app.autplay.ui.LibraryScreenUiState
import app.autplay.ui.LibraryOverviewArtistUiItem
import app.autplay.ui.LibraryOverviewUiState
import app.autplay.ui.ArtistBrowseUiState

internal fun buildLibraryTrackSummaries(
    entries: List<CoreLibraryEntrySummary>,
    audioStates: List<CoreLocalAudioSummary>,
    downloadedTrackIds: Set<String>,
    serverConnected: Boolean,
    untitledTrack: String,
    removedOnly: Boolean = false,
): List<CoreTrackSummary> {
    val audioByTrack = audioStates.groupBy(CoreLocalAudioSummary::stableId)
    return entries.asSequence().filter { it.removed == removedOnly }.mapIndexed { index, entry ->
        val audio = audioByTrack[entry.localUserTrackRefId].orEmpty()
        val downloaded = entry.localUserTrackRefId in downloadedTrackIds ||
            entry.sources.any { it.localUserTrackRefId in downloadedTrackIds }
        CoreTrackSummary(
            stableId = entry.localUserTrackRefId,
            title = entry.title ?: untitledTrack,
            artist = entry.artistName,
            addedAtMs = entry.addedAtMs,
            sourceOrder = index,
            loved = entry.loved,
            likedAtMs = entry.likedAtMs,
            genre = entry.genre,
            aliasIds = if (entry.sources.isEmpty()) emptyList() else entry.sources
                .map { it.localUserTrackRefId }.filterNot { it == entry.localUserTrackRefId },
            onDevice = entry.onDevice,
            removed = entry.removed,
            canRemove = entry.localLibraryEntryId != null || entry.loved || entry.sources.any { it.localLibraryEntryId != null },
            downloaded = downloaded,
            availability = resolveTrackAvailability(
                entry.availabilityStatus,
                audio,
                downloaded || entry.onDevice,
                serverConnected && entry.serverPlaybackCandidate,
            ),
        )
    }.toList()
}

private fun resolveTrackAvailability(
    libraryAvailability: String,
    audioStates: List<CoreLocalAudioSummary>,
    hasLocalSource: Boolean,
    serverPlaybackCandidate: Boolean,
): TrackAvailability = when {
    hasLocalSource || serverPlaybackCandidate || libraryAvailability == "LOCAL" ||
        audioStates.any { it.status == "AVAILABLE" && it.hasReadAccess } -> TrackAvailability.Available
    audioStates.any { it.status == "PERMISSION_REVOKED" || !it.hasReadAccess } ->
        TrackAvailability.PermissionRevoked
    audioStates.isNotEmpty() -> TrackAvailability.Missing
    else -> TrackAvailability.MetadataOnly
}

internal data class HomeProblemCounts(
    val permissionRevoked: Int,
    val reviewRequired: Int,
    val failedDownloads: Int,
)

internal fun countHomeProblems(
    tracks: List<CoreTrackSummary>,
    reviewCount: Int,
    downloads: List<DownloadIntentPresentation>,
): HomeProblemCounts = HomeProblemCounts(
    permissionRevoked = tracks.count { it.availability == TrackAvailability.PermissionRevoked },
    reviewRequired = reviewCount,
    failedDownloads = downloads.count { it.state == "FAILED" },
)

internal fun buildHomeScreenUiState(
    localMode: Boolean,
    recommendationLoading: Boolean,
    offlineFallback: Boolean,
    releases: List<CoreReleaseSummary>,
    recommendations: List<HomeRecommendationUiItem>,
    continueListening: CoreResumeQueueSummary?,
    recentlyPlayed: List<CoreHomeTrackSummary>,
    recentlyAdded: List<CoreHomeTrackSummary>,
    libraryTracks: List<CoreTrackSummary>,
    problems: List<HomeProblemUiItem>,
    recommendationError: Boolean,
    untitledTrack: String,
    unknownArtist: String = "",
    lastRelease: CoreReleaseSummary? = null,
): HomeScreenUiState {
    fun releaseItem(it: CoreReleaseSummary) = HomeReleaseUiItem(
        it.stableId, it.title, it.artistName ?: unknownArtist, it.releaseDateText,
        releaseMbid = it.mbid, artworkTrackId = it.artworkTrackId, inLibrary = (it.ownedTrackCount ?: 0) > 0,
        catalogueOnly = it.catalogueOnly, fromSubscription = it.fromSubscription, artistRank = it.artistRank,
    )
    val playableTrackIds = buildMap {
        for (track in libraryTracks) if (track.availability == TrackAvailability.Available) {
            put(track.stableId, track.stableId)
            track.aliasIds.forEach { put(it, track.stableId) }
        }
    }
    fun cards(items: List<CoreHomeTrackSummary>) = items.mapNotNull { item ->
        playableTrackIds[item.stableId]?.let { HomeTrackUiItem(it, item.title ?: untitledTrack, item.artistName) }
    }.distinctBy { it.id }
    return HomeScreenUiState(
    localMode = localMode,
    localLibraryEmpty = libraryTracks.isEmpty(),
    likedTrackIds = buildSet {
        for (track in libraryTracks) if (track.loved) {
            add(track.stableId)
            addAll(track.aliasIds)
        }
    },
    recommendationLoading = recommendationLoading,
    offlineFallback = offlineFallback,
    releases = releases.map(::releaseItem),
    lastRelease = lastRelease?.let(::releaseItem),
    recommendations = recommendations,
    continueListening = continueListening?.takeIf { it.localUserTrackRefId in playableTrackIds }?.let { queue ->
        HomeContinueUiItem(
            // Resume requires the actual saved queue reference, even if another alias won the row.
            trackId = queue.localUserTrackRefId,
            title = queue.title ?: untitledTrack,
            artist = queue.artistName,
            positionText = DateUtils.formatElapsedTime(queue.positionMs.coerceAtLeast(0) / 1_000),
        )
    },
    recentlyPlayed = cards(recentlyPlayed),
    recentlyAdded = cards(recentlyAdded),
    offlineReady = libraryTracks.filter(CoreTrackSummary::downloaded).take(8)
        .map { HomeTrackUiItem(it.stableId, it.title, it.artist) },
    problems = problems,
    recommendationError = recommendationError,
)
}

internal fun buildLibraryScreenUiState(
    localMode: Boolean,
    tracks: List<CoreTrackSummary>,
    section: LibrarySection,
    sort: LibrarySort,
    filter: LibraryFilter,
    selectedTrackRefId: String?,
    artists: List<ArtistSummary>,
    artistBrowseState: ArtistBrowseUiState,
    playlists: List<CoreHomePlaylistSummary>,
    releases: List<CoreReleaseSummary>,
    reviewCount: Int,
    importingLocalTrack: Boolean = false,
    lastImportedTitle: String? = null,
    error: Boolean,
    mostListenedArtists: List<OwnerTopArtist>? = null,
    listenedArtistSummaries: Map<String, ArtistSummary> = emptyMap(),
): LibraryScreenUiState {
    val effectiveFilter = filter.browseFilter()
    val uiArtists = artists.map { artist ->
        CoreArtistUiItem(
            id = artist.key.artistId.value,
            name = artist.name,
            portraitTrackIds = artist.portraitTrackIds,
            portraitArtistIds = artist.portraitArtistIds,
            subtitle = listOfNotNull(artist.disambiguation, artist.countryCode)
                .filter(String::isNotBlank).joinToString(" · ").ifBlank { null },
        )
    }
    fun trackRow(item: CoreTrackSummary): CoreTrackUiItem =
        CoreTrackUiItem(
            id = item.stableId,
            title = item.title,
            artist = item.artist,
            selected = item.stableId == selectedTrackRefId,
            permissionRevoked = item.availability == TrackAvailability.PermissionRevoked,
            downloaded = item.downloaded,
            loved = item.loved,
            canRemove = item.canRemove,
            likedAtMs = item.likedAtMs,
            genre = item.genre,
        )
    val rankedArtists = mostListenedArtists?.mapNotNull { item ->
        if (item.listenedMs < 3_600_000L) return@mapNotNull null
        val name = item.artistName?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        LibraryOverviewArtistUiItem(
            name, item.listenedMs, listenedArtistSummaries[name], item.portraitTrackId, item.changeMs,
        )
    }
    val overview = if (section == LibrarySection.Overview) {
        val loved = tracks.filter(CoreTrackSummary::loved)
        val device = tracks.filter { it.onDevice || it.downloaded }
        LibraryOverviewUiState(
            deviceCount = device.size,
            deviceArtwork = device.takeLast(2).asReversed().map { it.stableId },
            likedCount = loved.size,
            likedPreview = loved.take(12).map(::trackRow),
            firstPlayableFavorite = loved.firstOrNull { it.availability == TrackAvailability.Available }?.stableId,
            mostListenedArtists = rankedArtists,
        )
    } else null
    return LibraryScreenUiState(
        localMode = localMode,
        tracks = if (overview == null && section != LibrarySection.FavoriteArtists) {
            filterAndSortTracks(tracks, effectiveFilter, sort).map(::trackRow)
        } else emptyList(),
        section = section.browseSection(),
        sort = sort,
        filter = effectiveFilter,
        artists = uiArtists,
        artistBrowseState = artistBrowseState,
        playlists = playlists.map { CoreCollectionUiItem(it.stableId, it.title, it.description, artworkTrackId = it.artworkTrackId) },
        albums = releases.map { CoreCollectionUiItem(it.stableId, it.title, it.artistName, it.ownedTrackCount, it.artworkTrackId, it.mbid, it.releaseDateText) },
        reviewCount = reviewCount,
        importingLocalTrack = importingLocalTrack,
        lastImportedTitle = lastImportedTitle,
        error = error,
        overview = overview ?: LibraryOverviewUiState(),
        monthlyTopArtists = rankedArtists.takeIf { section == LibrarySection.FavoriteArtists },
    )
}
