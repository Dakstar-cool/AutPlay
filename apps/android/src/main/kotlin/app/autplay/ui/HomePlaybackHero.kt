package app.autplay.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import app.autplay.ui.player.ArtworkPalette
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import app.autplay.playback.presentation.canSeek
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.playback.ArtistPlayback
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.playback.presentation.canNavigateQueue
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.playback.presentation.canTogglePlayPause
import app.autplay.playback.presentation.hasPlayIntent

public data class HomePlaybackHeroUiState(
    public val trackId: String?,
    public val title: String?,
    public val artist: String?,
    public val isPlaying: Boolean,
    public val hasActivePlayback: Boolean,
    public val liked: Boolean,
    public val playPauseEnabled: Boolean = true,
    public val playbackKey: String? = trackId,
    public val queueArtist: String? = null,
    public val isPersonalWave: Boolean = false,
    public val waveGenre: String? = null,
    public val albumWave: app.autplay.application.recommendation.AlbumWave? = null,
    public val unfamiliarOnly: Boolean = false,
) {
    public val offersWaveReturn: Boolean
        get() = waveGenre != null || albumWave != null || queueArtist != null
}

public fun buildHomePlaybackHeroUiState(
    homeState: HomeScreenUiState,
    playerState: PlaybackPresentationState,
    currentTrackRefId: String?,
    currentTrackLiked: Boolean,
): HomePlaybackHeroUiState {
    if (playerState.mediaId != null) {
        val source = (playerState.context as? ActiveQueueContext.Loaded)
            ?.takeIf { it.currentEntryId == playerState.mediaId && it.queueType == "USER" }?.sourceContextId
        return HomePlaybackHeroUiState(
            trackId = currentTrackRefId,
            title = playerState.title,
            artist = playerState.artist,
            isPlaying = playerState.hasPlayIntent,
            hasActivePlayback = true,
            liked = currentTrackLiked,
            playPauseEnabled = playerState.canTogglePlayPause,
            playbackKey = playerState.mediaId,
            queueArtist = ArtistPlayback.from(playerState.context, playerState.mediaId)?.name,
            isPersonalWave = PersonalWaveSession.isPersonalQueue(source),
            waveGenre = PersonalWaveSession.genreOf(source),
            albumWave = PersonalWaveSession.albumOf(source),
            unfamiliarOnly = PersonalWaveSession.isUnfamiliar(source),
        )
    }
    val fallback = homeState.continueListening?.let {
        HomeTrackUiItem(it.trackId, it.title, it.artist)
    } ?: homeState.recentlyPlayed.firstOrNull()
    return HomePlaybackHeroUiState(
        trackId = fallback?.id,
        title = fallback?.title,
        artist = fallback?.artist,
        isPlaying = false,
        hasActivePlayback = false,
        liked = fallback?.id in homeState.likedTrackIds,
        playPauseEnabled = fallback != null,
    )
}

