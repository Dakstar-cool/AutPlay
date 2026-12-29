package app.autplay.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.artist.ArtistSummary
import app.autplay.ui.core.LibrarySection

public data class LibraryOverviewUiState(
    public val likedCount: Int = 0,
    public val likedPreview: List<CoreTrackUiItem> = emptyList(),
    public val mostListenedArtists: List<LibraryOverviewArtistUiItem>? = null,
    public val firstPlayableFavorite: String? = null,
    public val deviceCount: Int = 0,
    public val deviceArtwork: List<String> = emptyList(),
    public val momentLists: List<CoreCollectionUiItem> = emptyList(),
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
    onOpenFavorites: () -> Unit,
    onOpenDevice: () -> Unit,
    onPlayFavorites: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenArtists: () -> Unit,
    onSectionChange: (LibrarySection) -> Unit,
    error: Boolean,
    albums: List<CoreCollectionUiItem> = emptyList(),
    playlists: List<CoreCollectionUiItem> = emptyList(),
) {
    var momentsOpen by remember { mutableStateOf(false) }
    if (momentsOpen) app.autplay.ui.playlist.AccountMoments(null) { momentsOpen = false }
    val screenPadding = AutPlayTokens.dimensions.screenPadding
    LazyColumn(
        modifier = Modifier.fillMaxWidth().testTag("library-overview-list"),
        contentPadding = PaddingValues(
            start = screenPadding, top = 14.dp, end = screenPadding,
            bottom = contentPadding.calculateBottomPadding() + 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "liked-tracks") {
            Column(Modifier.testTag("library-liked-preview"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CollectionListHeading(
                        stringResource(R.string.library_liked_title),
                        Modifier.weight(1f).testTag("library-liked-open"),
                        onOpenFavorites,
                    )
                    AutPlayIconButton(AutPlayIcon.Play, R.string.detail_collection_listen,
                        enabled = state.firstPlayableFavorite != null,
                        onClick = { state.firstPlayableFavorite?.let(onPlayFavorites) },
                        modifier = Modifier.testTag("library-play-favorites"))
                }
                if (state.likedPreview.isEmpty()) {
                    Text(stringResource(R.string.library_favorites_empty),
                        style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText)
                } else {
                    Text(
                        pluralStringResource(R.plurals.ui_library_refresh_collection_track_count, state.likedCount, state.likedCount),
                        Modifier.testTag("library-liked-count"),
                        style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText,
                    )
                    TrackPreviewCarousel(state.likedPreview, CoreTrackUiItem::id, Modifier.testTag("library-liked-tracks")) { track ->
                        AutPlayTrackRow(
                            title = track.title,
                            artist = track.artist,
                            trackId = track.id,
                            onPlay = { onPlayFavorites(track.id) },
                            modifier = Modifier.testTag("library-preview-${track.id}"),
                            showPlayIcon = false,
                            containerColor = Color.Transparent,
                        )
                    }
                }
            }
        }
        if (!state.mostListenedArtists.isNullOrEmpty()) {
            item(key = "most-listened-artists") {
                Column(Modifier.testTag("library-most-listened-artists")) {
                    CollectionListHeading(
                        stringResource(R.string.library_most_listened_artists),
                        Modifier.testTag("library-favorite-artists-open"),
                        onOpenArtists,
                    )
                    ArtistRankingRow(state.mostListenedArtists, onOpenArtist = onOpenArtist)
                }
            }
        }
        item(key = "sections") {
            LibraryShortcuts(state, albums, playlists, onSectionChange, onOpenDevice) { momentsOpen = true }
        }
        if (error) {
            item(key = "error") { AutPlayStateSurface(AutPlayStateKind.Error, stringResource(R.string.state_error_body)) }
        }
    }
}

@Composable
internal fun CollectionWaveCard(allowed: Boolean, starting: Boolean, onStart: () -> Unit) {
    Surface(
        onClick = onStart,
        enabled = allowed && !starting,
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
            Text(stringResource(R.string.library_collection_wave), Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge)
            if (starting) CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            else AutPlayPlatformIcon(AutPlayIcon.Play, null, Modifier.size(24.dp))
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun LibraryShortcuts(
    state: LibraryOverviewUiState,
    albums: List<CoreCollectionUiItem>,
    playlists: List<CoreCollectionUiItem>,
    open: (LibrarySection) -> Unit,
    openDevice: () -> Unit,
    openMoments: () -> Unit,
) {
    val empty = stringResource(R.string.library_shortcut_empty)
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("library-overview-sections")) {
        val columns = if (maxWidth >= 336.dp * LocalDensity.current.fontScale) 2 else 1
        FlowRow(
            maxItemsInEachRow = columns,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val item = Modifier.weight(1f)
            LibraryShortcut(R.drawable.ic_autplay_albums_outline, R.string.library_section_albums,
                albums.take(2).joinToString(", ") { it.title }.ifBlank { empty },
                albums.take(2).map { it.artworkTrackId }, item.testTag("library-overview-Albums"),
                release = albums.firstOrNull()?.releaseMbid) { open(LibrarySection.Albums) }
            LibraryShortcut(R.drawable.ic_autplay_playlists_outline, R.string.library_section_playlists,
                playlists.firstOrNull()?.title ?: empty, playlists.take(2).map { it.artworkTrackId },
                item.testTag("library-overview-Playlists")) { open(LibrarySection.Playlists) }
            LibraryShortcut(R.drawable.ic_autplay_phone_audio, R.string.library_on_device,
                pluralStringResource(R.plurals.ui_library_refresh_collection_track_count, state.deviceCount, state.deviceCount),
                state.deviceArtwork, item.testTag("library-device"), onClick = openDevice)
            LibraryShortcut(R.drawable.ic_autplay_wave, R.string.moments_title,
                state.momentLists.firstOrNull()?.title ?: empty, state.momentLists.map { it.artworkTrackId },
                item.testTag("library-overview-Moments"), onClick = openMoments)
        }
    }
}

@Composable
private fun LibraryShortcut(
    @DrawableRes icon: Int, @StringRes label: Int, detail: String,
    tracks: List<String?>, modifier: Modifier, release: String? = null, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(6.dp)
    val front = rememberTrackArtwork(tracks.firstOrNull(), release)
        ?: if (release != null) rememberCatalogCover(release) else null
    val back = rememberTrackArtwork(tracks.getOrNull(1))
    Row(
        modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(48.dp)) {
            val rear = Modifier.align(Alignment.TopEnd).size(40.dp).clip(shape).alpha(.44f)
            if (back != null) Image(back, null, rear, contentScale = ContentScale.Crop)
            else Box(rear.background(colors.surfaceVariant))
            Box(Modifier.align(Alignment.BottomStart).size(40.dp).clip(shape).background(colors.surfaceContainer),
                contentAlignment = Alignment.Center) {
                if (front != null) Image(front, null, Modifier.size(40.dp).testTag("library-shortcut-cover"),
                    contentScale = ContentScale.Crop)
                else Icon(painterResource(icon), null, Modifier.size(26.dp), tint = colors.primary)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
