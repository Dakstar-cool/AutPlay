package app.autplay.ui.player

import android.graphics.Bitmap
import android.graphics.Color as Pixel
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class ArtworkPalette(val dominant: Color, val accent: Color?)

@Composable
internal fun rememberArtworkPalette(bitmap: Bitmap?): ArtworkPalette? =
    produceState<ArtworkPalette?>(null, bitmap) {
        if (bitmap == null) {
            // A changed media id briefly clears the decoded cover before the new one arrives.
            kotlinx.coroutines.delay(180)
            value = null
        } else {
            value = withContext(Dispatchers.Default) { artworkPalette(bitmap) }
        }
    }.value

// Keep small labels legible even for nearly white covers in dark mode or black covers in light mode.
@Composable
internal fun rememberArtworkRouteTint(bitmap: Bitmap?): Color {
    val tint = rememberArtworkPalette(bitmap)?.dominant
    val colors = MaterialTheme.colorScheme
    val base = colors.background
    return remember(tint, colors) {
        readableTint(
            tint ?: colors.primary, base, if (base.luminance() < 0.5f) .19f else .14f,
            listOf(colors.onSurface, colors.onSurfaceVariant, colors.primary),
        )
    }
}

private fun readableTint(tint: Color, base: Color, strength: Float, foregrounds: List<Color>): Color {
    var alpha = strength
    while (alpha > 0.01f) {
        val candidate = tint.copy(alpha = alpha).compositeOver(base)
        val background = candidate.luminance() + .05f
        if (foregrounds.all {
                val foreground = it.luminance() + .05f
                maxOf(background, foreground) / minOf(background, foreground) >= 4.5f
            }) return candidate
        alpha *= .75f
    }
    return base
}

/** Sample a center crop. Fit at most seven swatches on the background dispatcher. */
internal fun artworkPalette(bitmap: Bitmap): ArtworkPalette? {
    val size = minOf(bitmap.width, bitmap.height)
    val edge = minOf(size, 42)
    val sample = createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
    val x = (bitmap.width - size) / 2
    val y = (bitmap.height - size) / 2
    Canvas(sample).drawBitmap(bitmap, Rect(x, y, x + size, y + size), Rect(0, 0, edge, edge), Paint(Paint.FILTER_BITMAP_FLAG))
    val pixels = IntArray(edge * edge)
    sample.getPixels(pixels, 0, edge, 0, 0, edge, edge)
    sample.recycle()

    val points = pixels.filter { Pixel.alpha(it) >= 140 }
    if (points.isEmpty()) return null
    val clusters = mutableListOf(Swatch(points.first()))
    while (clusters.size < 7) {
        val candidate = points.maxBy { rgb -> clusters.minOf { it.distance(rgb) } }
        if (clusters.minOf { it.distance(candidate) } < 65) break
        clusters.add(Swatch(candidate))
    }
    repeat(7) {
        clusters.forEach { it.reset() }
        for (rgb in points) clusters.minBy { it.distance(rgb) }.include(rgb)
        clusters.forEach { it.center() }
    }
    val first = clusters.maxBy { it.weight * (.29 + it.chroma / 85.0) * (.4 + minOf(1.0, it.high / 72.0)) }
    val second = clusters.filter { it.count > points.size * .014 && first.distance(it.rgb) > 48 * 48 }
        .maxByOrNull { it.weight * (.48 + it.chroma / 100.0) * kotlin.math.sqrt(first.distance(it.rgb).toDouble()) }
    return ArtworkPalette(first.tint(132), (second ?: first).tint(186))
}

private class Swatch(var rgb: Int) {
    var count = 0
    private var red = 0
    private var green = 0
    private var blue = 0
    val weight get() = kotlin.math.sqrt(count.toDouble())
    val high get() = maxOf(Pixel.red(rgb), Pixel.green(rgb), Pixel.blue(rgb))
    val chroma get() = high - minOf(Pixel.red(rgb), Pixel.green(rgb), Pixel.blue(rgb))

    fun distance(color: Int): Int {
        val r = Pixel.red(color) - Pixel.red(rgb)
        val g = Pixel.green(color) - Pixel.green(rgb)
        val b = Pixel.blue(color) - Pixel.blue(rgb)
        return r * r + g * g + b * b
    }

    fun reset() {
        count = 0
        red = 0
        green = 0
        blue = 0
    }

    fun include(color: Int) {
        count++
        red += Pixel.red(color)
        green += Pixel.green(color)
        blue += Pixel.blue(color)
    }

    fun center() {
        if (count > 0) rgb = Pixel.rgb(red / count, green / count, blue / count)
    }

    fun tint(target: Int): Color {
        val gray = .28f * Pixel.red(rgb) + .59f * Pixel.green(rgb) + .13f * Pixel.blue(rgb)
        val scale = if (chroma < 6) 1f else (85f / chroma).coerceIn(.83f, 1.94f)
        fun adjust(v: Int) = ((target * .79f + gray * .21f + (v - gray) * scale) / 255).coerceIn(0f, 1f)
        return Color(adjust(Pixel.red(rgb)), adjust(Pixel.green(rgb)), adjust(Pixel.blue(rgb)))
    }
}
