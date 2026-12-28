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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R

@Composable
internal fun ArtistHeader(name: String, subtitle: String? = null, trackCount: Int? = null, artistMbid: String? = null,
    artistTracks: List<String> = emptyList(), artistCredits: List<String> = emptyList(),
    artworkAlpha: () -> Float = { 1f }, artistKey: String = artistMbid ?: name,
    libraryArtistId: String? = null, controls: @Composable () -> Unit = {}) {
    val account = artworkSettings()
    var lastPortrait by remember(artistKey, account?.activeServerProfileId,
        account?.activeUserId, account?.accountSignedOut) { mutableStateOf<ArtistPortraitImage?>(null) }
    val libraryTarget = artistPortraitTarget(libraryArtistId, false)
    val catalogTarget = artistPortraitTarget(artistMbid, true)
    val chosen = rememberChosenArtistPortrait(libraryTarget)?.let { ArtistPortraitImage(it, null, serverOverride = true) }
    val catalog = chosen ?: rememberCatalogArtistPortrait(artistMbid)
    val library = if (catalog == null && lastPortrait?.credit == null) {
        rememberLibraryPortraitBitmap(name, artistTracks, artistCredits)?.let { ArtistPortraitImage(it, null) }
    } else null
    val current = catalog ?: library
    SideEffect { if (current != null) lastPortrait = current }
    val portrait = current ?: lastPortrait?.takeUnless { it.serverOverride }
    val image = rememberArtworkPainter(portrait?.bitmap)
    val colors = MaterialTheme.colorScheme
    val foreground = colors.onSurface
    val palette = app.autplay.ui.player.rememberArtworkPalette(portrait?.bitmap)
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("artist-header")) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = (maxWidth * 1.19f).coerceIn(300.dp, 460.dp)),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Box(
                Modifier.matchParentSize().testTag("artist-banner")
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        drawRect(Brush.verticalGradient(
                            0f to Color.White, .38f to Color.White, .67f to Color.White.copy(alpha = .18f),
                            .94f to Color.Transparent,
                        ), blendMode = BlendMode.DstIn)
                    }.mistBackground(palette),
                contentAlignment = Alignment.TopCenter,
            ) {
                if (image != null) Image(image, null, Modifier.matchParentSize().testTag("artist-banner-art")
                    .graphicsLayer { alpha = artworkAlpha() },
                    contentScale = ContentScale.Crop, alignment = Alignment.Center)
                else ArtistAvatar(name, null, Modifier.padding(top = 52.dp).size(112.dp)
                    .graphicsLayer { alpha = artworkAlpha() })
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = .14f), .38f to Color.Transparent,
                    .68f to colors.background.copy(alpha = .78f), 1f to colors.background,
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
                portrait?.credit?.let { credit ->
                    val uri = LocalUriHandler.current
                    Row(horizontalArrangement = Arrangement.Center) {
                        androidx.compose.material3.TextButton(onClick = { uri.openUri(credit.source) }) {
                            Text(credit.author ?: credit.provider, color = foreground, style = MaterialTheme.typography.labelSmall)
                        }
                        if (credit.license != null && credit.licenseUrl != null) {
                            androidx.compose.material3.TextButton(onClick = { uri.openUri(credit.licenseUrl) }) {
                                Text(credit.license, color = foreground, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                CompositionLocalProvider(LocalContentColor provides foreground) {
                    controls()
                }
            }
            ArtistPortraitEditButton(
                libraryTarget ?: catalogTarget,
                catalogTarget.takeIf { libraryTarget != null },
                modifier = Modifier.align(Alignment.TopEnd).padding(12.dp),
                locked = catalog != null || lastPortrait?.credit != null,
            )
        }
    }
}

public data class ArtistSubscriptionUi(
    val subscribed: Boolean,
    val busy: Boolean,
    val failed: Boolean,
    val onClick: () -> Unit,
)

@Composable
internal fun ArtistPlaybackControls(
    state: CoreProductDetailUiState,
    artistId: String,
    name: String,
    artist: app.autplay.application.artist.ArtistSummary? = null,
    artistMbid: String? = null,
) {
    state.artistSubscription?.let { subscription ->
        androidx.compose.material3.FilledTonalButton(
            onClick = subscription.onClick,
            enabled = !subscription.busy,
            modifier = Modifier.testTag("artist-subscription").semantics { selected = subscription.subscribed },
        ) {
            val label = when {
                subscription.failed -> R.string.artist_subscription_retry
                subscription.subscribed -> R.string.artist_unsubscribe
                else -> R.string.artist_subscribe
            }
            Text(stringResource(label))
        }
    }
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
