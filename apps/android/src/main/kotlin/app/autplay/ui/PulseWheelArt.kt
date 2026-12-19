package app.autplay.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.autplay.application.recommendation.HomeWheelMix
import app.autplay.application.recommendation.PulsePalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class PulseSign(
    val key: String, val title: String, val tint: Color, val path: String,
    val accent: Color?, val detail: String?,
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
    if (!PulsePalette.enabled) return emptyMap()
    val russian = LocalConfiguration.current.locales[0].language == "ru"
    return produceState<Map<String, PulseSign>>(emptyMap(), russian) {
        value = withContext(Dispatchers.IO) { loadPulseSigns(russian) }
    }.value
}

/** Use the most specific unambiguous shared sign. A composite belongs to one wheel card. */
internal fun Map<String, PulseSign>.wheelSymbols(
    choices: List<String>, mixes: Map<String, HomeWheelMix>,
): Map<String, PulseSign?> {
    if (isEmpty()) return emptyMap()
    val selected = choices.associateWith { id ->
        val key = PulsePalette.key(id)
        val matches = mixes[id]?.pulseKeys.orEmpty().filter { it in this && key in it.split('+') }
        val triples = matches.filter { it.count { c -> c == '+' } == 2 }
        val winner = triples.ifEmpty { matches }.singleOrNull()
        get(winner ?: key) ?: get(key)
    }
    val aligned = choices.associateBy { PulsePalette.key(it) }
    return selected.mapValues { (id, sign) ->
        if (sign == null || '+' !in sign.key) return@mapValues sign
        val owner = sign.key.split('+').asReversed().firstNotNullOfOrNull { key ->
            aligned[key]?.takeIf { selected[it] == sign }
        }
        if (id == owner) sign else get(PulsePalette.key(id))
    }
}

@Composable
internal fun PulseSymbol(sign: PulseSign, modifier: Modifier) {
    val body = remember(sign.path) { PathParser().parsePathString(sign.path).toPath() }
    val detail = remember(sign.detail) { sign.detail?.let { PathParser().parsePathString(it).toPath() } }
    val stroke = remember { Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round) }
    val description = if ('+' in sign.key) modifier.semantics { contentDescription = sign.title } else modifier
    Canvas(description) {
        scale(size.width / 24f, pivot = Offset.Zero) {
            drawPath(body, sign.tint, style = stroke)
            if (detail != null) drawPath(detail, sign.accent ?: sign.tint, style = stroke)
        }
    }
}
