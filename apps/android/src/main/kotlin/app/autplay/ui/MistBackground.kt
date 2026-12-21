package app.autplay.ui

import android.graphics.Bitmap
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.IntSize
import app.autplay.ui.player.ArtworkPalette
import kotlin.math.*

@Composable
internal fun rememberMistColors(first: Color, second: Color): State<ArtworkPalette> {
    val duration = if (rememberInterfaceAnimationsEnabled()) PlaybackMotion.MistMs else 0
    val left = animateColorAsState(first, tween(duration), label = "mist-primary")
    val right = animateColorAsState(second, tween(duration), label = "mist-secondary")
    return remember(left, right) { derivedStateOf { ArtworkPalette(left.value, right.value) } }
}

/** Cache the two soft masks independently from the colors. Only the tints change during a crossfade. */
private object MistMasks {
    const val Width = 72
    const val Height = 156
    private fun mask(left: Boolean): ImageBitmap {
        val pixels = IntArray(Width * Height)
        fun gaussian(x: Float, gain: Float) = exp(-gain * x * x)
        for (y in 0 until Height) {
            val h = y.toFloat() / Height
            val curl = .19f * sin(h * 9 - 1)
            val strong = .15f + .85f * gaussian(h - .29f, 42f)
            val floor = .6f * gaussian(h - .79f, 22f)
            for (x in 0 until Width) {
                val u = x.toFloat() / Width
                val m = u - .5f + curl
                val n = h - .30f + .48f * (.092f * sin(4.5f * u - .65f) + .09f * (u - .5f))
                val ribbon = gaussian(n - m * .35f - .36f * m * m + .04f, 65f)
                val value = if (left) {
                    (.28f + strong * .49f) * gaussian(m + .27f, 3f) * gaussian(n + .05f, 17f) +
                        .46f * ribbon * strong + floor * (.45f - m * .5f)
                } else {
                    (.34f + strong * .43f) * gaussian(m - .32f, 3.5f) * gaussian(n - .04f, 10f) +
                        .16f * ribbon + .43f * gaussian(h - .65f + .12f * u + .085f * sin(4.5f * u), 225f) +
                        floor * (.36f + m * .54f)
                }
                pixels[y * Width + x] = (255 * value.coerceIn(0f, 1f)).roundToInt() shl 24
            }
        }
        return Bitmap.createBitmap(pixels, Width, Height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    val left = mask(true)
    val right = mask(false)
}

@Composable
internal fun Modifier.mistBackground(palette: ArtworkPalette?, prominent: Boolean = false): Modifier {
    val scheme = MaterialTheme.colorScheme
    val base = scheme.background
    val dark = base.luminance() < .5f
    val colors = rememberMistColors(palette?.dominant ?: Color(0xFF537F98), palette?.accent ?: Color(0xFFAFB4C1))
    val strength = if (prominent) .52f else if (dark) .16f else .22f
    fun safe(color: Color): Color {
        val l = color.luminance()
        val limit = if (dark) .19f / (.2f + l) else .26f + l * .35f
        return color.copy(alpha = min(strength, limit))
    }
    return drawBehind {
        val area = IntSize(size.width.roundToInt(), size.height.roundToInt())
        drawRect(base)
        drawImage(MistMasks.left, dstSize = area, colorFilter = ColorFilter.tint(safe(colors.value.dominant)))
        drawImage(MistMasks.right, dstSize = area, colorFilter = ColorFilter.tint(safe(colors.value.accent ?: scheme.tertiary)))
    }
}
