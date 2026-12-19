package app.autplay.ui

import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.autplay.application.recommendation.NamedWaveMix
import app.autplay.application.recommendation.HomeWheelTags
import app.autplay.R
import app.autplay.application.recommendation.HomeWheelMix
import androidx.compose.runtime.saveable.rememberSaveable
import kotlin.math.abs
import kotlinx.coroutines.launch

private data class WaveChoice(val id: String, @StringRes val label: Int, val tint: Color)

private val cards = listOf(
    WaveChoice("energy", R.string.home_context_energy, Color(0xFF984428)),
    WaveChoice("running", R.string.home_context_running, Color(0xFF85532D)),
    WaveChoice("workout", R.string.home_wheel_workout, Color(0xFF9C4837)),
    WaveChoice("wake_up", R.string.home_wheel_wake_up, Color(0xFF855928)),
    WaveChoice("happy", R.string.home_wheel_happy, Color(0xFF856421)),
    WaveChoice("sad", R.string.home_wheel_sad, Color(0xFF48537C)),
    WaveChoice("focus", R.string.home_context_focus, Color(0xFF4A498C)),
    WaveChoice("evening", R.string.home_context_evening, Color(0xFF71416E)),
    WaveChoice("calm", R.string.home_wheel_calm, Color(0xFF226B70)),
    WaveChoice("sleep", R.string.home_wheel_sleep, Color(0xFF4A4277)),
    WaveChoice("pop", R.string.home_wheel_pop, Color(0xFF85406C)),
    WaveChoice("rock", R.string.home_wheel_rock, Color(0xFF91462E)),
    WaveChoice("hip_hop", R.string.home_wheel_hip_hop, Color(0xFF79572E)),
    WaveChoice("electronic", R.string.home_wheel_electronic, Color(0xFF3D4D99)),
    WaveChoice("jazz", R.string.home_wheel_jazz, Color(0xFF266B68)),
    WaveChoice("classical", R.string.home_wheel_classical, Color(0xFF635380)),
).associateBy(WaveChoice::id)

private val namedCards = listOf(
    WaveChoice(NamedWaveMix.Groove.key, R.string.home_wheel_groove, Color(0xFF923852)),
    WaveChoice(NamedWaveMix.Reading.key, R.string.home_wheel_reading, Color(0xFF335D61)),
).filter { it.id in NamedWaveMix.available }.associateBy(WaveChoice::id)

@Composable
internal fun homeWaveGenreLabel(genre: String): String? =
    (cards[genre] ?: namedCards[genre])?.label?.let { stringResource(it) } ?: HomeWheelTags.customLabel(genre)

internal fun namedWaveSearchIndex(context: android.content.Context): Map<String, List<String>> {
    if (NamedWaveMix.available.isEmpty()) return emptyMap()
    val languages = AppLanguage.entries.map { app.autplay.localizedAppContext(context, it) }
    return NamedWaveMix.available.mapValues { (key, mix) ->
        val aliases = when (mix) {
            NamedWaveMix.Groove -> R.array.home_wheel_groove_aliases
            NamedWaveMix.Reading -> R.array.home_wheel_reading_aliases
        }
        languages.flatMap { listOf(it.getString(namedCards.getValue(key).label)) + it.resources.getStringArray(aliases) }
    }
}

private val genreTints = cards.values.map(WaveChoice::tint)
private const val WheelStart = Int.MAX_VALUE / 2

