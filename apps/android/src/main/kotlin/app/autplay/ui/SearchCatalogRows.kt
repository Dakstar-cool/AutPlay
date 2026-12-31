package app.autplay.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.server.InternetMetadataDiscoveryCard
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget

@Composable
internal fun SearchArtistList(
    library: List<CoreArtistUiItem>,
    catalog: List<InternetMetadataDiscoveryCard>,
    evidence: Map<String, SearchArtistEvidence>,
    openLibrary: (String) -> Unit,
    fixture: Boolean,
    openCatalog: (InternetMetadataDiscoveryCard, Boolean) -> Unit,
) {
    val artists = remember(library, catalog, evidence) { mergeSearchArtists(library, catalog, evidence) }
    Column(Modifier.fillMaxWidth()) {
        artists.forEachIndexed { index, artist ->
            key(artist.key) {
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SearchArtistRow(artist, openLibrary, fixture, openCatalog)
            }
        }
    }
}

@Composable
internal fun SearchArtistRow(
    artist: SearchArtist,
    openLibrary: (String) -> Unit,
    fixture: Boolean,
    openCatalog: (InternetMetadataDiscoveryCard, Boolean) -> Unit,
    auto: Boolean = false,
) {
    val library = artist.library
    val primary = artist.catalog.firstOrNull()
    val extra = artist.catalog.size > 1 || library != null && primary != null
    var visible by remember { mutableStateOf(false) }
    val photo = if (visible && !fixture) {
        library?.let { rememberArtistPortrait(it.name, it.portraitTrackIds, it.portraitArtistIds, it.id) }
            ?: primary?.let { rememberCatalogCover(it.entityId, portrait = true) }
    } else null
    val open = {
        if (library != null) openLibrary(library.id) else openCatalog(checkNotNull(primary), false)
    }
    val label = stringResource(R.string.search_open_artist, artist.name)
    val albums = stringResource(R.string.library_section_albums)
    @Composable fun actions() {
        if (primary == null) return
        TextButton(onClick = { openCatalog(primary, true) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("artist-albums-" + primary.entityId)) {
            Text(albums)
        }
        // Keep all original routes, including the second catalogue ID of a sparse listing.
        if (extra) TrackActionsMenu(label = R.string.search_artist_catalog_actions) { dismiss ->
            artist.catalog.forEachIndexed { index, card ->
                val detail = card.disambiguation ?: card.country ?: card.title
                val caption = if (artist.catalog.size == 1) detail else stringResource(R.string.search_numbered_item, index + 1, detail)
                AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.search_artist_catalog_tracks, caption)) },
                    modifier = Modifier.testTag("artist-tracks-" + card.entityId),
                    onClick = { dismiss(); openCatalog(card, false) })
                if (index > 0) AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.search_artist_catalog_albums, caption)) },
                    modifier = Modifier.testTag("artist-albums-" + card.entityId),
                    onClick = { dismiss(); openCatalog(card, true) })
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().onVisibilityChanged(minFractionVisible = 0.01f) { visible = it }
        .testTag(primary?.let { "catalogue-card-" + it.id } ?: artist.key)) {
        val below = primary != null && (LocalDensity.current.fontScale > 1.25f || maxWidth < (if (extra) 300.dp else 264.dp))
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(min = 64.dp)
                    .testTag(if (auto) "vault-auto-artist" else primary?.let { "catalogue-browse-" + it.id } ?: "artist-open-" + library?.id)
                    .clickable(role = Role.Button, onClickLabel = label, onClick = open)
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val initial = remember(artist.name) {
                        artist.name.trim().let { if (it.isEmpty()) it else it.substring(0, it.offsetByCodePoints(0, 1)) }
                    }
                    ArtistAvatar(initial, photo, Modifier.clearAndSetSemantics {})
                    Column(Modifier.weight(1f)) {
                        if (auto) VaultCategoryLabel(R.string.vault_auto_artist)
                        Text(artist.name, style = MaterialTheme.typography.titleMedium)
                        if (artist.subtitle.isNotBlank()) Text(artist.subtitle, style = MaterialTheme.typography.bodySmall,
                            color = AutPlayTokens.colors.mutedText)
                    }
                }
                if (!below) actions()
            }
            if (below) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically) { actions() }
        }
    }
}

