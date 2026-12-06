package app.autplay.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.rememberArtistCatalogPages
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.settings.applicationNonSecretSettingsStore

@Composable
internal fun CatalogArtistHeader(name: String, artistId: String, artworkAlpha: () -> Float, controls: @Composable () -> Unit) {
    val context = LocalContext.current
    val settings by remember(context) { applicationNonSecretSettingsStore(context).settings }.collectAsState(initial = null)
    val active = settings
    val binding = if (active?.activeUserId != null && active.deviceId != null && active.activeServerProfileId != null)
        ClientEventBinding(active.activeUserId, active.deviceId, active.activeServerProfileId) else null
    val releases = rememberArtistCatalogPages(context, binding, artistId, editions = true, firstPageOnly = true)
    ArtistHeader(name, artistMbid = artistId, releaseId = releases.items.firstNotNullOfOrNull { it.releaseId },
        artworkAlpha = artworkAlpha, controls = controls)
}

@Composable
internal fun ArtistHeader(name: String, subtitle: String? = null, artworkTrackId: String? = null,
    releaseId: String? = null, trackCount: Int? = null, artistMbid: String? = null,
    artistTracks: List<String> = emptyList(), artistCredits: List<String> = emptyList(),
    artworkAlpha: () -> Float = { 1f }, controls: @Composable () -> Unit = {}) {
    val portrait = rememberArtistPortrait(name, artistTracks, artistCredits, artistMbid)
    val image = portrait ?: rememberTrackArtwork(artworkTrackId) ?: rememberCatalogCover(releaseId)
    val colors = MaterialTheme.colorScheme
    val foreground = Color(0xFFFFF3E9)
    val floor = if (colors.background == Color(0xFF19191D)) colors.background else Color(0xFF261B25)
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("artist-header")) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = (maxWidth * 1.19f).coerceIn(300.dp, 460.dp)),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Box(
                Modifier.matchParentSize().testTag("artist-banner")
                    .background(Brush.verticalGradient(listOf(Color(0xFF5C4053), floor))),
                contentAlignment = Alignment.TopCenter,
            ) {
                if (image != null) Image(image, null, Modifier.matchParentSize().testTag("artist-banner-art")
                    .graphicsLayer { alpha = artworkAlpha() },
                    contentScale = ContentScale.Crop, alignment = Alignment.Center)
                else ArtistAvatar(name, null, Modifier.padding(top = 52.dp).size(112.dp)
                    .graphicsLayer { alpha = artworkAlpha() })
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = .14f), .38f to Color.Transparent,
                    .69f to floor.copy(alpha = .88f), .92f to floor,
                )))
            }
            val count = trackCount?.let { pluralStringResource(R.plurals.ui_library_refresh_collection_track_count, it, it) }
            val details = listOfNotNull(subtitle?.takeIf { it.isNotBlank() }, count).joinToString(" · ")
            Column(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 108.dp, bottom = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(name, style = MaterialTheme.typography.displaySmall, color = foreground, maxLines = 3,
                    overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.semantics { heading() })
                if (details.isNotEmpty()) Text(details, color = foreground.copy(alpha = .83f),
                    style = MaterialTheme.typography.bodyMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                CompositionLocalProvider(LocalContentColor provides foreground) { controls() }
            }
        }
    }
}

@Composable
internal fun ArtistPlaybackControls(
    state: CoreProductDetailUiState,
    artistId: String,
    name: String,
    artist: app.autplay.application.artist.ArtistSummary? = null,
    artistMbid: String? = null,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        state.collectionLiked?.let { liked ->
            IconButton(onClick = { state.setCollectionLiked(!liked) },
                modifier = Modifier.size(48.dp).testTag("collection-like").semantics { selected = liked }) {
                AutPlayPlatformIcon(if (liked) AutPlayIcon.FavoriteFilled else AutPlayIcon.Favorite,
                    stringResource(if (liked) R.string.action_liked else R.string.action_like),
                    tint = if (liked) Color(0xFFFFAE91) else LocalContentColor.current)
            }
        }
        IconButton(onClick = { state.playArtistTracks(artistId, name, state.artistPlaybackTracks) },
            enabled = state.artistPlaybackTracks.isNotEmpty(), modifier = Modifier.size(48.dp).testTag("collection-listen")) {
            AutPlayPlatformIcon(AutPlayIcon.Play, stringResource(R.string.detail_collection_listen), Modifier.size(32.dp))
        }
        Column(Modifier.weight(1f, fill = false)) {
            CatalogDownloadAction("artist", artistId, name, libraryArtist = artist, artistMbid = artistMbid,
                compact = true, foreground = LocalContentColor.current)
        }
    }
}

@Composable
internal fun ArtistAvatar(name: String, portrait: androidx.compose.ui.graphics.painter.Painter?, modifier: Modifier = Modifier) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer, modifier = modifier.size(48.dp)) {
        val initials = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.take(2)
            .joinToString("") { it.substring(0, it.offsetByCodePoints(0, 1)).uppercase() }
        if (portrait != null) Image(portrait, name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Box(contentAlignment = Alignment.Center) { Text(initials, style = MaterialTheme.typography.titleMedium) }
    }
}
