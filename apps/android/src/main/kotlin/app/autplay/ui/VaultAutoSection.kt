package app.autplay.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick as semanticsClick
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.search.LibrarySearchKind
import app.autplay.ui.core.LibrarySection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class VaultAutoSection(
    val rows: VaultAutoResults,
    val count: Int,
    val ranking: Boolean,
    val inlineSources: Set<Int>,
    val render: @Composable (VaultAutoHit, Boolean) -> Unit,
)

@Composable
internal fun rememberVaultAutoSection(
    state: SearchScreenUiState,
    albums: List<CoreCollectionUiItem>,
    libraryRows: List<SearchTrackRow>,
    internet: InternetMusicRows?,
    onOpenArtist: (String) -> Unit,
    onOpenCollection: (LibrarySection, String) -> Unit,
    onPlay: (String) -> Unit,
    onPlayVault: (String) -> Unit,
    onAdd: (SearchTrackRow) -> Unit,
    trial: InternetAuto? = null,
    onOpenCatalog: ((app.autplay.ui.core.DetailTarget) -> Unit)? = null,
): VaultAutoSection = key(state.query) {
    val grouped = internet?.grouped
    val catalog = trial?.catalog
    val sourceKeys = if (catalog != null) internet?.keys else null
    val tracks = remember(grouped, libraryRows, state.results, state.visibleVaultTracks, sourceKeys) {
        state.autoTracks(grouped ?: libraryRows, sourceKeys)
    }
    val hasRows = tracks.isNotEmpty() || state.artistMatches.isNotEmpty() || albums.isNotEmpty() ||
        !catalog?.artists.isNullOrEmpty() || !catalog?.albums.isNullOrEmpty()
    val empty = remember { VaultAutoResults(emptyList(), emptyList()) }
    val input = remember(tracks, state.artistMatches, albums, catalog) {
        VaultRankInput(tracks, state.artistMatches, albums, catalog ?: InternetAutoCatalog())
    }
    val ranked = if (hasRows) {
        produceState<Pair<VaultRankInput, VaultAutoResults>?>(null, input) {
            value = input to withContext(Dispatchers.Default) { vaultAutoResults(state, albums, tracks, input.catalog) }
        }.value
    } else null
    val ranking = hasRows && ranked?.first != input
    var expanded by remember(hasRows) { mutableStateOf<String?>(null) }
    val result = remember(input, ranked) {
        when {
            ranked == null -> empty
            ranking -> input.retain(ranked.second)
            else -> ranked.second
        }
    }
    val placement = remember(result, grouped, expanded, sourceKeys) { result.placeTracks(grouped, expanded, sourceKeys) }
    VaultAutoSection(placement.rows, result.best.size + result.more.size, ranking,
        placement.inline.values.toSet()) { hit, best ->
        when (hit) {
            is VaultAutoHit.Collection -> {
                val artist = hit.searchArtist
                val album = hit.searchAlbum
                val fixture = LocalInternetMusicSession.current != null
                when {
                    artist != null -> SearchArtistRow(artist, onOpenArtist, fixture,
                        openCatalog = { card, albumsOnly -> trial?.open?.invoke(card, albumsOnly) }, auto = true)
                    album != null -> SearchAlbumCard(album, { onOpenCollection(LibrarySection.Albums, it) },
                        fixture, onOpenCatalog, auto = true) { trial?.open?.invoke(it, false) }
                    else -> VaultCollectionCard(hit, expanded == hit.key, catalog != null) {
                        expanded = if (expanded == hit.key) null else hit.key
                    }
                }
            }
            is VaultAutoHit.Track -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (best) VaultCategoryLabel(R.string.vault_auto_track)
                val index = placement.inline[hit.key]
                if (index != null && internet != null) internet.row(index)
                else VaultAutoTrackRow(hit, onPlay, onPlayVault) { onAdd(hit.row) }
            }
        }
    }
}

/** A late best hit must be visible at the top without moving a reader who has already scrolled. */
@Composable
internal fun KeepVaultBestVisible(list: LazyListState, section: VaultAutoSection) {
    val top = section.rows.best.firstOrNull()?.key
    val atStart = remember(list, top) { !list.canScrollBackward && !list.isScrollInProgress }
    LaunchedEffect(list, top) {
        if (top != null && atStart && !list.isScrollInProgress) list.requestScrollToItem(0)
    }
}

internal fun LazyListScope.vaultAutoItems(section: VaultAutoSection, best: Boolean) {
    items(if (best) section.rows.best else section.rows.more, key = { it.key },
        contentType = { it.kind }) { section.render(it, best) }
}

@Composable
private fun VaultCollectionCard(hit: VaultAutoHit.Collection, expanded: Boolean, trial: Boolean, onClick: () -> Unit) {
    val artist = hit.kind == LibrarySearchKind.Artist
    val label = stringResource(when {
        trial && artist -> R.string.internet_auto_library_artist
        trial -> R.string.internet_auto_library_album
        artist -> R.string.vault_auto_artist
        else -> R.string.vault_auto_album
    })
    val action = stringResource(if (expanded) R.string.vault_auto_hide_tracks else R.string.vault_auto_show_tracks)
    val modifier = Modifier.testTag("vault-auto-${hit.kind.wireValue}")
    AutPlayCard(if (hit.targetId == null) modifier.semantics { semanticsClick(label = action, action = null) } else modifier, onClick) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (artist) ArtistAvatar(hit.title, null)
            else AutPlayPlatformIcon(AutPlayIcon.Album, null, Modifier.size(48.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(hit.title, style = MaterialTheme.typography.titleMedium)
                hit.subtitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText) }
            }
            if (hit.targetId == null) AutPlayPlatformIcon(AutPlayIcon.ChevronDown, null,
                Modifier.rotate(if (expanded) 180f else 0f))
        }
    }
}

@Composable
internal fun VaultCategoryLabel(label: Int) {
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun VaultAutoTrackRow(
    track: VaultAutoHit.Track,
    onPlay: (String) -> Unit, onPlayVault: (String) -> Unit, onAdd: () -> Unit,
) {
    val row = track.row
    AutPlayTrackRow(
        title = track.title ?: stringResource(R.string.search_vault_metadata_unavailable),
        artist = track.artist, trackId = row.trackId, onPlay = row.play(onPlay, onPlayVault),
        detail = stringResource(searchSourceLabel(row.offline, row.serverLinked, row.serverPlayable)),
        emphasizeDetail = row.offline, modifier = Modifier.testTag(checkNotNull(row.tag)),
        actions = { AddToPlaylistMenu(onAdd) },
    )
}
