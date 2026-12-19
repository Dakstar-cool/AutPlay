package app.autplay.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.ui.graphics.Color
import androidx.core.graphics.createBitmap
import app.autplay.ui.player.ArtworkPalette
import kotlin.math.*

private const val Width = 120
private const val Height = 130
private const val Steps = 240
private const val Turn = (2 * PI).toFloat()
private const val Bend = .95f

private fun unit(x: Float) = x.coerceIn(0f, 1f)
private fun smooth(x: Float): Float = unit(x).let { it * it * (3 - 2 * it) }
private fun mix(a: Float, b: Float, f: Float) = a + (b - a) * f

/** Immutable polar coordinates shared by all artwork sizes. */
private object Polar {
    val x = FloatArray(Width * Height) { (it % Width + .5f) * 2 / Width - 1 }
    val y = FloatArray(x.size) { (it / Width + .5f) * 2 / Height - 1 }
    val radius = FloatArray(x.size) { hypot(x[it], y[it]) }
    val angle = IntArray(x.size) { (Steps * (atan2(y[it], x[it]) / Turn + .5f)).roundToInt() % Steps }
    val offsets = FloatArray(MaxCoverRings) { (it * 2.39996323f + .48f) % Turn }
}

/** The 42 components modulate two continuous fields. No stroked outlines or full-screen blur. */
internal class CoverRingMesh(width: Float, height: Float, dark: Boolean, private val start: Boolean, expanded: Boolean) {
    private val strength = if (dark) .93f else .68f
    private val target = RectF(0f, 0f, width, height).apply {
        if (expanded) {
            val radius = if (start) min(width * .62f, height * .77f) else width * .85f
            inset(width / 2 - radius, height / 2 - radius * 1.06f)
        }
    }
    // Compose clips the lazy column just below the app bar. Feather inside that boundary.
    private val topFade = if (expanded) height / target.height() * (if (start) 1f else 1.24f) else 1f
    private val bitmap = createBitmap(Width, Height, Bitmap.Config.ARGB_8888)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pixels = IntArray(Width * Height)
    private val warp = FloatArray(Steps)
    private val drift = FloatArray(Steps)
    private val gains = FloatArray(MaxCoverRings)
    private var lastPalette: ArtworkPalette? = null
    private var lastFrame: PulseFrame? = null
    private var colors = emptyArray<FloatArray>()

    fun draw(canvas: Canvas, frame: PulseFrame, palette: ArtworkPalette) {
        if (palette != lastPalette || frame !== lastFrame) {
            if (palette != lastPalette) colors = pigments(palette)
            lastPalette = palette
            lastFrame = frame
            deform(frame)
            render(frame)
            bitmap.setPixels(pixels, 0, Width, 0, 0, Width, Height)
        }
        canvas.drawBitmap(bitmap, null, target, paint)
    }

    private fun deform(frame: PulseFrame) {
        val t = frame.time
        val twist = t * Turn / 16
        val energy = frame.bands
        val spread = (if (start) 1.01f else .965f) + .057f * energy[0] + .038f * energy[1]
        for (n in gains.indices) gains[n] = coverRingOpacity(n, energy[n % 7])
        for (k in 0 until Steps) {
            val a = Turn * (k.toFloat() / Steps - .5f) - frame.angle
            var delta = 0f
            var detail = 0f
            for (j in 0..6) {
                val offset = Polar.offsets[j]
                val c = max(0f, cos(a - offset - twist * .25f))
                val window = c * c * c * c * c * c
                if (window < .001f) continue
                delta += window * (.065f * cos(a * 4 + offset * 1.6f + t * .47f) + .14f * energy[j])
                for (n in 1 until MaxCoverRings / MinCoverRings) {
                    val layer = n * 7 + j
                    if (gains[layer] == 0f) break
                    detail += window * gains[layer] * (.018f + .026f * sin(a * (n + 4) + Polar.offsets[layer] + twist))
                }
            }
            val flux = .075f * sin(3 * a + twist) + .055f * cos(5 * a - twist * .72f) +
                .033f * sin(a * 8 - t * .42f + 1.7f) + .023f * cos(a * 13 + t * .59f)
            warp[k] = spread + Bend * flux + delta
            drift[k] = Bend * (.083f * cos(a * 4 - t * .66f) + .038f * sin(7 * a + twist * 1.2f) +
                .037f * sin(10 * a - t * .41f)) + detail
        }
    }

