package app.autplay.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.server.InternetMetadataDiscoveryCard
import app.autplay.application.server.InternetMetadataDiscoveryEntity
import app.autplay.application.server.InternetMetadataDiscoveryKind
import app.autplay.application.server.InternetMetadataDiscoveryPage
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import kotlinx.coroutines.CancellationException

/** Owned by the library route, not a row or a detail. No pages or receipts go into saved state. */
internal class LibraryInternet(
    val rows: InternetMusicRows?,
    val trial: InternetAuto?,
    val playlist: LibraryInternetPlaylist,
)

internal class LibraryInternetPlaylist {
    var add: ((SearchTrackRow) -> Unit)? = null
}

internal val LocalLibraryInternet = compositionLocalOf<LibraryInternet?> { null }

@Composable
internal fun rememberLibraryInternet(
    state: SearchScreenUiState,
    visible: Boolean,
    actions: CoreProductRouteActions,
): LibraryInternet? {
    val session = LocalInternetMusicSession.current
    val active = state.searched || state.vaultSearched || state.loading || state.vaultLoading
    val auto = actions.searchCategory == LibrarySearchCategory.Auto && state.kind == LibrarySearchKind.All
    // Keep the ordinary Track and Vault Auto requests at the same call site. Only a running
    // trial can keep that site alive under a detail, and never for another query or owner.
    var retained by remember(state.query, auto, session?.binding, session?.client) { mutableStateOf<Any?>(null) }
    if (!visible && retained == null) return null
    val client = if (session == null) rememberSearchBarClient(prepareConnection = visible && !active) else null
    val owner = session?.client ?: client
    if (!visible && retained !== owner) {
        SideEffect { retained = null }
        return null
    }
    val playlist = remember { LibraryInternetPlaylist() }
    val rows = if (active) {
        rememberInternetMusicRows(state.query, 1, LibrarySearchKind.Track, fromSearchBar = true,
            searchBarClient = client, vaultTracks = state.visibleVaultTracks, onPlayVault = actions.playVaultSearchResult,
            onPlayAcquired = actions.playTrack, localTracks = state.results, offlineTrackIds = state.offlineTrackIds,
            serverLinkedTrackIds = state.serverLinkedTrackIds, onPlayLocal = actions.playSearchResult,
            onAddMatch = { playlist.add?.invoke(it) })
    } else null
    val trial = if (active && auto) rememberInternetAuto(state, client, actions.openDetail) else null
    SideEffect { retained = owner.takeIf { trial?.catalog != null } }
    return LibraryInternet(rows, trial, playlist)
}

internal data class InternetAutoCatalog(
    val artists: List<InternetMetadataDiscoveryCard> = emptyList(),
    val albums: List<InternetMetadataDiscoveryCard> = emptyList(),
    val evidence: Map<String, SearchArtistEvidence> = emptyMap(),
)

internal class InternetAuto(
    val catalog: InternetAutoCatalog?,
    val controls: @Composable () -> Unit,
    val open: (InternetMetadataDiscoveryCard, Boolean) -> Unit,
)

internal data class InternetAutoPage(
    val cards: List<InternetMetadataDiscoveryCard> = emptyList(),
    val error: String? = null,
)

internal suspend fun internetAutoPage(
    query: String,
    kind: InternetMetadataDiscoveryKind,
    load: suspend (String, InternetMetadataDiscoveryKind) -> InternetMetadataDiscoveryPage,
): InternetAutoPage = try {
    val page = load(query.trim().take(200), kind)
    check(page.knownActionsAllowed && page.offset == 0 && page.limit == 25)
    val entity = if (kind == InternetMetadataDiscoveryKind.ARTIST) InternetMetadataDiscoveryEntity.ARTIST
        else InternetMetadataDiscoveryEntity.RELEASE
    InternetAutoPage(page.items.filter { it.browseTarget?.entity == entity && autoCatalogMatches(query, it) })
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    InternetAutoPage(error = catalogueErrorCode(error))
}

