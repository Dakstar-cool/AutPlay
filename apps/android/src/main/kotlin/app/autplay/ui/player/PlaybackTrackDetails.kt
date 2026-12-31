package app.autplay.ui.player

import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.LifecycleStartEffect
import app.autplay.R
import app.autplay.application.artist.ArtistSummary
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.playback.presentation.canSeek
import app.autplay.ui.ArtistAvatar
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.formatDuration
import app.autplay.ui.rememberPlaybackArtistPortrait
import app.autplay.ui.rememberInterfaceAnimationsEnabled
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun PlaybackTrackMetadata(
    title: String,
    artist: String?,
    artists: List<ArtistSummary>,
    testTagPrefix: String,
    onOpenArtists: (() -> Unit)?,
    trackId: String?,
    modifier: Modifier = Modifier,
    onOpenTitle: (() -> Unit)? = null,
    titleTestTag: String = "$testTagPrefix-track-title",
    actions: (@Composable () -> Unit)? = null,
) {
    val name = artist?.takeIf { it.isNotBlank() } ?: if (artists.isNotEmpty()) {
        artists.joinToString(", ") { it.name }
    } else stringResource(R.string.player_unknown_artist)
    val openArtistLabel = stringResource(R.string.detail_open_artist)
    val nameAction = if (onOpenArtists == null) Modifier else Modifier
        .clickable(onClickLabel = openArtistLabel, onClick = onOpenArtists)
    val titleAction = if (onOpenTitle == null) Modifier else Modifier.fillMaxWidth()
        .clickable(onClickLabel = stringResource(R.string.player_open_track_album), onClick = onOpenTitle)
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlaybackArtistAvatars(name, artists, testTagPrefix, onOpenArtists, trackId)
        Column(Modifier.weight(1f)) {
            MarqueeTrackTitle(title, Modifier.testTag(titleTestTag).then(titleAction))
            Text(
                name,
                Modifier.testTag("$testTagPrefix-open-artist").then(nameAction),
                style = MaterialTheme.typography.bodyLarge,
                color = if (onOpenArtists == null) AutPlayTokens.colors.mutedText else MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        actions?.invoke()
    }
}

@Composable
private fun PlaybackArtistAvatars(
    name: String,
    artists: List<ArtistSummary>,
    testTagPrefix: String,
    onOpenArtists: (() -> Unit)?,
    trackId: String?,
) {
    val openArtistLabel = stringResource(R.string.detail_open_artist)
    val avatarAction = if (onOpenArtists == null) Modifier else Modifier
        .clickable(role = Role.Button, onClickLabel = openArtistLabel, onClick = onOpenArtists)
        .semantics { contentDescription = name }
    val first = artists.firstOrNull()
    val second = artists.getOrNull(1)
    Box(Modifier.width(if (second == null) 48.dp else 72.dp).height(48.dp)
        .testTag("$testTagPrefix-artist-avatar").then(avatarAction)) {
        if (second != null) {
            ArtistCreditAvatar(second, Modifier.align(Alignment.CenterEnd)
                .testTag("$testTagPrefix-secondary-avatar").clearAndSetSemantics {}, trackId)
        }
        val topAvatar = Modifier.align(Alignment.CenterStart).zIndex(1f)
            .then(if (second == null) Modifier else Modifier.border(2.dp, MaterialTheme.colorScheme.surface, CircleShape))
            .testTag("$testTagPrefix-primary-avatar").clearAndSetSemantics {}
        if (first == null) ArtistAvatar(name, rememberPlaybackArtistPortrait(name, null, trackId), topAvatar)
        else ArtistCreditAvatar(first, topAvatar, trackId)
    }
}

@Composable
internal fun ArtistCreditAvatar(artist: ArtistSummary, modifier: Modifier = Modifier, trackId: String? = null) {
    val portrait = rememberPlaybackArtistPortrait(artist.name, artist, trackId)
    ArtistAvatar(artist.name, portrait, modifier)
}

@Composable
internal fun MarqueeTrackTitle(
    title: String,
    modifier: Modifier = Modifier,
    animations: Boolean = rememberInterfaceAnimationsEnabled(),
    style: TextStyle = MaterialTheme.typography.titleLarge,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    val velocity = if (LocalLayoutDirection.current == LayoutDirection.Rtl) (-32).dp else 32.dp
    key(title) {
        Text(
            title,
            modifier = if (animations) modifier.basicMarquee(
                iterations = Int.MAX_VALUE,
                repeatDelayMillis = 500,
                spacing = MarqueeSpacing(24.dp),
                velocity = velocity,
            ) else modifier,
            style = style,
            color = color,
            softWrap = false,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun PlaybackTimeline(
    state: PlaybackPresentationState,
    onSeekBegin: (Long) -> Unit = {},
    onSeekUpdate: (Long) -> Unit = {},
    accent: Color = MaterialTheme.colorScheme.primary,
    onSeekCancel: () -> Unit = {},
    buffering: Boolean = false,
    onSeekCommit: (Long) -> Unit,
) {
    if (state.audioMissing) return
    if (state.isLive) {
        Text(stringResource(R.string.player_timeline_live), color = AutPlayTokens.colors.mutedText)
        return
    }
    val duration = state.durationMs?.takeIf { it > 0 }
    if (duration == null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatDuration(state.positionMs), style = MaterialTheme.typography.labelMedium)
            Text(stringResource(R.string.player_timeline_unknown), style = MaterialTheme.typography.labelMedium,
                color = AutPlayTokens.colors.mutedText)
        }
        return
    }
    val canSeek = state.canSeek
    val cancelSeek by rememberUpdatedState(onSeekCancel)
    val input = remember(state.mediaId, duration, canSeek) { TimelineSlider { cancelSeek() } }
    LifecycleStartEffect(input) {
        onStopOrDispose { input.cancel() }
    }
    val displayed = (input.preview ?: state.seekPreviewPositionMs ?: state.positionMs).coerceIn(0, duration)
    val accessibilityState = stringResource(
        R.string.player_progress_description,
        formatDuration(displayed),
        formatDuration(duration),
    )
    val accessibilityLabel = stringResource(R.string.player_seek_description)
    val colors = MaterialTheme.colorScheme
    val played = if (canSeek) accent else colors.onSurface.copy(alpha = .38f)
    val remaining = colors.outline.copy(alpha = .55f)
    val thumbDiameter = 12.dp
    Column(Modifier.fillMaxWidth()) {
        Box {
            Slider(
                value = displayed.toFloat(),
                interactionSource = input,
                onValueChange = { value ->
                    if (canSeek) input.move(value.toLong().coerceIn(0, duration), onSeekBegin, onSeekUpdate)
                },
                onValueChangeFinished = { if (canSeek) input.finish(onSeekCommit) },
                valueRange = 0f..duration.toFloat(),
                enabled = canSeek,
                // Slider reserves the thumb width for its drag geometry. Draw the visible thumb
                // inside the rail layout so their vertical centers use the same coordinates.
                thumb = { Spacer(Modifier.size(thumbDiameter)) },
                track = { slider ->
                    val fraction = (slider.value / duration).coerceIn(0f, 1f)
                    Layout(
                        content = {
                            Box(Modifier.size(thumbDiameter).background(played, CircleShape).testTag("player-seek-thumb"))
                        },
                        modifier = Modifier.fillMaxWidth().height(thumbDiameter).testTag("player-seek-track").drawBehind {
                            val start = if (layoutDirection == LayoutDirection.Rtl) size.width else 0f
                            val end = size.width - start
                            val current = start + (end - start) * fraction
                            val origin = Offset(start, center.y)
                            val stroke = 3.dp.toPx()
                            drawLine(remaining, origin, Offset(end, center.y), stroke, StrokeCap.Round)
                            if (current != start) drawLine(played, origin, Offset(current, center.y), stroke, StrokeCap.Round)
                        },
                    ) { children, constraints ->
                        val thumb = children.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
                        layout(constraints.minWidth, constraints.minHeight) {
                            val x = (constraints.minWidth * fraction - thumb.width / 2f).roundToInt()
                            thumb.placeRelative(x, (constraints.minHeight - thumb.height) / 2)
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth().semantics {
                    contentDescription = accessibilityLabel
                    stateDescription = accessibilityState
                },
            )
            // Material keeps keyboard focus, range semantics and accessibility adjustment.
            // A single touch owner maps absolute positions on the rail, including fast swipes.
            if (canSeek) {
                Spacer(Modifier.matchParentSize().timelineTouches(
                    input, duration, thumbDiameter, onSeekBegin, onSeekUpdate, onSeekCommit,
                ))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatDuration(displayed), style = MaterialTheme.typography.labelMedium, color = colors.onSurface)
            if (buffering) {
                Text(stringResource(R.string.player_buffering),
                    modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.labelMedium, color = AutPlayTokens.colors.mutedText,
                    textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(formatDuration(duration), style = MaterialTheme.typography.labelMedium, color = AutPlayTokens.colors.mutedText)
        }
    }
}

@Composable
private fun Modifier.timelineTouches(
    input: TimelineSlider,
    duration: Long,
    thumbDiameter: androidx.compose.ui.unit.Dp,
    onBegin: (Long) -> Unit,
    onUpdate: (Long) -> Unit,
    onCommit: (Long) -> Unit,
): Modifier {
    val begin by rememberUpdatedState(onBegin)
    val update by rememberUpdatedState(onUpdate)
    val commit by rememberUpdatedState(onCommit)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // Playback ticks replace the callbacks, but only a new timeline invalidates the pointer.
    return pointerInput(input, rtl) {
        val inset = thumbDiameter.roundToPx() / 2f
        fun target(x: Float) = timelinePosition(x, size.width, inset, duration, rtl)
        awaitEachGesture {
            val down = awaitFirstDown()
            var dragging = false
            try {
                input.move(target(down.position.x), begin, update)
                while (input.preview != null) {
                    val change = awaitPointerEvent().changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    val delta = change.position - down.position
                    if (!dragging) {
                        if (abs(delta.y) > viewConfiguration.touchSlop && abs(delta.y) > abs(delta.x)) break
                        dragging = abs(delta.x) > viewConfiguration.touchSlop
                    }
                    if (dragging || !change.pressed) {
                        change.consume()
                        val position = target(change.position.x)
                        if (position != input.preview) input.move(position, begin, update)
                    }
                    if (!change.pressed) {
                        input.finish(commit)
                        break
                    }
                }
            } finally {
                input.cancel()
            }
        }
    }
}

internal fun timelinePosition(x: Float, width: Int, inset: Float, duration: Long, rtl: Boolean): Long {
    val fraction = ((x - inset) / (width - 2 * inset).coerceAtLeast(1f)).coerceIn(0f, 1f)
    return ((if (rtl) 1f - fraction else fraction) * duration).toLong().coerceIn(0, duration)
}

internal class TimelineSlider(
    private val source: MutableInteractionSource = MutableInteractionSource(),
    private val onCancel: () -> Unit = {},
) : MutableInteractionSource by source {
    private var drag: DragInteraction.Start? = null
    var preview by mutableStateOf<Long?>(null)
        private set

    fun move(target: Long, begin: (Long) -> Unit, update: (Long) -> Unit) {
        val wasDragging = preview != null
        preview = target
        if (wasDragging) update(target) else begin(target)
    }

    fun finish(commit: (Long) -> Unit) {
        val target = preview ?: return
        preview = null
        commit(target)
    }

    fun cancel() {
        drag = null
        if (preview == null) return
        preview = null
        onCancel()
    }

    // Slider may call onValueChangeFinished on the same turn as a cancelled drag.
    // Receive cancellation synchronously, including tryEmit during detachment.
    override suspend fun emit(interaction: Interaction) {
        observe(interaction)
        source.emit(interaction)
    }

    override fun tryEmit(interaction: Interaction): Boolean {
        observe(interaction)
        return source.tryEmit(interaction)
    }

    private fun observe(interaction: Interaction) {
        when (interaction) {
            is DragInteraction.Start -> drag = interaction
            is DragInteraction.Stop -> if (interaction.start === drag) drag = null
            is DragInteraction.Cancel -> if (interaction.start === drag) cancel()
        }
    }
}