@Composable
internal fun SearchAlbumCard(
    album: SearchAlbum,
    openLibrary: (String) -> Unit,
    fixture: Boolean,
    onOpenCatalog: ((DetailTarget) -> Unit)? = null,
    auto: Boolean = false,
    openCatalog: (InternetMetadataDiscoveryCard) -> Unit,
) {
    val first = album.first
    val local = first.library.firstOrNull()
    val card = first.catalog
    var expanded by rememberSaveable(album.key) { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    val multiple = album.editions.size > 1
    val browseTag = card?.let { "catalogue-browse-" + it.id }
    val showCover = !fixture && visible && local?.artworkTrackId == null
    @Composable fun toggleEditions() {
        val label = stringResource(R.string.search_show_editions, album.editions.size)
        val action = if (expanded) stringResource(R.string.search_hide_editions, album.editions.size) else label
        Row(Modifier.heightIn(min = 48.dp).testTag("album-editions-" + album.key)
            .clickable(role = Role.Button, onClickLabel = action) { expanded = !expanded }
            .padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            AutPlayPlatformIcon(AutPlayIcon.ChevronDown, null, Modifier.size(18.dp).rotate(if (expanded) 180f else 0f),
                tint = MaterialTheme.colorScheme.primary)
        }
    }
    @Composable fun credit(edition: SearchEdition) {
        val members = edition.catalog?.performerLinks().orEmpty()
        if (members.size > 1 && onOpenCatalog != null) {
            Box(Modifier.padding(horizontal = 12.dp).heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                ArtistCreditLine(members.map { (id, name) ->
                    name to DetailTarget(DetailKind.CatalogArtistTracks, id, name)
                }, onOpenCatalog)
            }
        }
    }
    @Composable fun header(modifier: Modifier) {
        Row(modifier.heightIn(min = 64.dp)
            .testTag(if (auto) "vault-auto-album" else if (local != null) "album-library-" + local.id else checkNotNull(browseTag))
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.music_catalogue_browse)) {
                if (local != null) openLibrary(local.id) else openCatalog(checkNotNull(card))
            }.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            AutPlayArtwork(first.title, Modifier.clearAndSetSemantics {}, size = 48.dp,
                trackId = local?.artworkTrackId, painter = if (showCover && card != null) rememberCatalogCover(card.entityId) else null)
            Column(Modifier.weight(1f)) {
                if (auto) VaultCategoryLabel(R.string.vault_auto_album)
                Text(first.title, style = MaterialTheme.typography.titleMedium)
                val linkedCredit = onOpenCatalog != null && card?.performerLinks().orEmpty().size > 1
                val details = listOfNotNull(first.artist.takeUnless { linkedCredit }, releaseYear(first.date),
                    card?.country.takeUnless { multiple }, card?.disambiguation.takeUnless { multiple })
                if (details.isNotEmpty()) Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                    color = AutPlayTokens.colors.mutedText)
            }
        }
    }
    Surface(color = AutPlayTokens.colors.raisedSurface, shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().onVisibilityChanged(minFractionVisible = 0.01f) { visible = it }
            .testTag(card?.let { "catalogue-card-" + it.id } ?: "album-" + album.key)) {
        Column {
            if (multiple) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    if (maxWidth < 320.dp || LocalDensity.current.fontScale > 1.2f) {
                        Column {
                            header(Modifier.fillMaxWidth())
                            toggleEditions()
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            header(Modifier.weight(1f))
                            toggleEditions()
                        }
                    }
                }
            } else header(Modifier.fillMaxWidth())
            credit(first)
            if (multiple && expanded) {
                val labels = remember(album) { album.editions.map { it.label(first.title) } }
                val counts = remember(labels) { labels.groupingBy { it }.eachCount() }
                album.editions.forEachIndexed { index, edition ->
                    key(edition.key) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        val label = labels[index]
                        val title = if (counts.getValue(label) > 1)
                            stringResource(R.string.search_numbered_item, index + 1, label.title) else label.title
                        SearchEditionRow(edition, title, label.details, index == 0, openLibrary, openCatalog)
                        if (index > 0) credit(edition)
                    }
                }
            } else if (!multiple && local != null) {
                first.library.drop(1).forEach { item ->
                    TextButton(onClick = { openLibrary(item.id) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("edition-library-" + item.id)) {
                        Text(stringResource(R.string.search_edition_library))
                    }
                }
                if (card != null) {
                    TextButton(onClick = { openCatalog(card) }, modifier = Modifier.heightIn(min = 48.dp)
                        .testTag("catalogue-browse-" + card.id)) {
                        Text(stringResource(R.string.search_edition_catalog))
                    }
                }
            }
        }
    }
}

private data class EditionLabel(val title: String, val details: List<String>)

private fun SearchEdition.label(albumTitle: String): EditionLabel {
    val note = catalog?.disambiguation?.takeIf { it.isNotBlank() }
    val name = if (albumTitle == title && note != null) note else title
    return EditionLabel(name, listOfNotNull(date, catalog?.country, note?.takeUnless { it == name }))
}

@Composable
private fun SearchEditionRow(
    edition: SearchEdition, title: String, details: List<String>, first: Boolean,
    openLibrary: (String) -> Unit, openCatalog: (InternetMetadataDiscoveryCard) -> Unit,
) {
    val local = edition.library.firstOrNull()
    val catalog = edition.catalog
    val more = edition.library.size > 1 || local != null && catalog != null
    val tag = when {
        local != null -> "edition-library-" + local.id
        first -> "edition-catalog-" + checkNotNull(catalog).id
        else -> "catalogue-browse-" + checkNotNull(catalog).id
    }
    val destination = stringResource(if (local != null) R.string.search_edition_local_label else R.string.search_edition_catalog_label)
    val action = stringResource(if (local != null) R.string.search_edition_library else R.string.search_edition_catalog)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 52.dp).testTag(tag)
            .clickable(role = Role.Button, onClickLabel = action) {
                if (local != null) openLibrary(local.id) else openCatalog(checkNotNull(catalog))
            }.padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text((details + destination).joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                    color = AutPlayTokens.colors.mutedText)
            }
            if (!more) AutPlayPlatformIcon(AutPlayIcon.ChevronDown, null,
                Modifier.padding(horizontal = 14.dp).size(20.dp).rotate(-90f), tint = AutPlayTokens.colors.mutedText)
        }
        if (more) TrackActionsMenu(Modifier.testTag("edition-actions-" + edition.key), R.string.search_edition_more) { dismiss ->
            if (catalog != null) AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.search_edition_catalog)) },
                modifier = Modifier.testTag("catalogue-browse-" + catalog.id),
                onClick = { dismiss(); openCatalog(catalog) })
            edition.library.drop(1).forEachIndexed { index, item ->
                AutPlayDropdownMenuItem(text = {
                    Text(stringResource(R.string.search_numbered_item, index + 2, item.title) + " · " + destination)
                }, modifier = Modifier.testTag("edition-library-" + item.id),
                    onClick = { dismiss(); openLibrary(item.id) })
            }
        }
    }
}
