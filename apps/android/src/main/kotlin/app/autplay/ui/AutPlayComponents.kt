package app.autplay.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.autplay.R

@Composable
public fun AutPlayPlatformIcon(
    icon: AutPlayIcon,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = androidx.compose.material3.LocalContentColor.current,
) {
    Icon(
        painter = painterResource(platformIconResource(icon)),
        contentDescription = contentDescription,
        modifier = modifier,
        tint = tint,
    )
}

@Composable
public fun AutPlayIconButton(
    icon: AutPlayIcon,
    @StringRes labelRes: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color? = null,
) {
    val label = stringResource(labelRes)
    val press = when (icon) {
        AutPlayIcon.Favorite, AutPlayIcon.FavoriteFilled, AutPlayIcon.HeartOff, AutPlayIcon.HeartOffFilled,
        AutPlayIcon.Play, AutPlayIcon.Pause, AutPlayIcon.Next, AutPlayIcon.Previous ->
            remember { MutableInteractionSource() }
        else -> null
    }
    IconButton(
        interactionSource = press,
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .size(AutPlayTokens.dimensions.minimumTouchTarget)
            .semantics { contentDescription = label },
    ) {
        val glyph = Modifier.size(24.dp)
        AutPlayPlatformIcon(icon, null, if (press == null) glyph else glyph.playbackPress(press),
            tint ?: androidx.compose.material3.LocalContentColor.current)
    }
}

@Composable
internal fun AutPlayDropdownMenuItem(
    text: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    // Material menu items use their own ripple instead of LocalIndication.
    DropdownMenuItem(
        text = text,
        onClick = onClick,
        modifier = modifier.clip(RoundedCornerShape(AutPlayTokens.dimensions.compactRadius)),
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        enabled = enabled,
    )
}

@Composable
public fun AutPlayArtwork(
    title: String,
    modifier: Modifier = Modifier,
    size: Dp = 56.dp,
    painter: Painter? = null,
    trackId: String? = null,
    catalogCoverId: String? = null,
) {
    val artworkPainter = painter ?: rememberTrackArtwork(trackId) ?: rememberCatalogCover(catalogCoverId)
    val shape = MaterialTheme.shapes.small
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .semantics { contentDescription = title },
        contentAlignment = Alignment.Center,
    ) {
        if (artworkPainter == null) {
            AutPlayArtworkPlaceholder(title, Modifier.fillMaxSize())
        } else {
            Image(painter = artworkPainter, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

@Composable
public fun AutPlayCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val interaction = if (onClick == null) modifier else modifier.clickable(role = Role.Button, onClick = onClick)
    Surface(
        modifier = interaction
            .fillMaxWidth()
            .border(1.dp, AutPlayTokens.colors.border.copy(alpha = 0.55f), MaterialTheme.shapes.large),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
    ) {
        Box(Modifier.padding(16.dp)) { content() }
    }
}

@Composable
public fun AutPlaySectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth().semantics { heading() },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        if (actionLabel != null && onAction != null) {
            androidx.compose.material3.TextButton(
                onClick = onAction,
                modifier = Modifier.heightIn(min = AutPlayTokens.dimensions.minimumTouchTarget),
            ) { Text(actionLabel) }
        }
    }
}

@Composable
public fun AutPlayChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Surface(
        modifier = modifier
            .heightIn(min = AutPlayTokens.dimensions.minimumTouchTarget)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                role = Role.Button
                if (!enabled) disabled()
            },
        shape = CircleShape,
        color = if (selected) MaterialTheme.colorScheme.primary else AutPlayTokens.colors.raisedSurface,
        border = androidx.compose.foundation.BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else AutPlayTokens.colors.border),
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

public enum class AutPlayStateKind { Loading, Empty, Offline, Error, PermissionRevoked, PlaybackUnavailable }