/** Only the explicit trial owns discovery. Scrolling, source previews and late Vault pages cannot start it. */
@Composable
internal fun rememberInternetAuto(
    state: SearchScreenUiState,
    client: SearchBarClient?,
    onOpenCatalog: (DetailTarget) -> Unit,
): InternetAuto? {
    val session = LocalInternetMusicSession.current
    val binding = session?.binding ?: client?.binding ?: return null
    return key(state.query, binding, session?.client, client) {
        var enabled by remember { mutableStateOf(false) }
        var releases by remember { mutableStateOf<InternetMetadataDiscoveryCard?>(null) }
        val pages = remember(enabled) { mutableStateMapOf<InternetMetadataDiscoveryKind, InternetAutoPage>() }
        val kinds = listOf(InternetMetadataDiscoveryKind.ARTIST, InternetMetadataDiscoveryKind.ALBUM)
        if (enabled) {
            for (kind in kinds) key(kind) {
                if (kind !in pages) LaunchedEffect(Unit) {
                    pages[kind] = internetAutoPage(state.query, kind) { query, field ->
                        val server = session?.client ?: checkNotNull(client).get()
                        server.discoverMusic(query, field)
                    }
                }
            }
        }
        val artists = pages[InternetMetadataDiscoveryKind.ARTIST]?.cards.orEmpty()
        val albums = pages[InternetMetadataDiscoveryKind.ALBUM]?.cards.orEmpty()
        val evidence = if (session == null && artists.isNotEmpty()) {
            rememberSearchArtistEvidence(binding.serverProfileId.value, binding.userId.value, state.artistMatches, artists)
        } else emptyMap()
        val catalog = if (enabled) InternetAutoCatalog(artists, albums, evidence) else null
        releases?.let { card -> ArtistReleasesSheet(card, session, { releases = null }, onOpenCatalog) }
        InternetAuto(catalog, controls = {
            Column(Modifier.fillMaxWidth()) {
                TextButton(onClick = { enabled = !enabled }, modifier = Modifier.heightIn(min = 48.dp)
                    .testTag(if (enabled) "internet-auto-stop" else "internet-auto-start")) {
                    Text(stringResource(if (enabled) R.string.internet_auto_stop else R.string.internet_auto_start))
                }
                if (enabled) Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                    if (pages.size < kinds.size) Text(stringResource(R.string.internet_auto_loading))
                    else if (pages.values.all { it.error == null && it.cards.isEmpty() }) {
                        Text(stringResource(R.string.internet_auto_empty))
                    } else if (artists.isNotEmpty() || albums.isNotEmpty()) {
                        Text(stringResource(R.string.internet_auto_done), style = MaterialTheme.typography.bodySmall)
                    }
                    for (kind in kinds) pages[kind]?.error?.let { code ->
                        val label = if (kind == InternetMetadataDiscoveryKind.ARTIST) R.string.library_section_artists
                            else R.string.library_section_albums
                        Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
                        CatalogueErrorText(code)
                        TextButton(onClick = { pages.remove(kind) }, modifier = Modifier.heightIn(min = 48.dp)
                            .testTag("internet-auto-retry-${kind.wireValue}")) {
                            Text(stringResource(R.string.music_retry))
                        }
                    }
                }
            }
        }) { card, albumsOnly ->
            if (albumsOnly) releases = card
            else if (card.browseTarget?.entity == InternetMetadataDiscoveryEntity.ARTIST) {
                onOpenCatalog(DetailTarget(DetailKind.CatalogArtistTracks, card.entityId, card.title))
            } else {
                onOpenCatalog(DetailTarget(DetailKind.CatalogRelease, card.entityId, card.title, card.artist, card.releaseDate))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArtistReleasesSheet(
    card: InternetMetadataDiscoveryCard,
    session: InternetMusicUiSession?,
    dismiss: () -> Unit,
    open: (DetailTarget) -> Unit,
) {
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            Text(card.title, style = MaterialTheme.typography.titleLarge)
            InternetMetadataDiscoverySection(card.title, LibrarySearchKind.Artist, 1, session,
                initialTarget = card.browseTarget, initialTitle = card.title, initialArtistReleases = true,
                onOpenCatalog = { dismiss(); open(it) })
        }
    }
}
