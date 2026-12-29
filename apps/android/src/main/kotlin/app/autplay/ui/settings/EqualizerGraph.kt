package app.autplay.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.data.settings.PlaybackAudioSettings
import app.autplay.ui.AutPlayTokens
import kotlin.math.abs
import kotlin.math.roundToInt

private val graphInset = 16.dp

/** Each point owns its entire frequency column. Preview locally and save once on release. */
@Composable
internal fun EqualizerGraph(
    levels: List<Int>,
    onPreview: (Int, Int) -> Unit,
    onCommit: (Int, Int) -> Unit,
) {
    val frequencies = PlaybackAudioSettings.BAND_FREQUENCIES_HZ
    val accent = MaterialTheme.colorScheme.primary
    val ink = MaterialTheme.colorScheme.onSurface
    val centerColor = MaterialTheme.colorScheme.onPrimary
    var active by remember { mutableIntStateOf(-1) }
    Column {
        Row(Modifier.fillMaxWidth().clearAndSetSemantics {}) {
            levels.forEachIndexed { index, db ->
                Text(stringResource(R.string.settings_audio_level_db, db), Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                    color = if (index == active || db != 0) accent else AutPlayTokens.colors.mutedText)
            }
        }
        Box(Modifier.fillMaxWidth().height(180.dp)) {
            Canvas(Modifier.matchParentSize()) {
                val inset = graphInset.toPx()
                val step = size.width / levels.size
                val range = size.height - 2 * inset
                val points = levels.mapIndexed { i, db -> Offset((i + .5f) * step, inset + range * (12 - db) / 24) }
                for (line in 0..4) {
                    val y = inset + range * line / 4
                    drawLine(ink.copy(alpha = if (line == 2) .22f else .07f), Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                }
                points.forEachIndexed { i, point ->
                    drawLine(if (i == active) accent else ink.copy(alpha = .13f),
                        Offset(point.x, inset), Offset(point.x, size.height - inset), 1.dp.toPx())
                }
                val path = Path().apply {
                    moveTo(0f, points.first().y)
                    lineTo(points.first().x, points.first().y)
                    points.zipWithNext().forEach { (a, b) ->
                        val mid = (a.x + b.x) / 2
                        cubicTo(mid, a.y, mid, b.y, b.x, b.y)
                    }
                    lineTo(size.width, points.last().y)
                }
                drawPath(path, accent, style = Stroke(width = 2.dp.toPx()))
                path.lineTo(size.width, size.height)
                path.lineTo(0f, size.height)
                path.close()
                drawPath(path, Brush.verticalGradient(listOf(accent.copy(alpha = .36f), Color.Transparent)))
                points.forEachIndexed { index, point ->
                    drawCircle(accent.copy(alpha = .17f), (if (active == index) 16.dp else 12.dp).toPx(), point)
                    drawCircle(accent, 8.dp.toPx(), point)
                    drawCircle(centerColor, 3.dp.toPx(), point)
                }
            }
            Row(Modifier.matchParentSize()) {
                frequencies.forEachIndexed { index, frequency ->
                    BandTarget(
                        Modifier.weight(1f).height(180.dp).testTag("equalizer-band-$index"),
                        frequency, levels[index],
                        onPreview = { db -> active = index; onPreview(index, db) },
                        onCommit = { db -> active = -1; onCommit(index, db) },
                        onCancel = { db -> active = -1; onPreview(index, db) },
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth().clearAndSetSemantics {}) {
            frequencies.forEach { hz ->
                val label = if (hz < 1000) stringResource(R.string.settings_equalizer_band, hz)
                    else stringResource(R.string.settings_equalizer_band_khz, hz / 1000)
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.Center, color = AutPlayTokens.colors.mutedText)
            }
        }
    }
}

private fun graphLevel(y: Float, height: Int, inset: Float): Int =
    (12f - 24f * (y - inset) / (height - 2 * inset)).roundToInt().coerceIn(-12, 12)

@Composable
private fun BandTarget(
    modifier: Modifier,
    frequency: Int,
    level: Int,
    onPreview: (Int) -> Unit,
    onCommit: (Int) -> Unit,
    onCancel: (Int) -> Unit,
) {
    val label = stringResource(R.string.settings_equalizer_band, frequency)
    val db = stringResource(R.string.settings_audio_level_db, level)
    val current by rememberUpdatedState(level)
    val preview by rememberUpdatedState(onPreview)
    val commit by rememberUpdatedState(onCommit)
    val cancel by rememberUpdatedState(onCancel)
    Box(
        modifier.semantics {
            contentDescription = label
            stateDescription = db
            setProgress { target ->
                val next = target.roundToInt().coerceIn(-12, 12)
                if (next != level) commit(next)
                next != level
            }
        }.progressSemantics(level.toFloat(), -12f..12f, steps = 23)
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val delta = when (event.key) {
                    Key.DirectionUp -> 1
                    Key.DirectionDown -> -1
                    else -> return@onKeyEvent false
                }
                val next = current + delta
                if (next !in -12..12) return@onKeyEvent false
                commit(next)
                true
            }.focusable()
            .pointerInput(Unit) {
                detectTapGestures { point -> commit(graphLevel(point.y, size.height, graphInset.toPx())) }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val initial = current
                    val inset = graphInset.toPx()
                    val handleY = inset + (size.height - 2 * inset) * (12 - initial) / 24
                    val offset = down.position.y - handleY
                    // A swipe outside the handle belongs to the scrolling settings page.
                    if (abs(offset) > 24.dp.toPx()) return@awaitEachGesture
                    val start = awaitVerticalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                        ?: return@awaitEachGesture
                    var last = graphLevel(start.position.y - offset, size.height, inset)
                    preview(last)
                    val released = verticalDrag(start.id) { change ->
                        change.consume()
                        last = graphLevel(change.position.y - offset, size.height, inset)
                        preview(last)
                    }
                    if (released) commit(last) else cancel(initial)
                }
            },
    )
}
