package app.autplay.ui

import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.activity.compose.BackHandler
import app.autplay.application.recommendation.MueWheel
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.autplay.application.recommendation.HomeWheelTags
import app.autplay.application.recommendation.PlaylistThemes
import app.autplay.application.recommendation.NamedWaveMix
import app.autplay.R
import app.autplay.application.recommendation.HomeWheelMix
import androidx.compose.runtime.saveable.rememberSaveable
import kotlin.math.abs
import kotlin.math.cos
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
    (cards[genre] ?: namedCards[genre])?.label?.let { stringResource(it) }
        // Search needs a label on its first frame, before the artwork coroutine completes.
        ?: PlaylistThemes.label(genre, androidx.compose.ui.platform.LocalResources.current.configuration.locales[0].language == "ru")
        ?: HomeWheelTags.customLabel(genre) ?: rememberPulseSigns()[MueWheel.sign(genre)]?.title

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
    val roots = remember(frozen, order) {
        frozen?.let { previous -> previous.filter { it in order } + order.filterNot { it in previous } } ?: order
    }
    if (roots.isEmpty()) return
    var trail by rememberSaveable { mutableStateOf(listOf<String>()) }
    var returnTo by rememberSaveable { mutableStateOf<String?>(null) }
    val path = trail.takeWhile { it in mixes }
    LaunchedEffect(path) { if (trail != path) trail = path }
    val parent = path.lastOrNull()
    val choices = remember(parent, roots, mixes) {
        if (parent == null) roots else MueWheel.level(parent, mixes)
    }
    fun up() {
        returnTo = parent
        trail = path.dropLast(1)
    }
    BackHandler(enabled = parent != null) { up() }
    key(parent, choices.size <= 2) {
        val anchor = choices.indexOf(returnTo).coerceAtLeast(0)
        WheelLevel(choices, mixes, playbackAllowed, playing, playingGenre, anchor, parent != null || returnTo != null,
            freeze = { if (frozen == null) frozen = order.toList() },
            onPlay = onPlay,
            descend = { mix ->
                if (mix.genre != parent && MueWheel.children(mix.genre, mixes).isNotEmpty()) {
                    returnTo = null
                    trail = path + mix.genre
                }
            },
        )
    }
}

