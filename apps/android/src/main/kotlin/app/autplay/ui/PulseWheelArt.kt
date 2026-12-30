package app.autplay.ui

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalConfiguration
import app.autplay.application.recommendation.HomeWheelMix
import app.autplay.application.recommendation.PulsePalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.*

internal data class PulseSign(
    val key: String, val title: String, val tint: Color, val path: String,
    val accent: Color?, val detail: String?,
    val peaks: PulsePeaks? = pulsePeaks(key),
)

internal fun loadPulseSigns(russian: Boolean): Map<String, PulseSign> {
    val stream = PulseSign::class.java.getResourceAsStream("/autplay-pulse-signs.tsv") ?: return emptyMap()
    fun color(hex: String) = Color(0xFF000000L or hex.removePrefix("#").toLong(16))
    return stream.bufferedReader().useLines { rows ->
        rows.map { line ->
            val f = line.split('\t')
            PulseSign(f[0], f[if (russian) 1 else 2], color(f[3]), f[4], f.getOrNull(5)?.let(::color), f.getOrNull(6))
        }.associateBy { it.key }
    }
}

@Composable
internal fun rememberPulseSigns(): Map<String, PulseSign> {
    val russian = LocalConfiguration.current.locales[0].language == "ru"
    return produceState<Map<String, PulseSign>>(emptyMap(), russian) {
        value = withContext(Dispatchers.IO) { loadPulseSigns(russian) }
    }.value
}

internal fun Map<String, PulseSign>.signFor(id: String, mix: HomeWheelMix?): PulseSign? {
    val key = PulsePalette.key(id)
    val matches = mix?.pulseKeys.orEmpty().filter { it in this && key in it.split('+') }
    val triples = matches.filter { it.count { c -> c == '+' } == 2 }
    val winner = triples.ifEmpty { matches }.singleOrNull()
    return get(winner ?: key)
}

/** A sign shared across multiple cards goes to its most specific axis. */
internal fun Map<String, PulseSign>.wheelSymbols(
    choices: List<String>, mixes: Map<String, HomeWheelMix>,
): Map<String, PulseSign?> {
    if (isEmpty()) return emptyMap()
    val selected = choices.associateWith { signFor(it, mixes[it]) }
    val aligned = choices.associateBy { PulsePalette.key(it) }
    return selected.mapValues { (id, sign) ->
        if (sign == null || '+' !in sign.key) return@mapValues sign
        val owner = sign.key.split('+').asReversed().firstNotNullOfOrNull { key ->
            aligned[key]?.takeIf { selected[it] == sign }
        }
        if (id == owner) sign else get(PulsePalette.key(id))
    }
}

internal fun Color.wheelTone(dark: Boolean): Color = when {
    !dark -> lerp(this, Color(0xFF17162A), .57f)
    luminance() < .31f -> lerp(this, Color.White, .46f)
    else -> this
}

@Composable
internal fun PulseSymbol(sign: PulseSign?, color: Color, modifier: Modifier) {
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    val body = remember(sign) {
        PathParser().parsePathString(sign?.path ?: "M3 10v4M7 6v12M12 3v18M17 7v10M21 10v4").toPath()
    }
    val detail = remember(sign) { sign?.detail?.let { PathParser().parsePathString(it).toPath() } }
    val stroke = remember { Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round) }
    Canvas(modifier) {
        scale(size.width / 24f, pivot = Offset.Zero) {
            drawPath(body, color, style = stroke)
            if (detail != null) drawPath(detail, sign?.accent?.wheelTone(dark) ?: color, style = stroke)
        }
    }
}

// A chip owns the 20 bars to either side of its icon. Offsets 0..5 are clear for the glyph.
// The TSV holds amplitudes from the icon outwards (6..20 on the left, then 6..20 on the right).
private const val Bars = 41
private const val Radius = Bars / 2
private const val FirstBar = 6
private const val Samples = Radius - FirstBar + 1

internal class PulsePeaks(private val values: FloatArray) {
    fun height(offset: Int): Float {
        val distance = abs(offset)
        if (distance < FirstBar) return 0f
        return values[(if (offset < 0) 0 else Samples) + distance - FirstBar]
    }
}

