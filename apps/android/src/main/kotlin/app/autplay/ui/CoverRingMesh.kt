package app.autplay.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.createBitmap
import app.autplay.playback.PlaybackPulse
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

private const val Segments = 96
private const val InkWidth = 640
private const val InkHeight = 96
private const val Inner = -.095f
private const val Outer = .135f

/** Paint the glow and filaments in angle/radius coordinates once. Only the mesh bends with the music. */
internal class CoverRingMesh(
    width: Float, height: Float, density: Float, accent: Color, secondary: Color,
) {
    private val cx = width / 2f
    private val cy = height / 2f
    private val size = minOf(width, height)
    private val angle = FloatArray(Segments) { (it * 2 * PI / Segments).toFloat() }
    private val x = FloatArray(Segments) { cos(angle[it]) }
    private val y = FloatArray(Segments) { sin(angle[it]) }
    private val corner = FloatArray(Segments) { .388f * (abs(x[it]).pow(2.35f) + abs(y[it]).pow(2.35f)).pow(-1f / 2.35f) }
    private val swellSin = FloatArray(Segments) { sin(2 * angle[it] + .6f) }
    private val swellCos = FloatArray(Segments) { cos(2 * angle[it] + .6f) }
    private val foldSin = FloatArray(Segments) { sin(3 * angle[it] - .9f) }
    private val foldCos = FloatArray(Segments) { cos(3 * angle[it] - .9f) }
    private val vertices = FloatArray(4 * (Segments + 1))
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val primaryHue = hue(accent, 281f)
    private val secondaryHue = hue(secondary, 322f)
    // Keep distinct arcs even on neutral covers or when the two extracted colors are nearly identical.
    private val companion = if (abs(hueDistance(primaryHue, secondaryHue)) < 30f) primaryHue + 52f else secondaryHue
    private val hues = floatArrayOf(companion, primaryHue - 34f, primaryHue, primaryHue + 34f,
        companion + 20f, companion + 58f, companion - 30f, primaryHue - 60f)
    private val light = gradient(floatArrayOf(.44f, .32f, 1f, .74f, .19f, .36f, .70f, .32f), 0f)
    private val back = gradient(floatArrayOf(.69f, .38f, .26f, .43f, .73f, .34f, .88f, .60f), .045f)
    private val stroke = (density / size.coerceAtLeast(1f) * InkHeight / (Outer - Inner)).coerceAtLeast(.58f)
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lines = Array(MaxCoverRings - 2) { layer ->
        val u = (layer * .618034f + .21f) % 1f
        Path().apply {
            for (i in 0..Segments) {
                val a = angle[i % Segments]
                val offset = .048f * (u - .5f) + .036f * sin(2 * a + 5.2f * u) + .023f * cos(3 * a - 3.6f * u)
                val px = i.toFloat() * InkWidth / Segments
                if (i == 0) moveTo(px, radial(offset)) else lineTo(px, radial(offset))
            }
        }
    }

    // Only visited levels allocate textures. They belong to the visible cover and go away with it.
    private val levels = arrayOfNulls<Bitmap>(MaxCoverRings - MinCoverRings + 1)
    private val singles = arrayOfNulls<Bitmap>(MaxCoverRings - MinCoverRings)
    private val glow by lazy {
        texture().also {
            val canvas = Canvas(it)
            ribbon(canvas, back, secondary = true)
            ribbon(canvas, light, secondary = false)
        }
    }

    fun draw(canvas: Canvas, pulse: PlaybackPulse) {
        val spread = .82f + .60f * pulse.bass
        val cp = cos(pulse.phase)
        val sp = sin(pulse.phase)
        for (i in 0..Segments) {
            val n = i % Segments
            val radius = corner[n] + (.012f + .012f * pulse.mid) * (swellSin[n] * cp + swellCos[n] * sp) +
                (.008f + .007f * pulse.mid) * (foldSin[n] * cp - foldCos[n] * sp)
            for (row in 0..1) {
                val radiusPx = size * (radius + (if (row == 0) Inner else Outer) * spread)
                val j = (row * (Segments + 1) + i) * 2
                vertices[j] = cx + x[n] * radiusPx
                vertices[j + 1] = cy + y[n] * radiusPx
            }
        }
        var count = MinCoverRings
        while (count < MaxCoverRings && coverRingOpacity(count, pulse.level) >= 1f) count++
        val index = count - MinCoverRings
        val level = levels[index] ?: texture().also { bitmap ->
            val baked = Canvas(bitmap)
            for (i in 0 until count - 2) filament(baked, i)
            baked.drawBitmap(glow, 0f, 0f, null)
            levels[index] = bitmap
        }
        paint.alpha = 255
        canvas.drawBitmapMesh(level, Segments, 1, vertices, 0, null, 0, paint)
        if (count < MaxCoverRings) {
            val alpha = (255 * coverRingOpacity(count, pulse.level)).roundToInt()
            if (alpha > 0) {
                val line = singles[index] ?: texture().also {
                    filament(Canvas(it), count - 2)
                    singles[index] = it
                }
                paint.alpha = alpha
                canvas.drawBitmapMesh(line, Segments, 1, vertices, 0, null, 0, paint)
            }
        }
    }

    private fun filament(canvas: Canvas, layer: Int) {
        ink.style = Paint.Style.STROKE
        ink.shader = if (layer % 2 == 0) back else light
        ink.strokeWidth = 2.2f * stroke
        ink.alpha = 24
        canvas.drawPath(lines[layer], ink)
        ink.strokeWidth = .70f * stroke
        ink.alpha = 150
        canvas.drawPath(lines[layer], ink)
    }

    private fun ribbon(canvas: Canvas, shader: Shader, secondary: Boolean) {
        val spreads = floatArrayOf(1f, .85f, .70f, .55f, .41f, .29f, .18f, .09f)
        val opacities = floatArrayOf(.026f, .045f, .066f, .10f, .145f, .22f, .38f, .72f)
        val center = FloatArray(Segments) { i ->
            if (secondary) .017f - .031f * cos(2 * angle[i] + .45f) + .008f * sin(3 * angle[i] + .8f) else 0f
        }
        val depth = FloatArray(Segments) { (.028f + .070f * (.5f + .5f * y[it])) * (if (secondary) .58f else 1f) }
        ink.style = Paint.Style.FILL
        ink.shader = shader
        for (k in spreads.indices) {
            val path = Path()
            for (i in 0..Segments) {
                val n = i % Segments
                val py = radial(center[n] + depth[n] * spreads[k])
                if (i == 0) path.moveTo(0f, py) else path.lineTo(i.toFloat() * InkWidth / Segments, py)
            }
            for (i in Segments downTo 0) {
                val n = i % Segments
                path.lineTo(i.toFloat() * InkWidth / Segments, radial(center[n] - .27f * depth[n] * spreads[k]))
            }
            path.close()
            ink.alpha = (255 * opacities[k] * (if (secondary) .8f else 1f)).roundToInt()
            canvas.drawPath(path, ink)
        }
    }

    private fun texture() = createBitmap(InkWidth, InkHeight)
    private fun radial(offset: Float) = (offset - Inner) / (Outer - Inner) * InkHeight
    private fun gradient(opacity: FloatArray, shift: Float): Shader {
        // Sample a smooth periodic hue curve in advance, including the seam between the last and first arc.
        val colors = IntArray(Segments + 1) { i ->
            val t = ((i.toFloat() / Segments + shift) % 1f) * hues.size
            val left = t.toInt()
            val right = (left + 1) % hues.size
            val u = t - left
            val blend = u * u * (3f - 2f * u)
            val h = hues[left] + hueDistance(hues[left], hues[right]) * blend
            val alpha = opacity[left] + (opacity[right] - opacity[left]) * blend
            Color.hsv((h % 360f + 360f) % 360f, .86f - .16f * alpha, .98f, alpha).toArgb()
        }
        colors[Segments] = colors[0]
        return LinearGradient(0f, 0f, InkWidth.toFloat(), 0f, colors, null, Shader.TileMode.CLAMP)
    }

    private fun hueDistance(a: Float, b: Float) = ((b - a + 900f) % 360f) - 180f

    private fun hue(color: Color, fallback: Float): Float {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(color.toArgb(), hsv)
        return if (hsv[1] < .16f) fallback else hsv[0]
    }
}