@Composable
private fun WheelLevel(
    choices: List<String>, mixes: Map<String, HomeWheelMix>, playbackAllowed: Boolean, playing: Boolean,
    playingGenre: String?, anchor: Int, revealNeighbors: Boolean, freeze: () -> Unit,
    onPlay: (HomeWheelMix) -> Unit, descend: (HomeWheelMix) -> Unit,
) {
    val start = if (choices.size <= 2) 0 else WheelStart
    fun idAt(index: Int) = choices[Math.floorMod(index - start, choices.size)]
    val wheel = rememberLazyListState(initialFirstVisibleItemIndex = start + anchor)
    var centering by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val animateScroll = rememberInterfaceAnimationsEnabled()
    // The chosen chip stays put as related choices unfold from its sides.
    // Motion follows the application's and Android's reduced-motion settings.
    val reveal = remember { Animatable(if (animateScroll && revealNeighbors) 0f else 1f) }
    LaunchedEffect(animateScroll) {
        if (animateScroll && reveal.value < 1f) reveal.animateTo(1f, tween(PlaybackMotion.CoverSlideMs))
        else reveal.snapTo(1f)
    }
    val centerIndex by remember(wheel) {
        derivedStateOf {
            val layout = wheel.layoutInfo
            val middle = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
            layout.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2 - middle) }?.index
        }
    }
    LaunchedEffect(wheel.isScrollInProgress) {
        if (wheel.isScrollInProgress) freeze()
    }
    val signs = rememberPulseSigns()
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    val symbols = remember(choices, signs) {
        // A primary chip must never inherit the artwork of a coincidentally shared intersection.
        choices.associateWith { signs[MueWheel.sign(it)] }
    }
    // Distinct mixes can share the same intersection. Keep their original names in that case.
    val uniqueTitles = remember(symbols) {
        symbols.values.filterNotNull().groupingBy { it.title }.eachCount().filterValues { it == 1 }.keys
    }
    val peaks = remember(choices, symbols) { choices.map { symbols[it]?.peaks } }
    val colors = remember(choices, symbols, dark) {
        choices.map { id ->
            val base = symbols[id]?.tint ?: (cards[id] ?: namedCards[id])?.tint
                ?: genreTints[Math.floorMod(id.hashCode(), genreTints.size)]
            base.wheelTone(dark)
        }
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(Modifier.widthIn(max = 510.dp).fillMaxWidth()) {
            val width = maxWidth / 3
            val unit = width / 135
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            PulseRibbon(colors, peaks, playing, Modifier.fillMaxWidth().height(unit * 100)
                .graphicsLayer { scaleX = if (rtl) -1f else 1f }) {
                val stride = wheel.layoutInfo.visibleItemsInfo.firstOrNull()?.size ?: 1
                Math.floorMod(wheel.firstVisibleItemIndex - start, choices.size) +
                    wheel.firstVisibleItemScrollOffset.toFloat() / stride.coerceAtLeast(1)
            }
            LazyRow(
                state = wheel, flingBehavior = rememberSnapFlingBehavior(wheel),
                modifier = Modifier.fillMaxWidth().testTag("home-wave-wheel"),
                contentPadding = PaddingValues(horizontal = (maxWidth - width) / 2),
            ) {
                items(if (choices.size <= 2) choices.size else Int.MAX_VALUE) { index ->
                    val id = idAt(index)
                    val selected = index == centerIndex
                    val mix = mixes[id]
                    val playSelected = mix != null
                    val tint = colors[Math.floorMod(index - start, colors.size)]
                    val symbol = symbols[id]
                    val name = (cards[id] ?: namedCards[id])?.label?.let { stringResource(it) }
                        ?: symbol?.title ?: HomeWheelTags.customLabel(id).orEmpty()
                    val title = symbol?.takeIf { '+' in it.key && it.title in uniqueTitles }?.title ?: name
                    Column(
                        Modifier.width(width).graphicsLayer {
                            val layout = wheel.layoutInfo
                            val cell = layout.visibleItemsInfo.firstOrNull { it.index == index }
                            val middle = (layout.viewportStartOffset + layout.viewportEndOffset) * .5f
                            val d = if (cell == null) 0f else (cell.offset + cell.size * .5f - middle) / size.width
                            val side = .5f - .5f * cos(abs(d).coerceAtMost(1f) * Math.PI.toFloat())
                            rotationZ = d.coerceIn(-1f, 1f) * (if (rtl) -4f else 4f)
                            val entering = (1f - reveal.value) * side
                            translationX = -d * size.width * .55f * (1f - reveal.value)
                            translationY = (side * 16 - entering * 10) * unit.toPx()
                            scaleX = 1f - side * .107f - entering * .12f
                            scaleY = scaleX
                            alpha = (1f - side * .24f) * (1f - entering)
                        }
                            .semantics { if (title != name) stateDescription = name }
                            .selectable(
                                selected = selected,
                                enabled = !centering && (!playSelected || playbackAllowed),
                                role = if (playSelected) Role.Button else Role.RadioButton,
                                onClick = {
                                    if (centering || wheel.isScrollInProgress) return@selectable
                                    freeze()
                                    // Dispatch once on a tap. Dragging, centering and going back are silent.
                                    if (playbackAllowed && mix != null) onPlay(mix)
                                    if (index != centerIndex) {
                                        centering = true
                                        scope.launch {
                                            try {
                                                if (animateScroll) wheel.animateScrollToItem(index)
                                                else wheel.scrollToItem(index)
                                                if (playbackAllowed && mix != null) descend(mix)
                                            } finally { centering = false }
                                        }
                                    } else if (playbackAllowed && mix != null) descend(mix)
                                },
                            )
                            .heightIn(min = 96.dp).padding(top = unit * 30, bottom = 22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        PulseSymbol(symbol, tint, Modifier.size(unit * 28))
                        Spacer(Modifier.height(8.dp))
                        Text(title, style = MaterialTheme.typography.titleSmall,
                            fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            fontWeight = if (playing && id == playingGenre) FontWeight.Bold else FontWeight.SemiBold,
                            textAlign = TextAlign.Center, color = if (selected) tint else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
        // Announce only a settled choice, never the items passing through the centre.
        if (!centering && !wheel.isScrollInProgress && centerIndex?.let { idAt(it) !in mixes } == true) {
            Text(
                text = stringResource(R.string.home_wheel_unavailable),
                modifier = Modifier.widthIn(max = 510.dp).padding(horizontal = 24.dp)
                    .padding(bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
