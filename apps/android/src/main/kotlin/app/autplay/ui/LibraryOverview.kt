package app.autplay.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.artist.ArtistSummary
import app.autplay.ui.core.LibrarySection

public data class LibraryOverviewUiState(
    public val likedCount: Int = 0,
    public val likedPreview: List<CoreTrackUiItem> = emptyList(),
    public val mostListenedArtists: List<LibraryOverviewArtistUiItem>? = null,
    public val firstPlayableFavorite: String? = null,
    public val sectionArtwork: Map<LibrarySection, String> = emptyMap(),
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
    onPlayFavorites: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenArtists: () -> Unit,
    onSectionChange: (LibrarySection) -> Unit,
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
        item(key = "sections") {
            LibrarySectionTiles(state.sectionArtwork, onSectionChange)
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LibrarySectionTiles(artwork: Map<LibrarySection, String>, onOpen: (LibrarySection) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val sections = listOf(
        LibrarySectionTile(LibrarySection.Tracks, R.string.library_section_tracks, AutPlayIcon.Library, colors.primary),
        LibrarySectionTile(LibrarySection.Albums, R.string.library_section_albums, AutPlayIcon.Album, colors.secondary),
        LibrarySectionTile(LibrarySection.Playlists, R.string.library_section_playlists, AutPlayIcon.Playlist, colors.tertiary),
    )
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("library-overview-sections")) {
        val columns = if (maxWidth >= 280.dp && LocalDensity.current.fontScale <= 1.3f) 3 else 1
        FlowRow(
            maxItemsInEachRow = columns,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            sections.forEach { tile ->
                LibraryOverviewTile(tile, artwork[tile.section], Modifier.weight(1f)) { onOpen(tile.section) }
            }
        }
    }
}

private data class LibrarySectionTile(
    val section: LibrarySection,
    @StringRes val label: Int,
    val icon: AutPlayIcon,
    val tint: Color,
)

@Composable
private fun LibraryOverviewTile(
    tile: LibrarySectionTile,
    artworkTrackId: String?,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val background = AutPlayTokens.colors.raisedSurface
    val art = rememberTrackArtwork(artworkTrackId)
    Surface(
        onClick = onClick,
        modifier = modifier.testTag("library-overview-${tile.section}"),
        shape = MaterialTheme.shapes.medium,
        color = background,
    ) {
        Column(
            Modifier.fillMaxWidth()
                .background(Brush.verticalGradient(listOf(lerp(background, tile.tint, 0.13f), background)))
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            val shape = MaterialTheme.shapes.small
            Box(Modifier.size(48.dp).clip(shape).background(lerp(background, tile.tint, 0.21f)),
                contentAlignment = Alignment.Center) {
                if (art == null) {
                    AutPlayPlatformIcon(tile.icon, null, Modifier.size(25.dp), tint = MaterialTheme.colorScheme.onSurface)
                } else {
                    Image(
                        art, null, Modifier.fillMaxSize().testTag("library-section-artwork-${tile.section}"),
                        contentScale = ContentScale.Crop,
                    )
                    Box(
                        Modifier.align(Alignment.BottomEnd).size(20.dp).background(background, shape),
                        contentAlignment = Alignment.Center,
                    ) {
                        AutPlayPlatformIcon(tile.icon, null, Modifier.size(13.dp), tint = tile.tint)
                    }
                }
            }
            Text(stringResource(tile.label), style = MaterialTheme.typography.titleSmall)
        }
    }
}
