package app.autplay.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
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
)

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
    val motion = rememberHomeCarouselMotion(state.playbackKey)
    val playbackAllowed = hasPlaybackTarget && (!state.hasActivePlayback || state.playPauseEnabled)
    val canTogglePlayback = playbackAllowed && !motion.busy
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
    Column(
        modifier = modifier.fillMaxWidth().testTag("home-playback-hero")
            .waveGlow(coverTint, secondaryTint, colors.background)
            .waveArtworkContour(coverTint, secondaryTint)
            .padding(start = 24.dp, end = 24.dp, top = topChromePadding + 12.dp, bottom = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (waveTitle != null) {
            WaveSourceHeader(waveTitle, onReturnToMyWave, returnToMyWaveEnabled)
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
        )
        Text(artist, Modifier.testTag("hero-open-artist").then(artistAction),
            style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
            color = if (onOpenArtist == null) colors.onSurface else colors.primary,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        val duration = playerState.durationMs?.takeIf { it > 0 && !playerState.isLive && playerState.mediaId != null }
        val canSeek = duration != null && playerState.canSeek
        val preview = remember(playerState.mediaId, duration, canSeek) { mutableStateOf<Long?>(null) }
        val position = (preview.value ?: playerState.seekPreviewPositionMs ?: playerState.positionMs)
            .coerceIn(0L, duration ?: 0L)
        val fraction = duration?.let { position.toFloat() / it } ?: 0f
        val controls = Modifier.fillMaxWidth()
        val groupedControls = if (state.isPlaying) controls else controls.clip(CircleShape)
            .background(colors.surfaceContainerHigh.copy(alpha = .82f))
            .border(1.dp, colors.outline.copy(alpha = .32f), CircleShape)
            .trackProgressFill(fraction, progressFillColor())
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
                fraction = if (state.isPlaying) fraction else 0f, showBackground = state.isPlaying,
            )
            HeroIconButton(
                icon = if (state.liked) AutPlayIcon.FavoriteFilled else AutPlayIcon.Favorite,
                label = stringResource(if (state.liked) R.string.action_liked else R.string.action_like),
                enabled = state.trackId != null && !motion.busy, selected = state.liked,
                framed = state.isPlaying,
                onClick = { state.trackId?.let(onLike) },
            )
        }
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
    onOpenArtist: (() -> Unit)? = null,
    firstWaveHint: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val play = if ((state.hasActivePlayback && state.playPauseEnabled) || (!state.hasActivePlayback && state.trackId != null)) {
        stringResource(R.string.action_play)
    } else waveTitle
    Column(
        modifier.fillMaxWidth().waveGlow(Color(0xFFD26539), Color(0xFFB85083), colors.background)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        Spacer(Modifier.height(32.dp))
        if (onReturnToMyWave == null) WaveHeadline(waveTitle)
        else WaveSourceHeader(waveTitle, onReturnToMyWave, waveAllowed, headline = true)
        Surface(
            onClick = onPlay, enabled = enabled, shape = CircleShape,
            color = if (enabled) colors.primary else colors.surfaceContainerHigh,
            contentColor = if (enabled) colors.onPrimary else colors.onSurfaceVariant,
            modifier = Modifier.size(84.dp).testTag("home-my-wave")
                .semantics { contentDescription = play; role = Role.Button },
        ) {
            Box(contentAlignment = Alignment.Center) { AutPlayPlatformIcon(AutPlayIcon.Play, null, Modifier.size(36.dp)) }
        }
        val trackTitle = state.title?.takeIf { it.isNotBlank() }
        if (trackTitle != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    TrackProgressTitle(
                        trackTitle, 0f,
                        Modifier.testTag("home-track-title").clickable(
                            enabled = state.hasActivePlayback || waveAllowed,
                            onClickLabel = if (state.hasActivePlayback) null else stringResource(R.string.action_continue),
                            onClick = onOpenTrack,
                        ),
                    )
                    val artist = state.artist
                    if (!artist.isNullOrBlank() && onOpenArtist != null) {
                        Text(
                            artist,
                            Modifier.testTag("hero-open-artist").clickable(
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
                    enabled = true, selected = state.liked, onClick = { onLike(state.trackId) },
                )
            }
        }
        if (firstWaveHint != null) Text(firstWaveHint,
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
        if (!waveAllowed && !emptyLibrary && firstWaveHint == null) Text(stringResource(R.string.home_my_wave_locked),
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun WaveSourceHeader(
    title: String,
    onReturn: (() -> Unit)?,
    enabled: Boolean,
    headline: Boolean = false,
) {
    Row(
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val titleModifier = Modifier.weight(1f, fill = false)
        if (headline) WaveHeadline(title, titleModifier)
        else Text(title, modifier = titleModifier, style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (onReturn != null) {
            val label = stringResource(R.string.home_return_my_wave)
            IconButton(onClick = onReturn, enabled = enabled,
                modifier = Modifier.testTag("home-close-wave").semantics { contentDescription = label }) {
                Text("\u00D7", style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.semantics { hideFromAccessibility() })
            }
        }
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
) {
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    val seek by rememberUpdatedState(onSeek)
    fun targetAt(x: Float, width: Int, length: Long): Long {
        val fraction = (x / width).coerceIn(0f, 1f)
        return (length * (if (rtl) 1f - fraction else fraction)).toLong()
    }
    val progress = if (duration == null) Modifier else {
        val description = stringResource(R.string.player_progress_description, formatDuration(position), formatDuration(duration))
        Modifier.semantics {
            progressBarRangeInfo = ProgressBarRangeInfo(position.toFloat(), 0f..duration.toFloat())
            stateDescription = description
            if (canSeek) setProgress { value -> seek(value.toLong().coerceIn(0, duration)); true }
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
    TrackProgressTitle(title, fraction,
        modifier.testTag("home-track-title").then(progress)
            .then(if (canSeek || onClick == null) Modifier else Modifier.clickable(onClick = onClick)),
        showBackground = showBackground)
}

@Composable
internal fun TrackProgressTitle(title: String, fraction: Float, modifier: Modifier = Modifier, showBackground: Boolean = true) {
    val base = MaterialTheme.colorScheme.surfaceContainerHigh
    val track = if (showBackground) modifier.clip(CircleShape).background(base) else modifier
    Box(track.heightIn(min = 52.dp)
        .trackProgressFill(fraction, progressFillColor())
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

private fun Modifier.trackProgressFill(fraction: Float, fill: Color): Modifier = drawBehind {
    val width = size.width * fraction.coerceIn(0f, 1f)
    if (width > 0f) {
        val left = if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) size.width - width else 0f
        drawRect(fill, Offset(left, 0f), Size(width, size.height))
    }
}

@Composable
private fun WaveHeadline(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.widthIn(max = 540.dp), textAlign = TextAlign.Center,
        style = MaterialTheme.typography.displaySmall.copy(fontSize = 46.sp, lineHeight = 48.sp,
            fontWeight = FontWeight.Bold, letterSpacing = (-1).sp),
        maxLines = 3, overflow = TextOverflow.Ellipsis)
}

private fun Modifier.waveGlow(accent: Color, secondary: Color, base: Color): Modifier = drawWithCache {
    val intensity = if (base.luminance() < .5f) .64f else .33f
    val warm = Brush.radialGradient(
        0f to accent.copy(alpha = intensity), .40f to accent.copy(alpha = intensity * .86f), .72f to accent.copy(alpha = intensity * .38f), 1f to accent.copy(alpha = 0f),
        center = Offset(size.width * .38f, size.height * .53f), radius = size.minDimension * .68f,
    )
    val halo = Brush.radialGradient(
        0f to secondary.copy(alpha = intensity * .88f), .46f to secondary.copy(alpha = intensity * .7f), 1f to secondary.copy(alpha = 0f),
        center = Offset(size.width * .72f, size.height * .54f), radius = size.minDimension * .65f,
    )
    val edge = Brush.verticalGradient(0f to base, .16f to base.copy(alpha = 0f),
        .82f to base.copy(alpha = 0f), 1f to base)
    onDrawBehind {
        drawRect(base)
        drawRect(halo)
        drawRect(warm)
        drawRect(edge)
    }
}

private fun Modifier.waveArtworkContour(accent: Color, secondary: Color): Modifier = drawWithCache {
    val half = minOf(size.width * .42f, 230.dp.toPx())
    val center = size.width / 2f
    val height = size.height
    val outline = Path().apply {
        moveTo(center - half * .95f, height * .48f)
        cubicTo(center - half * .98f, height * .12f, center - half * .5f, height * .04f, center, height * .19f)
        cubicTo(center + half * .57f, height * .24f, center + half * 1.15f, height * .44f, center + half * .93f, height * .62f)
        cubicTo(center + half * .71f, height * .84f, center - half * .42f, height * .97f, center - half * .82f, height * .71f)
        cubicTo(center - half * .92f, height * .63f, center - half * .96f, height * .58f, center - half * .95f, height * .48f)
        close()
    }
    val halo = Brush.linearGradient(listOf(accent.copy(alpha = .09f), secondary.copy(alpha = .12f)))
    val edge = Brush.linearGradient(listOf(accent.copy(alpha = .44f), secondary.copy(alpha = .53f)))
    onDrawBehind {
        drawPath(outline, halo, style = Stroke(width = 13.dp.toPx()))
        drawPath(outline, halo, style = Stroke(width = 6.dp.toPx()))
        drawPath(outline, edge, style = Stroke(width = 1.2.dp.toPx()))
    }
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
                modifier = Modifier.size(24.dp),
                tint = if (selected == true) trackPreferenceTint(MaterialTheme.colorScheme.background)
                    else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
