package app.autplay.ui.player

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.playback.presentation.canNavigateQueue
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.ui.HomeSwipeTarget
import app.autplay.ui.HomeSwipeTargets
import app.autplay.ui.PlaybackMotion
import app.autplay.ui.SwipeArrival
import app.autplay.ui.TrackChangeAnimation
import app.autplay.ui.TrackDisplayInfo
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Pixel changes only invalidate the artwork and metadata layers. The controls stay anchored. */
@Stable
internal class MiniPlayerTrackMotion(private val scope: CoroutineScope) {
    var offset by mutableFloatStateOf(0f)
        private set
    var preview by mutableStateOf<HomeSwipeTarget?>(null)
        private set
    var width = 1f
    private var settling: Job? = null
    private var finishing = false
    var awaitingPlayback by mutableStateOf(false)
        private set

    fun drag(distance: Float, available: Boolean, neighbor: HomeSwipeTarget?) {
        if (finishing) return
        settling?.cancel()
        awaitingPlayback = false
        preview = neighbor?.takeIf { available && it.title != null }
        offset = if (available) distance.coerceIn(-width, width)
            else (distance * .15f).coerceIn(-width * .06f, width * .06f)
    }

    fun release(command: (() -> Unit)?) {
        if (finishing) return
        settling?.cancel()
        if (command == null || preview == null) {
            command?.invoke()
            settling = scope.launch { returnToCenter() }
            return
        }
        finishing = true
        awaitingPlayback = true
        command()
        settling = scope.launch {
            animate(offset, sign(offset) * width, animationSpec = tween(PlaybackMotion.MiniSlideMs)) { value, _ -> offset = value }
            finishing = false
            // The new media id replaces this motion. Roll back if playback rejected the skip.
            delay(900)
            returnToCenter()
        }
    }

    private suspend fun returnToCenter() {
        awaitingPlayback = false
        animate(offset, 0f, animationSpec = tween(160)) { value, _ -> offset = value }
        preview = null
    }

    fun arrive(remaining: Float) {
        if (remaining == 0f) return
        offset = remaining
        settling = scope.launch { returnToCenter() }
    }

    fun dispose(arrival: SwipeArrival) {
        arrival.save(preview.takeIf { awaitingPlayback }, offset, width)
        settling?.cancel()
    }
}

@Composable
internal fun rememberMiniPlayerTrackMotion(state: PlaybackPresentationState, animations: Boolean): MiniPlayerTrackMotion {
    val scope = rememberCoroutineScope()
    val motion = remember(state.mediaId, state.previousMediaId, state.nextMediaId, state.canNavigateQueue, animations) {
        MiniPlayerTrackMotion(scope)
    }
    val arrival = remember { SwipeArrival() }
    DisposableEffect(motion) {
        val remaining = arrival.take(state.mediaId, state.localTrackRefId)
        if (animations) motion.arrive(remaining)
        onDispose { motion.dispose(arrival) }
    }
    return motion
}

@Composable
internal fun MiniPlayerTrackAnimation(
    track: TrackDisplayInfo,
    motion: MiniPlayerTrackMotion,
    modifier: Modifier,
    content: @Composable (TrackDisplayInfo, HomeSwipeTarget?) -> Unit,
) {
    BoxWithConstraints(modifier.clipToBounds()) {
        val widthPx = with(LocalDensity.current) { maxWidth.toPx() }
        SideEffect { motion.width = widthPx }
        val moving = Modifier.fillMaxWidth().graphicsLayer { translationX = motion.offset }.testTag("mini-player-track")
        // The preview already fills the slot. Do not crossfade the old title back in on acknowledgement.
        if (motion.awaitingPlayback) {
            Box(moving) { content(track, null) }
        } else {
            TrackChangeAnimation(track, moving) { content(it, null) }
        }
        motion.preview?.let { adjacent ->
            Box(Modifier.matchParentSize().graphicsLayer {
                translationX = if (motion.offset < 0f) motion.offset + size.width else motion.offset - size.width
            }.clearAndSetSemantics {}) {
                content(TrackDisplayInfo(adjacent.key, adjacent.title.orEmpty(), adjacent.artist.orEmpty()), adjacent)
            }
        }
    }
}

@Composable
internal fun Modifier.miniPlayerTrackSwipes(
    state: PlaybackPresentationState,
    swipeTargets: HomeSwipeTargets,
    motion: MiniPlayerTrackMotion,
    animations: Boolean,
    onPrevious: (() -> Unit)?,
    onNext: (() -> Unit)?,
): Modifier {
    val enabled = state.canNavigateQueue && state.mediaId != null
    val previousId = state.previousMediaId?.takeIf { enabled && it != state.mediaId }
    val nextId = state.nextMediaId?.takeIf { enabled && it != state.mediaId }
    val useLibraryNeighbours = enabled && state.previousMediaId == null && state.nextMediaId == null
    val previousTarget = previousId ?: swipeTargets.previous?.key.takeIf { useLibraryNeighbours }
    val nextTarget = nextId ?: swipeTargets.next?.key.takeIf { useLibraryNeighbours }
    val previous by rememberUpdatedState(onPrevious.takeIf { previousTarget != null })
    val next by rememberUpdatedState(onNext.takeIf { nextTarget != null })
    val neighbors by rememberUpdatedState(swipeTargets)
    val previousLabel = stringResource(R.string.player_previous_track)
    val nextLabel = stringResource(R.string.player_next_track)
    return semantics {
        customActions = buildList {
            previous?.let { add(CustomAccessibilityAction(previousLabel) { it(); true }) }
            next?.let { add(CustomAccessibilityAction(nextLabel) { it(); true }) }
        }
    }.pointerInput(motion, previousTarget, nextTarget) {
        awaitEachGesture {
            // Observe before child buttons so a swipe that starts over a button cancels its click.
            val pass = PointerEventPass.Initial
            val down = awaitFirstDown(requireUnconsumed = false, pass = pass)
            val threshold = (size.width * 0.2f).coerceIn(48.dp.toPx(), 80.dp.toPx())
            var horizontal = false
            var command: (() -> Unit)? = null
            try {
                while (true) {
                    val change = awaitPointerEvent(pass).changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    val distance = change.position - down.position
                    if (!horizontal) {
                        if (abs(distance.y) > viewConfiguration.touchSlop && abs(distance.y) >= abs(distance.x)) break
                        horizontal = abs(distance.x) > viewConfiguration.touchSlop &&
                            abs(distance.x) > abs(distance.y) * 1.25f
                    }
                    if (horizontal) {
                        change.consume()
                        val forward = distance.x < 0f
                        val action = if (forward) next else previous
                        if (animations) {
                            val target = if (forward) nextTarget else previousTarget
                            val neighbor = if (forward) neighbors.next else neighbors.previous
                            motion.drag(distance.x, action != null, neighbor?.takeIf { it.key == target })
                        }
                        if (!change.pressed && abs(distance.x) >= threshold && action != null) {
                            command = { if (forward) next?.invoke() else previous?.invoke() }
                        }
                    }
                    if (!change.pressed) break
                }
            } finally {
                if (horizontal && animations) motion.release(command) else command?.invoke()
            }
        }
    }
}
