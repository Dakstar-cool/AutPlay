package app.autplay.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import app.autplay.playback.HomePlaybackRhythm
import kotlin.math.cos
import kotlin.math.sin

private const val WaveRingCount = 7
private const val RingPoints = 72

@Composable
internal fun Modifier.waveArtworkContour(accent: Color, secondary: Color, playing: Boolean): Modifier {
    val pulse = if (playing && rememberInterfaceAnimationsEnabled()) HomePlaybackRhythm.state.collectAsState() else null
    return drawWithCache {
        val centerX = size.width / 2f
        val centerY = size.height * .56f
        val radiusX = minOf(size.width * .45f, 230.dp.toPx())
        val radiusY = size.height * .42f
        val paths = List(WaveRingCount) { Path() }
        val palette = Brush.sweepGradient(
            listOf(accent, secondary, accent, secondary, accent),
            center = Offset(centerX, centerY),
        )
        val angles = FloatArray(RingPoints) { (it * 2.0 * Math.PI / RingPoints).toFloat() }
        val x = angles.map(::cos)
        val y = angles.map(::sin)
        val stroke = Stroke(width = 1.15.dp.toPx())
        val halo = Stroke(width = 4.dp.toPx())
        onDrawBehind {
            val rhythm = pulse?.value
            val level = rhythm?.level ?: 0f
            val attack = rhythm?.attack ?: 0f
            val phase = rhythm?.phase ?: 0f
            for ((ring, path) in paths.withIndex()) {
                val shift = ring * .62f
                val ripple = attack * (1f + sin(phase * 2f - shift)) * .028f
                val radius = .43f + ring * .074f + level * .044f + ripple
                path.rewind()
                for (point in angles.indices) {
                    val angle = angles[point]
                    val shape = radius + .035f * sin(angle * 3f + shift + phase) +
                        (.018f + attack * .035f) * sin(angle * 5f - shift + phase)
                    val px = centerX + x[point] * radiusX * shape
                    val py = centerY + y[point] * radiusY * shape
                    if (point == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
                val opacity = .52f - ring * .048f + attack * .20f
                drawPath(path, palette, alpha = opacity * .24f, style = halo)
                drawPath(path, palette, alpha = opacity, style = stroke)
            }
        }
    }
}
