package app.autplay.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.playback.HomePlaybackRhythm
import app.autplay.playback.PlaybackPulse
import kotlin.math.PI
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

internal const val MinCoverRings = 7
internal const val MaxCoverRings = 28

internal fun coverRingOpacity(index: Int, level: Float): Float {
    if (index < MinCoverRings) return 1f
    val extra = ((level - .12f) / .55f).coerceIn(0f, 1f) * (MaxCoverRings - MinCoverRings)
    val t = (extra - (index - MinCoverRings)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

@Composable
internal fun Modifier.waveArtworkContour(accent: Color, secondary: Color, playing: Boolean): Modifier {
    val active = playing && rememberInterfaceAnimationsEnabled()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val shape = remember { mutableStateOf(PlaybackPulse()) }
    val visible = remember { mutableStateOf(false) }
    // Rotate the ring layer between beats without redrawing the mesh or rotating the cover.
    val started = lifecycle.currentStateFlow.collectAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val angle = if (active && visible.value && started) {
        rememberInfiniteTransition(label = "cover-orbit").animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(durationMillis = 12_000, easing = LinearEasing)),
            label = "cover-angle",
        )
    } else null
    LaunchedEffect(lifecycle, active, visible.value) {
        if (!active || !visible.value) {
            shape.value = PlaybackPulse()
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                var first = true
                HomePlaybackRhythm.liveFrames.distinctUntilChanged().collectLatest { next ->
                    if (first) {
                        first = false
                        shape.value = next
                        return@collectLatest
                    }
                    val from = shape.value
                    val turn = (2 * PI).toFloat()
                    val delta = (next.phase - from.phase + 1.5f * turn) % turn - .5f * turn
                    val start = withFrameNanos { it }
                    val levelDuration = if (next.level > from.level) 180_000_000f else 420_000_000f
                    var levelFraction: Float
                    do {
                        val elapsed = withFrameNanos { (it - start).toFloat() }
                        val fraction = (elapsed / 140_000_000f).coerceIn(0f, 1f)
                        levelFraction = (elapsed / levelDuration).coerceIn(0f, 1f)
                        shape.value = PlaybackPulse(
                            level = from.level + (next.level - from.level) * levelFraction,
                            bass = from.bass + (next.bass - from.bass) * fraction,
                            mid = from.mid + (next.mid - from.mid) * fraction,
                            phase = (from.phase + delta * fraction + turn) % turn,
                        )
                        if (levelFraction < 1f) delay(24)
                    } while (levelFraction < 1f)
                }
            } finally {
                shape.value = PlaybackPulse()
            }
        }
    }
    return onVisibilityChanged(minFractionVisible = .01f) { visible.value = it }
        .graphicsLayer { rotationZ = angle?.value ?: 0f }
        .drawWithCache {
            val rings = CoverRingMesh(size.width, size.height, density, accent, secondary)
            onDrawBehind {
                drawIntoCanvas { rings.draw(it.nativeCanvas, shape.value) }
            }
        }
}
