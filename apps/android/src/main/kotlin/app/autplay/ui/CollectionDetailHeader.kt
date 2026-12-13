package app.autplay.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.autplay.R

@Composable
internal fun CollectionDetailHeader(
    title: String, subtitle: String?, date: String?, count: Int?, artworkTrackId: String?,
    onListen: (() -> Unit)?, catalogCoverId: String? = null, onOpenArtist: (() -> Unit)? = null,
    artwork: Painter? = null, menu: (@Composable () -> Unit)? = null,
    download: (@Composable () -> Unit)? = null, like: (@Composable () -> Unit)? = null,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val artworkSize = (maxWidth * 0.63f).coerceIn(112.dp, 224.dp)
        Column(
            Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AutPlayArtwork(title, Modifier.testTag("collection-artwork"), size = artworkSize, trackId = artworkTrackId,
                painter = artwork ?: rememberCatalogCover(catalogCoverId))
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center)
            if (!subtitle.isNullOrBlank()) {
                val artistLink = if (onOpenArtist == null) Modifier else Modifier.testTag("collection-open-artist")
                    .clickable(onClickLabel = stringResource(R.string.detail_open_artist), onClick = onOpenArtist)
                Text(subtitle, modifier = artistLink, style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    color = if (onOpenArtist != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            }
            val tracks = count?.let { pluralStringResource(R.plurals.ui_library_refresh_collection_track_count, it, it) }
            val metadata = listOfNotNull(date?.takeIf { it.isNotBlank() }, tracks)
            if (metadata.isNotEmpty()) Text(metadata.joinToString(" · "), textAlign = TextAlign.Center,
                color = AutPlayTokens.colors.mutedText, style = MaterialTheme.typography.bodyMedium)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                FilledIconButton(onClick = { onListen?.invoke() }, enabled = onListen != null,
                    modifier = Modifier.size(48.dp).testTag("collection-listen")) {
                    AutPlayPlatformIcon(AutPlayIcon.Play, stringResource(R.string.detail_collection_listen), Modifier.size(26.dp))
                }
                if (download != null) Surface(
                    modifier = Modifier.testTag("album-download"),
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    content = download,
                )
                like?.invoke()
            }
        }
        if (menu != null) Box(Modifier.align(Alignment.TopEnd)) { menu() }
    }
}

@Composable
internal fun CollectionTrackRow(
    number: String, title: String, artist: String?, durationMs: Long?, onPlay: (() -> Unit)?, tag: String,
    albumTitle: String, artwork: Painter? = null, status: String? = null,
    showUnavailable: Boolean = true, current: Boolean = false, actions: (@Composable () -> Unit)? = null,
) {
    val currentLabel = if (current) stringResource(R.string.album_current_track) else null
    Surface(onClick = { onPlay?.invoke() }, enabled = onPlay != null,
        modifier = Modifier.fillMaxWidth().testTag(tag).semantics { if (currentLabel != null) stateDescription = currentLabel },
        color = if (current) MaterialTheme.colorScheme.secondaryContainer else AutPlayTokens.colors.raisedSurface,
        shape = MaterialTheme.shapes.medium) {
        Row(Modifier.heightIn(min = 60.dp).padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val position = stringResource(R.string.album_printed_position, number)
            AutPlayArtwork(albumTitle, Modifier.testTag("$tag-cover").clearAndSetSemantics { contentDescription = position },
                size = 40.dp, painter = artwork)
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (!artist.isNullOrBlank()) Text(artist, Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (durationMs != null) Text(formatDuration(durationMs), style = MaterialTheme.typography.labelMedium,
                        color = AutPlayTokens.colors.mutedText, maxLines = 1)
                }
                if (status != null) Text(status, style = MaterialTheme.typography.labelSmall)
                else if (onPlay == null && showUnavailable) Text(stringResource(R.string.search_vault_playback_unavailable),
                    style = MaterialTheme.typography.labelSmall)
            }
            actions?.invoke()
        }
    }
}
