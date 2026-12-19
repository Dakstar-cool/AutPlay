package app.autplay.ui

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.playback.HomePlaybackRhythm
import app.autplay.playback.PlaybackPulse
import kotlin.math.*
import kotlinx.coroutines.launch

internal const val MinCoverRings = 7
internal const val MaxCoverRings = 42

internal fun coverRingOpacity(index: Int, level: Float): Float {
    if (index < MinCoverRings) return 1f
    val extra = ((level - .12f) / .55f).coerceIn(0f, 1f) * (MaxCoverRings - MinCoverRings)
    val t = (extra - (index - MinCoverRings)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal data class PulseFrame(
    val time: Float = 0f, val angle: Float = 0f, val bands: FloatArray = FloatArray(7),
)

internal class PulseMotion {
    val frame = mutableStateOf(PulseFrame())
    var visible by mutableStateOf(false)
    val visibility = Modifier.onVisibilityChanged(minFractionVisible = .01f) { visible = it }
}

internal class PulseSpeed {
    private var reference = Float.NaN
    private var power = 0f
    private var attacks = 0f
    private var rate = 1f

    fun update(level: Float, rise: Float, dt: Float): Float {
        fun approach(a: Float, b: Float, seconds: Float) = a + (b - a) * (1 - exp(-dt / seconds))
        val rms = -.25f * ln((1f - level).coerceAtLeast(.0001f))
        power = approach(power, rms * rms, .24f)
        val db = 10 * log10(power.coerceAtLeast(.000001f))
        if (reference.isNaN()) reference = db
        if (level > .001f) reference = approach(reference, db, 7f)
        val volume = ((db + 40) / 25).coerceIn(0f, 1f)
        val relative = (.5f + (db - reference) / 18).coerceIn(0f, 1f)
        attacks = approach(attacks, (rise / (21f * dt)).coerceIn(0f, 1f), .5f)
        val u = ((.55f * volume + .21f * relative + .24f * attacks - .2f) / .64f).coerceIn(0f, 1f)
        val target = .55f + .65f * u * u * (3 - 2 * u)
        rate = approach(rate, target, if (target > rate) .62f else 1.12f)
        return rate
    }
}

@Composable
internal fun rememberPulseMotion(playing: Boolean, idle: Boolean = false): PulseMotion {
    val motion = remember { PulseMotion() }
    val enabled = rememberInterfaceAnimationsEnabled()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, motion.visible, playing, idle, enabled) {
        if (!enabled) motion.frame.value = PulseFrame()
        if (!enabled || !motion.visible || (!playing && !idle)) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var pulse = PlaybackPulse()
            if (playing) launch { HomePlaybackRhythm.liveFrames.collect { pulse = it } }
            val speed = PulseSpeed()
            var last = withInfiniteAnimationFrameNanos { it }
            while (true) {
                val now = withInfiniteAnimationFrameNanos { it }
                if (now - last < 30_000_000L) continue
                val dt = ((now - last) / 1e9f).coerceAtMost(.1f)
                last = now
                val old = motion.frame.value
                var rise = 0f
                val bands = FloatArray(7) { i ->
                    val before = old.bands[i]
                    val target = pulse.bands.getOrNull(i) ?: pulse.level
                    val next = before + (target - before) * (1 - exp(-dt / if (target > before) .09f else .32f))
                    rise += max(0f, next - before)
                    next
                }
                val rate = if (idle) 1f else speed.update(pulse.level, rise, dt)
                motion.frame.value = PulseFrame(old.time + dt, old.angle + dt * rate * (PI / 8).toFloat(), bands)
            }
        }
    }
    return motion
}

@Composable
internal fun Modifier.waveArtworkContour(
    accent: Color, secondary: Color, playing: Boolean, start: Boolean = false, expanded: Boolean = false,
): Modifier {
    val motion = rememberPulseMotion(playing, idle = start)
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    val palette = rememberMistColors(accent, secondary)
    return then(motion.visibility).drawWithCache {
        val aura = CoverRingMesh(size.width, size.height, dark, start, expanded)
        onDrawBehind {
            drawIntoCanvas { aura.draw(it.nativeCanvas, motion.frame.value, palette.value) }
        }
    }
}
