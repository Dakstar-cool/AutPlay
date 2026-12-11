package app.autplay.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.autplay.R

@Composable
internal fun FavoriteArtistsScreen(
    monthlyTop: List<LibraryOverviewArtistUiItem>?,
    likedArtists: List<CoreArtistUiItem>,
    contentPadding: PaddingValues,
    onOpenArtist: (String) -> Unit,
) {
    val screenPadding = AutPlayTokens.dimensions.screenPadding
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("library-favorite-artists"),
        contentPadding = PaddingValues(
            start = screenPadding,
            end = screenPadding,
            top = contentPadding.calculateTopPadding() + 16.dp,
            bottom = contentPadding.calculateBottomPadding() + 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "title") {
            Text(
                stringResource(R.string.library_section_artists),
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineMedium,
            )
        }
        item(key = "monthly-ranking") {
            Column(
                Modifier.padding(vertical = 12.dp).testTag("library-monthly-top-artists"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AutPlaySectionHeader(stringResource(R.string.library_artist_top_month))
                ArtistRankingRow(monthlyTop, monthly = true, onOpenArtist = onOpenArtist)
            }
        }
        item(key = "liked-title") {
            AutPlaySectionHeader(stringResource(R.string.library_artist_you_liked))
        }
        if (likedArtists.isEmpty()) {
            item(key = "liked-empty") {
                Text(
                    stringResource(R.string.library_liked_artists_empty),
                    color = AutPlayTokens.colors.mutedText,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        items(likedArtists, key = { "liked:${it.id}" }) { artist ->
            LikedArtistRow(artist) { onOpenArtist(artist.id) }
        }
    }
}

@Composable
internal fun ArtistRankingRow(
    artists: List<LibraryOverviewArtistUiItem>?,
    monthly: Boolean = false,
    onOpenArtist: (String) -> Unit,
) {
    when {
        artists == null -> Text(
            stringResource(R.string.library_artists_loading), color = AutPlayTokens.colors.mutedText,
        )
        artists.isEmpty() -> Text(
            stringResource(R.string.library_most_listened_artists_empty), color = AutPlayTokens.colors.mutedText,
        )
        else -> LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(artists, key = { _, item -> item.name }) { index, item ->
                RankedArtist(index + 1, item, monthly, onOpenArtist)
            }
        }
    }
}

@Composable
private fun LikedArtistRow(artist: CoreArtistUiItem, onClick: () -> Unit) {
    val portrait = if (artist.id.startsWith("mb:")) {
        rememberArtworkPainter(rememberCatalogArtistPortrait(artist.id.removePrefix("mb:"))?.bitmap)
    } else {
        rememberArtistPortrait(artist.name, artist.portraitTrackIds, artist.portraitArtistIds, artist.id)
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).testTag("library-liked-artist-${artist.id}")
            .clickable(role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ArtistAvatar(artist.name, portrait, Modifier.size(56.dp))
        Column(Modifier.weight(1f)) {
            Text(artist.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            artist.subtitle?.let {
                Text(
                    it, style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        AutPlayPlatformIcon(AutPlayIcon.ChevronDown, null, Modifier.rotate(-90f), tint = AutPlayTokens.colors.mutedText)
    }
}

@Composable
private fun RankedArtist(
    rank: Int,
    item: LibraryOverviewArtistUiItem,
    monthly: Boolean,
    onOpenArtist: (String) -> Unit,
) {
    val artist = item.artist
    val modifier = Modifier.width(112.dp)
    Column(
        if (artist == null) modifier else modifier.clickable(role = Role.Button) { onOpenArtist(artist.key.artistId.value) },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val portrait = rememberPlaybackArtistPortrait(artist?.name ?: item.name, artist, item.portraitTrackId)
        ArtistAvatar(item.name, portrait, if (monthly) Modifier.size(76.dp) else Modifier)
        Text("#$rank", style = MaterialTheme.typography.labelLarge, color = AutPlayTokens.colors.mutedText)
        Text(
            item.name, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        val minutes = item.listenedMs / 60_000L
        val duration = when {
            minutes < 60 -> stringResource(R.string.library_artist_listened_minutes, minutes)
            minutes % 60 >= 30 -> stringResource(R.string.library_artist_listened_half_hours, minutes / 60)
            else -> {
                val hours = (minutes / 60).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                pluralStringResource(R.plurals.library_artist_listened_hours, hours, hours)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(duration, style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText)
            item.changeMs?.takeUnless { monthly }?.let { change ->
                val (symbol, color, label) = when {
                    change > 0 -> Triple("▲", AutPlayTokens.colors.success, R.string.library_artist_listened_up)
                    change < 0 -> Triple("▼", MaterialTheme.colorScheme.error, R.string.library_artist_listened_down)
                    else -> Triple("–", AutPlayTokens.colors.mutedText, R.string.library_artist_listened_equal)
                }
                val description = stringResource(label)
                Text(symbol, Modifier.semantics { contentDescription = description },
                    style = MaterialTheme.typography.bodySmall, color = color)
            }
        }
    }
}
