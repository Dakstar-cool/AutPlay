package app.autplay.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.artist.ArtistSummary
import app.autplay.ui.core.LibrarySection

public data class LibraryOverviewUiState(
    public val likedCount: Int = 0,
    public val likedPreview: List<CoreTrackUiItem> = emptyList(),
    public val mostListenedArtists: List<LibraryOverviewArtistUiItem>? = null,
)

public data class LibraryOverviewArtistUiItem(
    public val name: String,
    public val listenedMs: Long,
    public val artist: ArtistSummary?,
    public val portraitTrackId: String? = null,
    public val changeMs: Long? = null,
)

@Composable
internal fun LibraryOverview(
    state: LibraryOverviewUiState,
    contentPadding: PaddingValues,
    waveAllowed: Boolean,
    waveStarting: Boolean,
    onStartWave: () -> Unit,
    onOpenFavorites: () -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenArtists: () -> Unit,
    onSectionChange: (LibrarySection) -> Unit,
    onOpenDownloads: () -> Unit,
    error: Boolean,
) {
    val screenPadding = AutPlayTokens.dimensions.screenPadding
    LazyColumn(
        modifier = Modifier.fillMaxWidth().testTag("library-overview-list"),
        contentPadding = PaddingValues(
            start = screenPadding, top = 14.dp, end = screenPadding,
            bottom = contentPadding.calculateBottomPadding() + 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "collection-wave") {
            Surface(
                onClick = onStartWave,
                enabled = waveAllowed && !waveStarting,
                modifier = Modifier.fillMaxWidth().testTag("library-collection-wave"),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Row(
                    Modifier.heightIn(min = 88.dp).padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AutPlayPlatformIcon(AutPlayIcon.CollectionWave, null, Modifier.size(32.dp))
                    Text(
                        stringResource(R.string.library_collection_wave), Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    if (waveStarting) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                    } else {
                        AutPlayPlatformIcon(AutPlayIcon.Play, null, Modifier.size(24.dp))
                    }
                }
            }
        }
        item(key = "liked-tracks") {
            AutPlayCard(Modifier.testTag("library-liked-preview"), onClick = onOpenFavorites) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AutPlayPlatformIcon(AutPlayIcon.FavoriteFilled, null, tint = MaterialTheme.colorScheme.primary)
                        Text(stringResource(R.string.library_liked_title), style = MaterialTheme.typography.titleLarge)
                    }
                    Text(
                        pluralStringResource(R.plurals.ui_library_refresh_collection_track_count, state.likedCount, state.likedCount),
                        Modifier.testTag("library-liked-count"),
                        style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText,
                    )
                    if (state.likedPreview.isEmpty()) {
                        Text(
                            stringResource(R.string.library_favorites_empty),
                            style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText,
                        )
                    } else {
                        state.likedPreview.forEach { track ->
                            Row(
                                Modifier.fillMaxWidth().testTag("library-preview-${track.id}"),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                AutPlayArtwork(track.title, size = 38.dp, trackId = track.id)
                                Column(Modifier.weight(1f)) {
                                    Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    track.artist?.let {
                                        Text(it, style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        item(key = "most-listened-artists") {
            Column(Modifier.testTag("library-most-listened-artists")) {
                AutPlaySectionHeader(
                    title = stringResource(R.string.library_most_listened_artists),
                    actionLabel = stringResource(R.string.library_section_artists),
                    onAction = onOpenArtists,
                )
                val artists = state.mostListenedArtists
                when {
                    artists == null -> Text(stringResource(R.string.library_artists_loading), color = AutPlayTokens.colors.mutedText)
                    artists.isEmpty() -> Text(stringResource(R.string.library_most_listened_artists_empty), color = AutPlayTokens.colors.mutedText)
                    else -> LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(artists, key = { it.name }) { item ->
                            LibraryOverviewArtist(item, onOpenArtist)
                        }
                    }
                }
            }
        }
        item(key = "sections") {
            Column(
                Modifier.testTag("library-overview-sections"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LibraryOverviewTile(R.string.library_section_tracks, AutPlayIcon.Library, "Tracks", Modifier.weight(1f)) {
                        onSectionChange(LibrarySection.Tracks)
                    }
                    LibraryOverviewTile(R.string.library_section_playlists, AutPlayIcon.Playlist, "Playlists", Modifier.weight(1f)) {
                        onSectionChange(LibrarySection.Playlists)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LibraryOverviewTile(R.string.library_section_albums, AutPlayIcon.Album, "Albums", Modifier.weight(1f)) {
                        onSectionChange(LibrarySection.Albums)
                    }
                    LibraryOverviewTile(R.string.library_downloaded_section, AutPlayIcon.Download, "Downloads", Modifier.weight(1f), onOpenDownloads)
                }
            }
        }
        if (error) {
            item(key = "error") { AutPlayStateSurface(AutPlayStateKind.Error, stringResource(R.string.state_error_body)) }
        }
    }
}

@Composable
private fun LibraryOverviewArtist(item: LibraryOverviewArtistUiItem, onOpenArtist: (String) -> Unit) {
    val artist = item.artist
    val modifier = Modifier.width(112.dp)
    Column(
        if (artist == null) modifier else modifier.clickable(role = Role.Button) { onOpenArtist(artist.key.artistId.value) },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val portrait = rememberPlaybackArtistPortrait(artist?.name ?: item.name, artist, item.portraitTrackId)
        ArtistAvatar(item.name, portrait)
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
            item.changeMs?.let { change ->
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

@Composable
private fun LibraryOverviewTile(@StringRes label: Int, icon: AutPlayIcon, id: String, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.testTag("library-overview-$id"),
        shape = MaterialTheme.shapes.medium,
        color = AutPlayTokens.colors.raisedSurface,
    ) {
        Row(
            Modifier.heightIn(min = 64.dp).padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AutPlayPlatformIcon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
        }
    }
}
