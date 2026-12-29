package app.autplay.ui.playlist

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import app.autplay.ui.PlaybackMotion
import app.autplay.ui.rememberInterfaceAnimationsEnabled
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Once a gesture belongs to the list it stays there, even if the header comes back into view. */
internal class PlaylistPull(
    firstIndex: Int,
    firstOffset: Int,
    canScrollBack: Boolean,
    private val slop: Float,
    private val threshold: Float,
) {
    var rejected = firstIndex != 0 || firstOffset != 0 || canScrollBack
        private set
    var claimed = false
        private set

    fun update(dx: Float, dy: Float) {
        if (rejected || claimed || maxOf(abs(dx), abs(dy)) <= slop) return
        claimed = dy > abs(dx) * 1.25f
        rejected = !claimed
    }

    fun shouldExit(dx: Float, dy: Float): Boolean = claimed && dy >= threshold && dy > abs(dx) * 1.25f
}

@Composable
internal fun Modifier.playlistSwipeBack(state: LazyListState, onBack: (() -> Unit)?): Modifier {
    if (onBack == null) return this
    val back = rememberUpdatedState(onBack)
    val animations = rememberInterfaceAnimationsEnabled()
    val offset = remember(state, animations) { mutableFloatStateOf(0f) }
    return clipToBounds().pointerInput(state, animations) {
        val threshold = 72.dp.toPx()
        val slop = viewConfiguration.touchSlop
        coroutineScope {
            var settle: Job? = null
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val pull = PlaylistPull(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset,
                    state.canScrollBackward, slop, threshold)
                if (pull.rejected || down.isConsumed) return@awaitEachGesture
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.singleOrNull() ?: break
                        if (change.id != down.id || change.isConsumed || state.canScrollBackward) break
                        val delta = change.position - down.position
                        if (!change.pressed) {
                            if (pull.claimed) change.consume()
                            if (pull.shouldExit(delta.x, delta.y)) back.value()
                            break
                        }
                        pull.update(delta.x, delta.y)
                        if (pull.rejected) break
                        if (pull.claimed) {
                            change.consume()
                            if (animations) {
                                settle?.cancel()
                                val distance = (delta.y - slop).coerceAtLeast(0f)
                                offset.floatValue = threshold * distance / (threshold + distance)
                            }
                        } else {
                            // A child or the list can take ownership before vertical touch slop.
                            if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) break
                        }
                    }
                } finally {
                    if (pull.claimed && offset.floatValue > 0f) {
                        settle = launch {
                            animate(offset.floatValue, 0f, animationSpec = tween(PlaybackMotion.MiniSlideMs)) { y, _ ->
                                offset.floatValue = y
                            }
                        }
                    }
                }
            }
        }
    }.graphicsLayer { translationY = offset.floatValue }
}
