package app.autplay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.artist.artistScope
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.search.LocalTrackSearchRepository
import app.autplay.application.search.LocalTrackSearchResult
import app.autplay.application.search.VaultSearchResult
import app.autplay.application.search.searchOwnerContextKey
import app.autplay.application.sync.ClientEventBinding
import app.autplay.ui.CoreArtistUiItem
import app.autplay.ui.CoreTrackUiItem
import app.autplay.ui.SearchScreenUiState
import app.autplay.ui.VaultSearchUiItem
import app.autplay.ui.core.CoreProductUiState
import app.autplay.ui.core.SearchResultStore
import app.autplay.ui.core.SearchScope
import app.autplay.ui.core.automaticSearchScopes

internal data class SearchPresentation(
    val state: SearchScreenUiState,
    val vaultResults: List<VaultSearchResult>,
    val artistMatches: List<ArtistSummary>,
)

@Composable
internal fun rememberSearchPresentation(
    coreProductState: CoreProductUiState,
    binding: ClientEventBinding?,
    searchResultStore: SearchResultStore<LocalTrackSearchResult>,
    vaultSearchResultStore: SearchResultStore<VaultSearchResult>,
    searchRepository: LocalTrackSearchRepository,
    artistCatalogPort: RoomArtistCatalogPort,
    vaultPager: VaultSearchPager,
    untitledTrack: String,
    searchCompleted: Boolean,
    searchLoading: Boolean,
    searchError: Boolean,
    vaultSearchCompleted: Boolean,
    vaultSearchLoading: Boolean,
    vaultSearchError: Boolean,
): SearchPresentation {
    val activeProfileId = binding?.serverProfileId?.value
    val ownerKey = binding.searchOwnerContextKey()
    val scopes = automaticSearchScopes(activeProfileId)
    val query = coreProductState.query
    val kind = coreProductState.searchKind
    val searchContextIsCurrent = searchResultStore.matchesContext(query, scopes, ownerKey, kind)
    val visibleSearchResults = searchResultStore.visibleFor(query, scopes, ownerKey, kind)
    val visibleVaultSearchResults = vaultSearchResultStore.visibleFor(query, scopes, ownerKey, kind)
    val searchTrackIds = remember(visibleSearchResults, visibleVaultSearchResults) {
        (visibleSearchResults.map { it.localUserTrackRefId } +
            visibleVaultSearchResults.mapNotNull { it.localUserTrackRefId }).distinct()
    }
    val offlineSearchIds by key(searchRepository, activeProfileId, searchTrackIds) {
        remember { searchRepository.offlineTrackIds(activeProfileId, searchTrackIds) }.collectAsState(initial = emptyList())
    }
    val artistMatches = if (kind == LibrarySearchKind.Artist && query.isNotBlank()) {
        key(artistCatalogPort, activeProfileId, query) {
            remember { artistCatalogPort.search(artistScope(activeProfileId), query) }
                .collectAsState(initial = emptyList()).value
        }
    } else emptyList()
    val searchScreenState = SearchScreenUiState(
        artistMatches = artistMatches.map { CoreArtistUiItem(it.key.artistId.value, it.name, it.disambiguation, it.portraitTrackIds, it.portraitArtistIds) },
        kind = coreProductState.searchKind,
        query = coreProductState.query,
        offlineTrackIds = offlineSearchIds.toSet(),
        serverLinkedTrackIds = visibleSearchResults.filter { it.serverUserTrackRefId != null }.mapTo(mutableSetOf()) { it.localUserTrackRefId },
        results = visibleSearchResults.map { result ->
            CoreTrackUiItem(
                result.localUserTrackRefId,
                result.rawTitle ?: untitledTrack,
                result.rawArtist,
            )
        },
        searched = searchCompleted && searchContextIsCurrent,
        loading = searchLoading && searchContextIsCurrent,
        error = searchError,
        vaultAvailable = binding != null,
        vaultSelected = SearchScope.Vault in coreProductState.scopes,
        vaultLoading = vaultSearchLoading && searchContextIsCurrent,
        vaultResults = visibleVaultSearchResults.map { result ->
            VaultSearchUiItem(
                id = result.remoteLibraryEntryId,
                localTrackId = result.localUserTrackRefId,
                title = result.title,
                artist = result.artist,
                source = result.source,
                availability = result.availability,
                durationMs = result.durationMs,
                playable = result.playable,
            )
        },
        vaultNextCursor = vaultPager.cursor,
        vaultPageError = vaultPager.pageError,
        vaultSearched = vaultSearchCompleted && searchContextIsCurrent,
        vaultError = vaultSearchError && searchContextIsCurrent,
    )
    return SearchPresentation(searchScreenState, visibleVaultSearchResults, artistMatches)
}