@Composable
public fun HomePlaybackHero(
    state: HomePlaybackHeroUiState,
    localMode: Boolean,
    onOpenPlayer: () -> Unit,
    onPlayTrack: (String) -> Unit,
    onTogglePlayPause: () -> Unit,
    onLike: (String) -> Unit,
    modifier: Modifier = Modifier,
    topChromePadding: Dp = 0.dp,
    swipeTargets: HomeSwipeTargets = HomeSwipeTargets(),
    onPrevious: () -> Unit = {},
    onNext: () -> Unit = {},
    onOpenArtist: (() -> Unit)? = null,
    playerState: PlaybackPresentationState = PlaybackPresentationState(),
    onSeek: (Long) -> Unit = {},
    artists: List<ArtistSummary> = emptyList(),
    waveTitle: String? = null,
    onReturnToMyWave: (() -> Unit)? = null,
    returnToMyWaveEnabled: Boolean = true,
) {
    val title = state.title?.takeIf(String::isNotBlank) ?: stringResource(R.string.track_untitled)
    val artist = state.artist?.takeIf(String::isNotBlank) ?: if (artists.isNotEmpty()) {
        artists.joinToString(", ") { it.name }
    } else stringResource(R.string.player_unknown_artist)
    val hasPlaybackTarget = state.hasActivePlayback || state.trackId != null
    val motion = rememberHomeCarouselMotion(state.playbackKey, state.trackId)
    val playbackAllowed = hasPlaybackTarget && (!state.hasActivePlayback || state.playPauseEnabled)
    val canTogglePlayback = playbackAllowed && (!motion.busy || state.hasActivePlayback && state.isPlaying)
    val playLabel = stringResource(if (state.isPlaying) R.string.action_pause else R.string.action_play)
    val openTarget = {
        if (state.hasActivePlayback) onOpenPlayer() else state.trackId?.let(onPlayTrack)
        Unit
    }
    val colors = MaterialTheme.colorScheme
    val bitmap = rememberTrackOrArtistArtworkBitmap(state.trackId, artist, artists.firstOrNull())
    val palette = app.autplay.ui.player.rememberArtworkPalette(bitmap)
    val coverTint = palette?.dominant ?: AutPlayAccent.Violet.darkPrimary
    val secondaryTint = palette?.accent ?: colors.primary
    val transportColors = rememberMistColors(coverTint, secondaryTint)
    Column(
        modifier = modifier.fillMaxWidth().testTag("home-playback-hero")
            .padding(start = 24.dp, end = 24.dp, top = topChromePadding + 12.dp, bottom = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (waveTitle != null) {
            Text(waveTitle, color = colors.onSurface, style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        val artistAction = if (onOpenArtist == null) Modifier else Modifier.clickable(
            onClickLabel = stringResource(R.string.detail_open_artist), onClick = onOpenArtist,
        )
        HomeArtworkCarousel(
            title = title, targets = swipeTargets, motion = motion,
            enabled = state.trackId != null &&
                (if (playerState.mediaId == null) playbackAllowed else playerState.canNavigateQueue),
            canOpen = hasPlaybackTarget,
            onOpen = openTarget, onPrevious = onPrevious, onNext = onNext,
            compactCover = true, artworkPainter = rememberArtworkPainter(bitmap),
            artworkRing = { ringModifier ->
                Box(ringModifier.waveArtworkContour(coverTint, secondaryTint, playerState.isPlaying, expanded = true))
            },
        )
        Text(artist, Modifier.testTag("hero-open-artist").then(artistAction),
            style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
            color = colors.onSurface,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        val duration = playerState.durationMs?.takeIf { it > 0 && !playerState.isLive && playerState.mediaId != null }
        val canSeek = duration != null && playerState.canSeek
        val preview = remember(playerState.mediaId, duration, canSeek) { mutableStateOf<Long?>(null) }
        val position = (preview.value ?: playerState.seekPreviewPositionMs ?: playerState.positionMs)
            .coerceIn(0L, duration ?: 0L)
        val fraction = duration?.let { position.toFloat() / it } ?: 0f
        val controls = Modifier.fillMaxWidth()
        val groupedControls = if (state.isPlaying) controls else controls.clip(CircleShape)
            .background(colors.surfaceContainerHigh.copy(alpha = .66f))
            .border(1.dp, colors.outline.copy(alpha = .32f), CircleShape)
            .trackProgressFill(fraction, progressFillColor(), transportColors)
            .testTag("home-paused-transport")
        Row(
            groupedControls, horizontalArrangement = Arrangement.spacedBy(if (state.isPlaying) 8.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HeroIconButton(
                icon = if (state.isPlaying) AutPlayIcon.Pause else AutPlayIcon.Play,
                label = playLabel, enabled = canTogglePlayback,
                framed = state.isPlaying,
                onClick = { if (state.hasActivePlayback) onTogglePlayPause() else state.trackId?.let(onPlayTrack) },
            )
            HomeTrackTitle(
                title, duration, position, canSeek, preview, playerState.mediaId, onSeek,
                Modifier.weight(1f), openTarget.takeIf { hasPlaybackTarget },
                fraction = if (state.isPlaying) fraction else 0f, showBackground = state.isPlaying, palette = transportColors,
            )
            HeroIconButton(
                icon = if (state.liked) AutPlayIcon.FavoriteFilled else AutPlayIcon.Favorite,
                label = stringResource(if (state.liked) R.string.action_liked else R.string.action_like),
                enabled = state.trackId != null && !motion.busy, selected = state.liked,
                framed = state.isPlaying,
                onClick = { state.trackId?.let(onLike) },
            )
        }
        if (onReturnToMyWave != null) ReturnToMyWaveButton(returnToMyWaveEnabled, onReturnToMyWave)
    }
}

@Composable
internal fun HomeWaveStartHero(
    state: HomePlaybackHeroUiState,
    waveTitle: String,
    emptyLibrary: Boolean,
    enabled: Boolean,
    waveAllowed: Boolean,
    onPlay: () -> Unit,
    onOpenTrack: () -> Unit,
    onLike: (String) -> Unit,
    modifier: Modifier = Modifier,
    onReturnToMyWave: (() -> Unit)? = null,
    returnToMyWaveEnabled: Boolean = waveAllowed,
    onOpenArtist: (() -> Unit)? = null,
    firstWaveHint: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val play = if ((state.hasActivePlayback && state.playPauseEnabled) || (!state.hasActivePlayback && state.trackId != null)) {
        stringResource(R.string.action_play)
    } else waveTitle
    Column(
        modifier.fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(Modifier.matchParentSize().waveArtworkContour(
                colors.primary, colors.tertiary, playing = false, start = true, expanded = true,
            ))
            Column(Modifier.padding(vertical = 70.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(24.dp)) {
                WaveHeadline(waveTitle)
                Surface(
                    onClick = onPlay, enabled = enabled, shape = CircleShape,
                    color = colors.onSurface.copy(alpha = if (enabled) .20f else .09f),
                    contentColor = if (enabled) colors.onSurface else colors.onSurfaceVariant,
                    border = BorderStroke(1.dp, colors.onSurface.copy(alpha = .24f)),
                    modifier = Modifier.size(84.dp).testTag("home-my-wave")
                        .semantics { contentDescription = play; role = Role.Button },
                ) {
                    Box(contentAlignment = Alignment.Center) { AutPlayPlatformIcon(AutPlayIcon.Play, null, Modifier.size(36.dp)) }
                }
            }
        }
        val trackTitle = state.title?.takeIf { it.isNotBlank() }
        if (trackTitle != null) {
            Row(Modifier.fillMaxWidth().clip(CircleShape)
                .background(colors.surfaceContainer.copy(alpha = .64f)).padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    TrackProgressTitle(
                        trackTitle, 0f,
                        Modifier.testTag("home-track-title").clickable(
                            enabled = state.hasActivePlayback || waveAllowed,
                            onClickLabel = if (state.hasActivePlayback) null else stringResource(R.string.action_continue),
                            onClick = onOpenTrack,
                        ),
                        showBackground = false,
                    )
                    val artist = state.artist
                    if (!artist.isNullOrBlank() && onOpenArtist != null) {
                        Text(
                            artist,
                            Modifier.padding(start = 12.dp, bottom = 8.dp).testTag("hero-open-artist").clickable(
                                onClickLabel = stringResource(R.string.detail_open_artist), onClick = onOpenArtist,
                            ),
                            color = colors.primary,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (state.trackId != null) HeroIconButton(
                    icon = if (state.liked) AutPlayIcon.FavoriteFilled else AutPlayIcon.Favorite,
                    label = stringResource(if (state.liked) R.string.action_liked else R.string.action_like),
                    enabled = true, selected = state.liked, framed = false, onClick = { onLike(state.trackId) },
                )
            }
        }
        if (onReturnToMyWave != null) ReturnToMyWaveButton(returnToMyWaveEnabled, onReturnToMyWave)
        if (firstWaveHint != null) Text(firstWaveHint,
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
        if (!waveAllowed && !emptyLibrary && firstWaveHint == null) Text(stringResource(R.string.home_my_wave_locked),
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun UnfamiliarWaveChip(active: Boolean, pending: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    val action = stringResource(if (active) R.string.home_return_my_wave else R.string.home_unfamiliar_wave_start)
    FilterChip(
        selected = active,
        enabled = enabled && !pending,
        onClick = { if (enabled && !pending) onToggle() },
        shape = CircleShape,
        modifier = Modifier.heightIn(min = 48.dp).testTag("home-unfamiliar-wave").semantics {
            selected = active
            liveRegion = LiveRegionMode.Polite
            if (enabled && !pending) onClick(label = action, action = null)
        },
        leadingIcon = if (active) {
            { AutPlayPlatformIcon(AutPlayIcon.Check, null, Modifier.size(18.dp)) }
        } else null,
        label = {
            Text(stringResource(if (pending) R.string.home_unfamiliar_wave_loading else R.string.home_unfamiliar_wave))
        },
    )
}

@Composable
private fun ReturnToMyWaveButton(enabled: Boolean, onReturn: () -> Unit) {
    val label = stringResource(R.string.home_return_my_wave)
    FilledTonalButton(
        onClick = { if (enabled) onReturn() },
        enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp).testTag("home-return-my-wave")
            .semantics { contentDescription = label },
        shape = CircleShape,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
    ) {
        AutPlayPlatformIcon(AutPlayIcon.Back, null, Modifier.size(20.dp))
        Text(stringResource(R.string.home_my_wave), modifier = Modifier.padding(start = 8.dp),
            style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
}

@Composable
private fun HomeTrackTitle(
    title: String,
    duration: Long?,
    position: Long,
    canSeek: Boolean,
    preview: androidx.compose.runtime.MutableState<Long?>,
    mediaId: String?,
    onSeek: (Long) -> Unit,
    modifier: Modifier,
    onClick: (() -> Unit)?,
    fraction: Float,
    showBackground: Boolean,
    palette: State<ArtworkPalette>,
) {
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    val seek by rememberUpdatedState(onSeek)
    // The preview belongs to one (mediaId, duration, canSeek) timeline, not a position tick.
    val currentPreview by rememberUpdatedState(preview)
    fun targetAt(x: Float, width: Int, length: Long): Long {
        val fraction = (x / width).coerceIn(0f, 1f)
        return (length * (if (rtl) 1f - fraction else fraction)).toLong()
    }
    val progress = if (duration == null) Modifier else {
        val description = stringResource(R.string.player_progress_description, formatDuration(position), formatDuration(duration))
        Modifier.semantics {
            progressBarRangeInfo = ProgressBarRangeInfo(position.toFloat(), 0f..duration.toFloat())
            stateDescription = description
            if (canSeek) setProgress { value ->
                if (currentPreview !== preview || !value.isFinite()) return@setProgress false
                onSeek(value.toLong().coerceIn(0, duration))
                true
            }
        }.then(if (!canSeek) Modifier else Modifier.pointerInput(mediaId, duration, rtl) {
            detectTapGestures { offset -> seek(targetAt(offset.x, size.width, duration)) }
        }.pointerInput(mediaId, duration, rtl) {
            detectHorizontalDragGestures(
                onDragEnd = { preview.value?.let(seek); preview.value = null },
                onDragCancel = { preview.value = null },
            ) { change, _ ->
                preview.value = targetAt(change.position.x, size.width, duration)
                change.consume()
            }
        })
    }
    // Android routes delayed accessibility actions by virtual node ID.
    key(mediaId, duration, canSeek) {
        TrackProgressTitle(title, fraction,
            modifier.testTag("home-track-title").then(progress)
                .then(if (canSeek || onClick == null) Modifier else Modifier.clickable(onClick = onClick)),
            showBackground = showBackground, palette = palette)
    }
}

@Composable
internal fun TrackProgressTitle(
    title: String, fraction: Float, modifier: Modifier = Modifier, showBackground: Boolean = true,
    palette: State<ArtworkPalette>? = null,
) {
    val base = MaterialTheme.colorScheme.surfaceContainerHigh
    val track = if (showBackground) modifier.clip(CircleShape).background(base.copy(alpha = .74f)) else modifier
    Box(track.heightIn(min = 52.dp)
        .trackProgressFill(fraction, progressFillColor(), palette)
        .padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
        Text(title, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun progressFillColor(): Color {
    val colors = MaterialTheme.colorScheme
    return colors.primary.copy(alpha = if (colors.surfaceContainerHigh.luminance() > .5f) .21f else .23f)
}

private fun Modifier.trackProgressFill(
    fraction: Float, fill: Color, palette: State<ArtworkPalette>?,
): Modifier = drawBehind {
    val width = size.width * fraction.coerceIn(0f, 1f)
    if (width > 0f) {
        val left = if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) size.width - width else 0f
        val tones = palette?.value
        val from = androidx.compose.ui.graphics.lerp(fill.copy(alpha = 1f), tones?.dominant ?: fill, .60f)
        val to = tones?.accent ?: fill
        drawRect(Brush.linearGradient(listOf(from.copy(alpha = .46f), to.copy(alpha = .32f)),
            end = Offset(size.width, size.height)), Offset(left, 0f), Size(width, size.height))
    }
}

@Composable
private fun WaveHeadline(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.widthIn(max = 540.dp), textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurface,
        style = MaterialTheme.typography.displaySmall.copy(fontSize = 46.sp, lineHeight = 48.sp,
            fontWeight = FontWeight.Bold, letterSpacing = (-1).sp),
        maxLines = 3, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun HeroIconButton(
    icon: AutPlayIcon,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    selected: Boolean? = null,
    framed: Boolean = true,
) {
    val lightSurface = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val press = remember { MutableInteractionSource() }
    Surface(
        shape = CircleShape,
        color = when {
            !framed -> Color.Transparent
            lightSurface -> MaterialTheme.colorScheme.surface.copy(alpha = 0.78f)
            else -> Color.Black.copy(alpha = 0.34f)
        },
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = if (!framed) null else BorderStroke(
            1.dp,
            if (lightSurface) {
                MaterialTheme.colorScheme.outline.copy(alpha = 0.24f)
            } else {
                Color.White.copy(alpha = 0.16f)
            },
        ),
    ) {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            interactionSource = press,
            modifier = Modifier
                .size(AutPlayTokens.dimensions.minimumTouchTarget)
                .semantics {
                    contentDescription = label
                    if (selected != null) this.selected = selected
                },
        ) {
            AutPlayPlatformIcon(
                icon = icon,
                contentDescription = null,
                modifier = Modifier.size(24.dp).playbackPress(press),
                tint = if (selected == true) trackPreferenceTint(MaterialTheme.colorScheme.background)
                    else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