@Composable
public fun AutPlayStateSurface(
    kind: AutPlayStateKind,
    message: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val title = stringResource(
        when (kind) {
            AutPlayStateKind.Loading -> R.string.state_loading_title
            AutPlayStateKind.Empty -> R.string.state_empty_title
            AutPlayStateKind.Offline -> R.string.state_offline_title
            AutPlayStateKind.Error -> R.string.state_error_title
            AutPlayStateKind.PermissionRevoked -> R.string.state_permission_title
            AutPlayStateKind.PlaybackUnavailable -> R.string.state_playback_unavailable_title
        },
    )
    AutPlayCard(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(message, style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText)
            if (actionLabel != null && onAction != null) {
                Button(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp)) { Text(actionLabel) }
            }
        }
    }
}

private fun platformIconResource(icon: AutPlayIcon): Int = when (icon) {
    AutPlayIcon.Home -> R.drawable.ic_autplay_home
    AutPlayIcon.Search -> R.drawable.ic_autplay_search
    AutPlayIcon.Library -> R.drawable.ic_autplay_library
    AutPlayIcon.Album -> R.drawable.ic_autplay_album
    AutPlayIcon.Playlist, AutPlayIcon.History -> R.drawable.ic_autplay_list
    AutPlayIcon.Download -> R.drawable.ic_autplay_download
    AutPlayIcon.Downloaded -> R.drawable.ic_autplay_downloaded
    AutPlayIcon.Storage -> R.drawable.ic_autplay_storage
    AutPlayIcon.Import -> R.drawable.ic_autplay_upload
    AutPlayIcon.Play -> R.drawable.ic_autplay_play
    AutPlayIcon.Wave -> R.drawable.ic_autplay_wave
    AutPlayIcon.CollectionWave -> R.drawable.ic_autplay_collection_wave
    AutPlayIcon.ListeningRoom -> R.drawable.ic_autplay_listening_room
    AutPlayIcon.Sync -> R.drawable.ic_autplay_sync
    AutPlayIcon.Settings -> R.drawable.ic_autplay_settings
    AutPlayIcon.Server -> R.drawable.ic_autplay_server
    AutPlayIcon.Invitation -> R.drawable.ic_autplay_invitation
    AutPlayIcon.Menu -> R.drawable.ic_autplay_menu
    AutPlayIcon.Profile -> R.drawable.ic_autplay_profile
    AutPlayIcon.Devices -> R.drawable.ic_autplay_devices
    AutPlayIcon.Info -> R.drawable.ic_autplay_info
    AutPlayIcon.Privacy -> R.drawable.ic_autplay_lock
    AutPlayIcon.Back -> R.drawable.ic_autplay_back
    AutPlayIcon.Pause -> R.drawable.ic_autplay_pause
    AutPlayIcon.Previous -> R.drawable.ic_autplay_previous
    AutPlayIcon.Next -> R.drawable.ic_autplay_next
    AutPlayIcon.Shuffle -> R.drawable.ic_autplay_shuffle
    AutPlayIcon.Repeat -> R.drawable.ic_autplay_repeat
    AutPlayIcon.Check -> R.drawable.ic_autplay_check
    AutPlayIcon.Favorite -> R.drawable.ic_autplay_favorite
    AutPlayIcon.FavoriteFilled -> R.drawable.ic_autplay_favorite_filled
    AutPlayIcon.HeartOff -> R.drawable.ic_autplay_heart_off
    AutPlayIcon.HeartOffFilled -> R.drawable.ic_autplay_heart_off_filled
    AutPlayIcon.ThumbUp -> R.drawable.ic_autplay_thumb_up
    AutPlayIcon.ThumbDown -> R.drawable.ic_autplay_thumb_down
    AutPlayIcon.Timer -> R.drawable.ic_autplay_timer
    AutPlayIcon.Sun -> R.drawable.ic_autplay_sun
    AutPlayIcon.Moon -> R.drawable.ic_autplay_moon
    AutPlayIcon.ChevronDown -> R.drawable.ic_autplay_chevron_down
    AutPlayIcon.Edit -> R.drawable.ic_autplay_edit
    AutPlayIcon.Share -> R.drawable.ic_autplay_share
    AutPlayIcon.Drag -> R.drawable.ic_autplay_drag
    AutPlayIcon.Close -> R.drawable.ic_autplay_close
    AutPlayIcon.Delete -> R.drawable.ic_autplay_delete
}