@Composable
internal fun HomeWaveWheel(
    order: List<String>, mixes: Map<String, HomeWheelMix>, playbackAllowed: Boolean, playing: Boolean,
    playingGenre: String? = null,
    onPlay: (HomeWheelMix) -> Unit,
) {
    // Keep the visible order as soon as the listener engages, including across lazy item disposal.
    var frozen by rememberSaveable { mutableStateOf<List<String>?>(null) }
    val choices = remember(frozen, order) {
        frozen?.let { previous -> previous.filter { it in order } + order.filterNot { it in previous } } ?: order
    }
    if (choices.isEmpty()) return
    val signs = rememberPulseSigns()
    val symbols = remember(signs, choices, mixes) { signs.wheelSymbols(choices, mixes) }
    fun idAt(index: Int) = choices[Math.floorMod(index - WheelStart, choices.size)]
    val wheel = rememberLazyListState(initialFirstVisibleItemIndex = WheelStart)
    val scope = rememberCoroutineScope()
    val animateScroll = rememberInterfaceAnimationsEnabled()
    val centerIndex by remember(wheel) {
        derivedStateOf {
            val layout = wheel.layoutInfo
            val middle = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
            layout.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2 - middle) }?.index
        }
    }
    LaunchedEffect(wheel.isScrollInProgress) {
        if (frozen == null && wheel.isScrollInProgress) frozen = order.toList()
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val width = maxWidth.coerceAtMost(480.dp) * .38f
            LazyRow(
                state = wheel, flingBehavior = rememberSnapFlingBehavior(wheel),
                modifier = Modifier.fillMaxWidth().testTag("home-wave-wheel"),
                contentPadding = PaddingValues(horizontal = (maxWidth - width) / 2, vertical = 22.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(Int.MAX_VALUE) { index ->
                    val id = idAt(index)
                    val sign = symbols[id]
                    val tint = sign?.let { lerp(it.tint, Color(0xFF17162A), .64f) }
                        ?: (cards[id] ?: namedCards[id])?.tint ?: genreTints[Math.floorMod(id.hashCode(), genreTints.size)]
                    val selected = index == centerIndex
                    val mix = mixes[id]
                    val playSelected = selected && mix != null
                    val playbackLift by animateFloatAsState(
                        targetValue = if (selected && playing && id == playingGenre) 1f else 0f,
                        animationSpec = tween(if (animateScroll) 280 else 0),
                        label = "wave-wheel-playing",
                    )
                    Box(
                        Modifier.width(width).graphicsLayer {
                            val layout = wheel.layoutInfo
                            val cell = layout.visibleItemsInfo.firstOrNull { it.index == index }
                            val middle = (layout.viewportStartOffset + layout.viewportEndOffset) * .5f
                            val distance = if (cell == null) 0f else ((cell.offset + cell.size * .5f - middle) / size.width).coerceIn(-1.5f, 1.5f)
                            rotationZ = distance * 8f
                            translationY = (abs(distance) * 14f - playbackLift * 4f).dp.toPx()
                            scaleX = 1f - abs(distance) * .09f + playbackLift * .035f
                            scaleY = scaleX
                        }.clip(CircleShape)
                            .background(Brush.linearGradient(listOf(tint, Color(0xFF242230)), start = Offset.Zero))
                            .then(if (selected) Modifier.border(2.dp, lerp(tint, Color.White, .5f), CircleShape) else Modifier)
                            .selectable(
                                selected = selected,
                                enabled = !playSelected || playbackAllowed,
                                role = if (playSelected) Role.Button else Role.RadioButton,
                                onClick = {
                                    if (frozen == null) frozen = order.toList()
                                    if (index == centerIndex && !wheel.isScrollInProgress) {
                                        if (playbackAllowed) mix?.let(onPlay)
                                    } else {
                                        scope.launch {
                                            if (animateScroll) wheel.animateScrollToItem(index) else wheel.scrollToItem(index)
                                        }
                                    }
                                },
                            )
                            .heightIn(min = 84.dp).padding(horizontal = 6.dp, vertical = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            if (sign != null) PulseSymbol(sign, Modifier.size(26.dp))
                            Text(homeWaveGenreLabel(id).orEmpty(), style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, color = Color.White)
                        }
                    }
                }
            }
        }
        val center = idAt(centerIndex ?: WheelStart)
        if (mixes[center] == null) {
            Text(
                stringResource(R.string.home_wheel_unavailable),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
        }
    }
}
