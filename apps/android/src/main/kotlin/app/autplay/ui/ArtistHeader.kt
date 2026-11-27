package app.autplay.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextAlign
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
internal fun CatalogArtistHeader(name: String, artistId: String, controls: @Composable () -> Unit) {
    val context = LocalContext.current
    val settings by remember(context) { applicationNonSecretSettingsStore(context).settings }.collectAsState(initial = null)
    val active = settings
    val binding = if (active?.activeUserId != null && active.deviceId != null && active.activeServerProfileId != null)
        ClientEventBinding(active.activeUserId, active.deviceId, active.activeServerProfileId) else null
    val releases = rememberArtistCatalogPages(context, binding, artistId, editions = true, firstPageOnly = true)
    ArtistHeader(name, artistMbid = artistId, releaseId = releases.items.firstNotNullOfOrNull { it.releaseId }, controls = controls)
}

@Composable
internal fun ArtistHeader(name: String, subtitle: String? = null, artworkTrackId: String? = null,
    releaseId: String? = null, trackCount: Int? = null, artistMbid: String? = null,
    artistTracks: List<String> = emptyList(), artistCredits: List<String> = emptyList(), controls: @Composable () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    val portrait = rememberLibraryPortrait(name, artistTracks, artistCredits) ?: rememberCatalogCover(artistMbid, portrait = true)
    val image = portrait ?: rememberTrackArtwork(artworkTrackId) ?: rememberCatalogCover(releaseId)
    BoxWithConstraints(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).testTag("artist-header")) {
        Box(Modifier.fillMaxWidth().height((maxWidth * 1.10f).coerceIn(292.dp, 460.dp))
            .background(Brush.linearGradient(listOf(colors.primaryContainer, colors.tertiaryContainer))),
            contentAlignment = Alignment.Center) {
            if (image != null) Image(image, null, Modifier.matchParentSize().testTag("artist-banner-art"),
                contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                0f to Color.Transparent, .36f to Color.Black.copy(alpha = .36f),
                .52f to Color.Black.copy(alpha = .70f), 1f to Color.Black.copy(alpha = .82f))))
            Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(name, style = MaterialTheme.typography.displaySmall, color = Color.White,
                    textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() })
                val count = trackCount?.let { pluralStringResource(R.plurals.ui_library_refresh_collection_track_count, it, it) }
                val details = listOfNotNull(subtitle?.takeIf { it.isNotBlank() }, count).joinToString(" · ")
                if (details.isNotEmpty()) Text(details, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                controls()
            }
        }
    }
}

@Composable
internal fun ArtistPlaybackControls(state: CoreProductDetailUiState, artistId: String, name: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        state.collectionLiked?.let { liked ->
            FilledIconButton(onClick = { state.setCollectionLiked(!liked) },
                modifier = Modifier.size(56.dp).testTag("collection-like").semantics { selected = liked },
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.Black.copy(alpha = .62f),
                    contentColor = Color.White)) {
                AutPlayPlatformIcon(if (liked) AutPlayIcon.FavoriteFilled else AutPlayIcon.Favorite,
                    stringResource(if (liked) R.string.action_liked else R.string.action_like))
            }
        }
        FilledIconButton(onClick = { state.playArtistTracks(artistId, name, state.artistPlaybackTracks) },
            enabled = state.artistPlaybackTracks.isNotEmpty(), modifier = Modifier.size(56.dp).testTag("collection-listen")) {
            AutPlayPlatformIcon(AutPlayIcon.Play, stringResource(R.string.detail_collection_listen), Modifier.size(28.dp))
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