private val outlines by lazy {
    requireNotNull(PulseSign::class.java.getResourceAsStream("/autplay-pulse-peaks.tsv"))
        .bufferedReader(Charsets.UTF_8).useLines { rows ->
            rows.associate { line ->
                val fields = line.split('\t')
                require(fields.size == 1 + Samples * 2)
                fields[0] to FloatArray(Samples * 2) { fields[it + 1].toFloat() }
            }
        }
}

// The canonical sign key is the same in both locales and along every path to a sub-wave.
internal fun pulsePeaks(key: String): PulsePeaks? {
    outlines[key]?.let { return PulsePeaks(it) }
    val parts = key.split('+').mapNotNull { outlines[it] }
    if (parts.isEmpty()) return null
    if (parts.size == 1) return PulsePeaks(parts.first())
    return PulsePeaks(FloatArray(Samples * 2) { i ->
        val near = if (i < Samples) parts.first()[i] else parts.last()[i]
        val far = if (i < Samples) parts.last()[i] else parts.first()[i]
        if (parts.size == 2) .75f * near + .25f * far
        else .55f * near + .30f * parts[1][i] + .15f * far
    })
}

private class Bar(val offset: Int) {
    val u = offset.toFloat() / Bars
    private val wave = sin(PI.toFloat() * u).pow(2)
    val gate = (wave * 1.7f).coerceAtMost(1f)
    val alpha = ((wave - .16f) * 1.65f).coerceIn(0f, 1f).pow(1.5f)
    val phase = offset * .47f
}
private val bars = (-Radius..Radius).filter { abs(it) >= FirstBar }.map(::Bar)

@Composable
internal fun PulseRibbon(
    colors: List<Color>, peaks: List<PulsePeaks?>, playing: Boolean, modifier: Modifier,
    pinnedTint: Color? = null, turn: () -> Float,
) {
    val motion = rememberPulseMotion(playing)
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    Canvas(modifier.then(motion.visibility)) {
        val position = turn()
        val stride = size.width / 3f
        val unit = stride / 135f
        val frame = motion.frame.value
        fun tint(index: Int) = colors[Math.floorMod(index, colors.size)]
        val start = floor(position).toInt()
        fun blend(i: Int, u: Float) = lerp(tint(i), tint(i + 1), u * u * (3 - 2 * u))
        val glow = blend(start, position - start)
        val middle = Offset(center.x, 44f * unit)
        scale(1f, .43f, middle) {
            drawCircle(Brush.radialGradient(listOf(glow.copy(alpha = if (dark) .24f else .12f),
                glow.copy(alpha = 0f)), middle, 102 * unit), 102 * unit, middle)
        }
        // The leading slot stays under the compass while the rest of the ribbon turns.
        val first = if (pinnedTint == null) start - 2 else start - 1
        for (chip in first..start + 2) {
            val fixed = pinnedTint != null && chip == first
            val profile = if (fixed) null else peaks[Math.floorMod(chip, peaks.size)]
            for (bar in bars) {
                val d = (if (fixed) -1f else chip - position) + bar.u
                if (abs(d) > 1.51f || bar.alpha <= 0f || (pinnedTint != null && !fixed && d < -.5f)) continue
                val x = center.x + d * stride
                val signal = (x / size.width * 6).coerceIn(0f, 6f)
                val lo = signal.toInt()
                val e = frame.bands[lo] + (frame.bands[min(6, lo + 1)] - frame.bands[lo]) * (signal - lo)
                val swell = sin(frame.time * 1.6f - bar.phase * .093f)
                val height = profile?.height(bar.offset) ?: 4f
                val y = 44 + 8 * (1 - cos(min(abs(d), 1f) * PI.toFloat())) +
                    bar.gate * (2.5f * swell - 2f - .29f * height)
                val h = 1.25f + height * (1 + .1f * sin(bar.phase - frame.time * 2.35f)) * (1 + .43f * e)
                val top = Offset(x, (y - h) * unit)
                val bottom = Offset(x, (y + h) * unit)
                val color = if (fixed) requireNotNull(pinnedTint)
                    else if (bar.u < 0) blend(chip - 1, 1 + bar.u) else blend(chip, bar.u)
                drawLine(color, top, bottom, 3.8f * unit, StrokeCap.Round, alpha = .12f * bar.alpha)
                drawLine(color, top, bottom, 1.65f * unit, StrokeCap.Round, alpha = .88f * bar.alpha)
            }
        }
    }
}
