package app.autplay.ui

import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.autplay.ui.player.ArtworkPalette

private val DetachMotion = tween<Float>(640, easing = CubicBezierEasing(.36f, .03f, .20f, 1f))

/** Only the background changes shape. The title, seek gesture and both 48 dp buttons stay put. */
@Composable
internal fun HomeTransport(
    playing: Boolean,
    fraction: Float,
    palette: State<ArtworkPalette>,
    content: @Composable RowScope.() -> Unit,
) {
    val animations = rememberInterfaceAnimationsEnabled()
    val detach = if (animations) animateFloatAsState(
        if (playing) 1f else 0f, DetachMotion, label = "home-transport-detach",
    ) else null
    val colors = MaterialTheme.colorScheme
    val blur = with(LocalDensity.current) { 3.8.dp.toPx() }
    val cohesion = remember(blur, animations) {
        if (animations && Build.VERSION.SDK_INT >= 31) pillCohesion(blur) else null
    }
    Box(Modifier.fillMaxWidth().testTag("home-transport")) {
        // AutPlay-mockup.html, .ap-time-skin. Filter the union of the three shapes only.
        Canvas(Modifier.matchParentSize().graphicsLayer {
            val t = detach?.value ?: 0f
            alpha = .095f + .075f * t
            renderEffect = if (t > 0f && t < 1f) cohesion else null
        }) {
            val t = detach?.value ?: 0f
            val pill = pillBounds(t)
            val tint = lerp(colors.primary, palette.value.dominant, .6f)
            drawRoundRect(tint, pill.topLeft, pill.size, CornerRadius(pill.height / 2))
            if (t > 0f && t < 1f) {
                val stretch = .78f * t * (1f - t)
                val width = 46.dp.toPx() * (1f + stretch)
                val height = size.height * (1f - .28f * stretch)
                val x = 23.dp.toPx() + (1f - t) * 6.dp.toPx() - width / 2
                val y = (size.height - height) / 2
                val opacity = ((1f - t) / .12f).coerceIn(0f, 1f)
                val radius = CornerRadius(minOf(width, height) / 2)
                drawRoundRect(tint, Offset(x, y), Size(width, height), radius, alpha = opacity)
                drawRoundRect(tint, Offset(size.width - x - width, y), Size(width, height), radius, alpha = opacity)
            }
        }
        Canvas(Modifier.matchParentSize()) {
            val t = detach?.value ?: 0f
            val pill = pillBounds(t)
            val progress = pill.width * fraction.coerceIn(0f, 1f)
            val start = if (layoutDirection == LayoutDirection.Rtl) pill.right - progress else pill.left
            clipRect(left = start, right = start + progress) {
                val tint = palette.value.accent ?: colors.primary
                drawRoundRect(tint, pill.topLeft, pill.size, CornerRadius(pill.height / 2), alpha = .24f)
            }
            val stroke = 1.dp.toPx()
            val rim = ((t - .72f) / .28f).coerceIn(0f, 1f)
            val border = pill.deflate(stroke / 2)
            drawRoundRect(colors.onSurface, border.topLeft, border.size, CornerRadius(border.height / 2),
                alpha = .06f + .17f * rim, style = Stroke(stroke))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

private fun DrawScope.pillBounds(detach: Float): Rect {
    val inset = minOf(55.dp.toPx(), (size.width - 48.dp.toPx()).coerceAtLeast(0f) / 2) * detach
    return Rect(inset, 0f, size.width - inset, size.height)
}

/** SVG autplay-pill-cohesion. Android color matrices take offsets in the 0–255 channel scale. */
@RequiresApi(31)
private fun pillCohesion(blur: Float): androidx.compose.ui.graphics.RenderEffect {
    val threshold = ColorMatrixColorFilter(floatArrayOf(
        1f, 0f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f, 0f,
        0f, 0f, 0f, 17f, -6.3f * 255f,
    ))
    return RenderEffect.createColorFilterEffect(
        threshold, RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.DECAL),
    ).asComposeRenderEffect()
}
