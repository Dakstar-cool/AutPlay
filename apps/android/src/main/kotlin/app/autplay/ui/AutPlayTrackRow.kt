package app.autplay.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.font.FontWeight
import app.autplay.ui.core.DetailTarget
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.autplay.application.artist.musicDisplayCredit
import app.autplay.application.artist.musicDisplayTitle
import app.autplay.R

@Composable
internal fun <T> TrackPreviewCarousel(
    tracks: List<T>,
    trackKey: (T) -> String,
    modifier: Modifier = Modifier,
    trackRow: @Composable (T) -> Unit,
) {
    LazyRow(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(tracks.take(12).chunked(3), key = { trackKey(it.first()) }) { column ->
            Column(Modifier.fillParentMaxWidth(.9f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                column.forEach { trackRow(it) }
            }
        }
    }
}

@Composable
internal fun AutPlayTrackRow(
    title: String,
    artist: String?,
    trackId: String?,
    onPlay: (() -> Unit)?,
    modifier: Modifier = Modifier,
    playEnabled: Boolean = true,
    selected: Boolean = false,
    detail: String? = null,
    emphasizeDetail: Boolean = false,
    showPlayIcon: Boolean = true,
    artistLinks: (@Composable () -> Unit)? = null,
    artworkReleaseMbid: String? = null,
    searchArtwork: androidx.compose.ui.graphics.painter.Painter? = null,
    containerColor: Color = if (selected) MaterialTheme.colorScheme.primaryContainer else AutPlayTokens.colors.raisedSurface,
    usesOriginalCover: Boolean = false,
    actions: (@Composable () -> Unit)? = null,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
    ) {
        val playAction = if (onPlay == null) Modifier else Modifier.clickable(
            enabled = playEnabled,
            role = Role.Button,
            onClickLabel = stringResource(R.string.library_play_track, title),
            onClick = onPlay,
        )
        Row(
            modifier.fillMaxWidth().then(playAction).semantics { if (selected) this.selected = true }.padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val originalDescription = if (usesOriginalCover) stringResource(R.string.music_original_cover) else null
            // At large font sizes keep the artwork column narrow so the controls still fit.
            val captionBelowArt = originalDescription != null && LocalDensity.current.fontScale <= 1.2f
            if (captionBelowArt) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    AutPlayArtwork(title, Modifier.clearAndSetSemantics {}, size = 48.dp, painter = searchArtwork)
                    Text(stringResource(R.string.music_original_cover_short),
                        modifier = Modifier.clearAndSetSemantics { contentDescription = originalDescription },
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface)
                }
            } else {
                AutPlayArtwork(title, Modifier.clearAndSetSemantics {}, size = 48.dp,
                    trackId = trackId, catalogCoverId = artworkReleaseMbid, painter = searchArtwork)
            }
            Column(Modifier.weight(1f)) {
                Text(musicDisplayTitle(title), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    fontWeight = if (selected) FontWeight.Bold else null,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                if (artistLinks != null) artistLinks() else Text(artist?.let(::musicDisplayCredit) ?: stringResource(R.string.library_unknown_artist), style = MaterialTheme.typography.bodyMedium,
                    color = AutPlayTokens.colors.mutedText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!captionBelowArt && originalDescription != null) {
                    Text(originalDescription, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface)
                }
                if (!detail.isNullOrBlank()) {
                    Text(
                        detail,
                        style = if (emphasizeDetail) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelSmall,
                        color = if (emphasizeDetail) AutPlayTokens.colors.success else AutPlayTokens.colors.mutedText,
                    )
                }
            }
            if (actions != null) {
                Row(verticalAlignment = Alignment.CenterVertically) { actions() }
            } else if (onPlay != null && showPlayIcon) {
                AutPlayPlatformIcon(AutPlayIcon.Play, null, Modifier.padding(horizontal = 12.dp).size(20.dp),
                    tint = AutPlayTokens.colors.mutedText)
            }
        }
    }
}

@Composable
internal fun ArtistCreditLine(artists: List<Pair<String, DetailTarget>>, onOpen: (DetailTarget) -> Unit) {
    val credit = buildAnnotatedString {
        artists.forEachIndexed { index, (name, target) ->
            if (index > 0) append(", ")
            withLink(LinkAnnotation.Clickable(target.stableId, TextLinkStyles(style = SpanStyle(textDecoration = TextDecoration.None))) {
                onOpen(target)
            }) { append(musicDisplayCredit(name)) }
        }
    }
    Text(credit, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun TrackActionsMenu(
    modifier: Modifier = Modifier,
    label: Int = R.string.ui_library_refresh_track_actions,
    content: @Composable (dismiss: () -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, modifier = modifier.size(48.dp)) {
            Icon(painterResource(R.drawable.ic_autplay_more_vertical), stringResource(label))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            content { expanded = false }
        }
    }
}

@Composable
internal fun AddToPlaylistMenu(onAdd: () -> Unit) {
    TrackActionsMenu { dismiss ->
        androidx.compose.material3.DropdownMenuItem(
            text = { Text(stringResource(R.string.playlist_add_selected)) },
            onClick = { dismiss(); onAdd() },
        )
    }
}