    private fun render(frame: PulseFrame) {
        val outer = frame.angle
        val inner = -.72f * outer
        val u = cos(outer)
        val v = sin(outer)
        val ci = cos(inner)
        val si = sin(inner)
        val cx = .058f * sin(frame.time * .57f)
        val cy = .042f * cos(frame.time * .69f)
        for (i in pixels.indices) {
            val distance = Polar.radius[i]
            if (distance >= 1) continue
            val k = Polar.angle[i]
            val x = Polar.x[i]
            val y = Polar.y[i]
            val ix = x * ci + y * si
            val iy = y * ci - x * si
            val r = distance / warp[k]
            val h = drift[k]
            val edge = r - h * .85f
            val bottom = unit(.43f + (y * u - x * v) * 1.29f + (x * u + y * v) * .24f + cy)
            val warm = unit(.43f + iy * 1.29f + ix * .24f + cy) * .71f
            val heat = unit(.025f + .76f * ix + .85f * iy + cx)
            val w1 = smooth((r - .21f + .22f * ix + .12f * iy + h * .3f) * 2.65f)
            val w2 = smooth((edge - .47f) * 3.94f)
            val w3 = smooth((edge - .697f) * 3.78f)
            val fade = smooth((y + topFade) * 2.85f) * (1f - .54f * smooth((y - .39f) * 3.4f))
            val alpha = fade * strength * (.9f + .08f * bottom) * smooth((1.06f - edge) * 2.5f) *
                smooth((1 - distance) * 6) * (1 - .26f * w2 * (1 - bottom))
            var argb = (alpha * 255).toInt()
            for (n in 0..2) {
                val a = mix(colors[0][n], colors[1][n], heat)
                val b = mix(colors[2][n], colors[3][n], warm)
                val c = mix(colors[2][n], colors[4][n], bottom)
                argb = (argb shl 8) or mix(mix(a, b, w1), mix(c, colors[5][n], w3), w2).toInt()
            }
            pixels[i] = argb
        }
    }

    private fun pigments(palette: ArtworkPalette): Array<FloatArray> {
        if (start) return arrayOf(floatArrayOf(222f, 0f, 205f), floatArrayOf(255f, 41f, 134f),
            floatArrayOf(213f, 0f, 28f), floatArrayOf(255f, 95f, 5f), floatArrayOf(106f, 220f, 4f),
            floatArrayOf(0f, 166f, 123f))
        fun tint(color: Color): FloatArray {
            val channels = floatArrayOf(color.red, color.green, color.blue)
            val lo = channels.min()
            val range = channels.max() - lo
            if (range < .025f) return floatArrayOf(79f, 122f, 210f)
            return FloatArray(3) { 18f + 219f * (channels[it] - lo) / range }
        }
        fun shift(rgb: FloatArray, angle: Float): FloatArray {
            val u = cos(angle)
            val v = sin(angle) / sqrt(3f)
            val w = (1 - u) * rgb.sum() / 3
            return FloatArray(3) { i ->
                (u * rgb[i] + w + v * (rgb[(i + 2) % 3] - rgb[(i + 1) % 3])).coerceIn(0f, 255f)
            }
        }
        val a = tint(palette.dominant)
        val b = tint(palette.accent ?: palette.dominant)
        return arrayOf(a, shift(a, -.44f), shift(a, .75f), b, shift(b, .53f), shift(a, -.54f))
    }
}
