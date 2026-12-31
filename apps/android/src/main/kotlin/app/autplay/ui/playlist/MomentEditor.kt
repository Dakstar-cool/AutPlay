package app.autplay.ui.playlist

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.autplay.R
import app.autplay.ui.AutPlayArtwork
import app.autplay.ui.AutPlayTokens
import app.autplay.playback.*
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun momentTime(ms: Long): String {
    val seconds = ms / 1_000
    val time = if (seconds < 3600) String.format(Locale.getDefault(), "%02d:%02d", seconds / 60, seconds % 60)
        else String.format(Locale.getDefault(), "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    if (ms % 1_000 == 0L) return time
    return time + String.format(Locale.getDefault(), ".%03d", ms % 1_000).trimEnd('0')
}

internal enum class MomentEdge { Start, End }

private const val MOMENT_ADJUSTMENT_MS = 1_000L

internal fun MomentClip.nudged(edge: MomentEdge, delta: Long, bounds: PlaybackWindow): MomentClip =
    when (edge) {
        MomentEdge.Start -> copy(startMs = (startMs + delta).coerceIn(bounds.startMs, endMs - 1))
        MomentEdge.End -> copy(endMs = (endMs + delta).coerceIn(startMs + 1, bounds.endMs))
    }

internal class MomentDraft {
    var source by mutableStateOf<MomentSource?>(null)
    var failed by mutableStateOf(false)
    var wave by mutableStateOf<FloatArray?>(null)
    var analyzing by mutableStateOf(true)
    var clip by mutableStateOf<MomentClip?>(null)
        private set
    var name by mutableStateOf("")
    val customTitle: String? get() = name.trim().takeIf { it.isNotEmpty() }
    var needsRange by mutableStateOf(false)
        private set

    fun initialize(ready: MomentSource, edit: EditMoment) {
        name = edit.old?.title?.takeUnless { it == ready.title }.orEmpty()
        val window = ready.bounds
        val old = edit.old?.takeIf {
            it.version == ready.version && it.startMs >= window.startMs && it.endMs <= window.endMs
        }
        needsRange = edit.old != null && old == null
        clip = old?.let { MomentClip(it.version, it.startMs, it.endMs) }
            ?: MomentClip.recent(ready.version, window, ready.position)
            ?: MomentClip(ready.version, window.startMs, minOf(window.endMs, window.startMs + 30_000))
        source = ready
    }

    fun select(start: Long, end: Long) {
        val ready = checkNotNull(source)
        val left = start.coerceIn(ready.bounds.startMs, ready.bounds.endMs - 1)
        val right = end.coerceIn(left + 1, ready.bounds.endMs)
        clip = MomentClip(ready.version, left, right)
        needsRange = false
    }

    fun nudge(edge: MomentEdge, delta: Long) {
        clip = checkNotNull(clip).nudged(edge, delta, checkNotNull(source).bounds)
        needsRange = false
    }
}

@Composable
internal fun rememberMomentDraft(session: MomentSession, edit: EditMoment): MomentDraft {
    val draft = remember(session, edit) { MomentDraft() }
    LaunchedEffect(draft) {
        val ready = try { session.load(edit) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { draft.failed = true; return@LaunchedEffect }
        draft.initialize(ready, edit)
        try { draft.wave = session.waveform(ready) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { draft.wave = null }
        finally { draft.analyzing = false }
    }
    return draft
}

@Composable
internal fun ColumnScope.MomentEditor(
    session: MomentSession, edit: EditMoment, draft: MomentDraft, busy: Boolean, choose: (MomentClip) -> Unit,
) {
    val source = draft.source
    val clip = draft.clip
    if (source == null || clip == null) {
        MomentNotice(if (draft.failed) R.string.moments_unavailable else R.string.moments_loading, draft.failed)
        return
    }
    val bounds = source.bounds
    val recent = MomentClip.recent(source.version, bounds, source.position)
    var request by remember(draft) { mutableStateOf<MomentStatus.Preview?>(null) }
    val active by session.preview.collectAsStateWithLifecycle()
    val failure by session.failed.collectAsStateWithLifecycle()
    val preview = request?.takeIf { it === active }
    val scope = rememberCoroutineScope()
    fun stop() {
        request?.let { session.preview.compareAndSet(it, null) }
        request = null
    }
    fun togglePreview() {
        if (request != null && request === session.preview.value) {
            stop()
            return
        }
        val command = MomentStatus.Preview(session.repo.profile, source.ref, checkNotNull(draft.clip))
        request = command
        session.preview.value = command
        scope.launch {
            // Cold library launch may not yet have a playback service.
            try { session.owner.dispatch(PlaybackCommand.ObserveOnline) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                if (session.preview.compareAndSet(command, null)) session.failed.value = command
            }
        }
    }
    DisposableEffect(draft) { onDispose { stop() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { stop() }
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale
        val wide = maxWidth >= 312.dp * scale
        val stack = maxWidth < 338.dp * scale || bounds.endMs >= 3_600_000L ||
            (maxOf(momentTime(clip.startMs).length, momentTime(clip.endMs).length) > 7 && maxWidth < 398.dp * scale)
        // Grow into the gap below the name unless a second row or a warning needs it.
        val available = maxHeight - 248.dp - 190.dp * scale
        val coverLimit = if (stack || draft.needsRange) 196.dp else 232.dp
        val cover = (available - 58.dp).coerceIn(88.dp, coverLimit).coerceAtMost(maxWidth)
        val bottomGap = (available - cover).coerceIn(0.dp, 58.dp)
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val title = source.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.track_untitled)
            AutPlayArtwork(title, Modifier.clearAndSetSemantics {}, size = cover, painter = session.artwork(source.ref))
            Spacer(Modifier.height(8.dp))
            val artist = source.artist?.takeIf { it.isNotBlank() }
            Column(Modifier.semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.CenterHorizontally) {
                if (artist != null) Text(artist, style = MaterialTheme.typography.bodyMedium,
                    color = AutPlayTokens.colors.mutedText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(title, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
                    color = AutPlayTokens.colors.mutedText, maxLines = if (artist == null) 2 else 1,
                    overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(12.dp))
            MomentName(draft, busy)
            Spacer(Modifier.weight(1f))
            Spacer(Modifier.height(12.dp))
            val duration = momentTime(clip.endMs - clip.startMs)
            val range = stringResource(R.string.moments_range, momentTime(clip.startMs), momentTime(clip.endMs), duration)
            val reset: @Composable () -> Unit = {
                TextButton(onClick = { stop(); recent?.let { draft.select(it.startMs, it.endMs) } },
                    enabled = !busy && recent != null, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.moments_last))
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                IconButton(onClick = ::togglePreview, enabled = !busy,
                    modifier = Modifier.size(48.dp).testTag("moment-preview")) {
                    Box(Modifier.size(44.dp).background(MaterialTheme.colorScheme.primary, CircleShape),
                        contentAlignment = Alignment.Center) {
                        if (preview == null) Icon(painterResource(R.drawable.ic_autplay_play),
                            stringResource(R.string.moments_preview), Modifier.size(22.dp),
                            tint = MaterialTheme.colorScheme.onPrimary)
                        else {
                            val label = stringResource(R.string.moments_stop)
                            Box(Modifier.size(14.dp).background(MaterialTheme.colorScheme.onPrimary,
                                MaterialTheme.shapes.extraSmall).semantics { contentDescription = label })
                        }
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(duration, Modifier.semantics { contentDescription = range },
                        style = MaterialTheme.typography.titleMedium)
                    if (preview != null) PreviewPosition(preview)
                }
                if (wide && edit.old == null) reset()
            }
            if (!wide && edit.old == null) reset()
            if (draft.needsRange) MomentNotice(R.string.moments_replace_range, error = true)
            if (request != null && failure === request) MomentNotice(R.string.moments_unavailable, error = true)
            Spacer(Modifier.height(8.dp))
            MomentWave(bounds, clip, draft.wave, preview, !busy) { start, end ->
                stop()
                if (start != clip.startMs) draft.select(minOf(start, clip.endMs - 1), clip.endMs)
                else draft.select(clip.startMs, end)
            }
            if (draft.wave == null) Text(stringResource(if (draft.analyzing) R.string.moments_analyzing
                else R.string.moments_wave_error), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            val edgeTile: @Composable (MomentEdge, Modifier) -> Unit = { edge, modifier ->
                MomentEdgeTile(modifier, edge, clip, bounds, busy) { delta ->
                    stop()
                    draft.nudge(edge, delta)
                }
            }
            if (stack) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MomentEdge.entries.forEach { edgeTile(it, Modifier.fillMaxWidth()) }
            } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MomentEdge.entries.forEach { edgeTile(it, Modifier.weight(1f)) }
            }
            Spacer(Modifier.height(bottomGap))
        }
    }
    Button(onClick = { stop(); choose(checkNotNull(draft.clip)) }, enabled = !busy && !draft.needsRange,
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp).heightIn(min = 48.dp).testTag("moment-submit")) {
        Text(stringResource(if (edit.old == null) R.string.moments_choose_action else R.string.moments_done),
            textAlign = TextAlign.Center)
    }
}

@Composable
private fun MomentName(draft: MomentDraft, busy: Boolean) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val label = stringResource(R.string.moments_custom_title)
    val style = MaterialTheme.typography.titleLarge.copy(textAlign = TextAlign.Center)
    TextField(
        value = draft.name,
        onValueChange = { value ->
            val cleaned = value.filterNot { it.isISOControl() || it == '\u2028' || it == '\u2029' }
            if (cleaned.length <= 120 || cleaned.length < draft.name.length) draft.name = cleaned
        },
        enabled = !busy, singleLine = true, textStyle = style,
        modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth().testTag("moment-title")
            .semantics { contentDescription = label },
        placeholder = { Text(stringResource(R.string.moments_name_hint), Modifier.fillMaxWidth(),
            style = style, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { Spacer(Modifier.width(20.dp)) },
        trailingIcon = { Icon(painterResource(R.drawable.ic_autplay_edit), null, Modifier.size(20.dp)) },
        colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent, disabledContainerColor = Color.Transparent),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = {
            keyboard?.hide()
            focus.clearFocus()
        }),
    )
}

@Composable
private fun MomentEdgeTile(
    modifier: Modifier, edge: MomentEdge, clip: MomentClip, bounds: PlaybackWindow,
    busy: Boolean, adjust: (Long) -> Unit,
) {
    val first = edge == MomentEdge.Start
    val prefix = if (first) "moment-start" else "moment-end"
    val time = momentTime(if (first) clip.startMs else clip.endMs)
    val label = stringResource(if (first) R.string.moments_start else R.string.moments_end, time)
    val button: @Composable (Long) -> Unit = { delta ->
        val text = (if (delta > 0) "+" else "") + NumberFormat.getInstance().format(delta / 1000.0)
        val action = stringResource(R.string.moments_fine, label, text)
        TextButton(onClick = { adjust(delta) }, enabled = !busy && clip.nudged(edge, delta, bounds) != clip,
            contentPadding = PaddingValues(0.dp),
            modifier = Modifier.size(48.dp).testTag(prefix + if (delta > 0) "-plus" else "-minus")
                .semantics { contentDescription = action }) {
            Text(if (delta > 0) "+" else "−", Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.titleLarge)
        }
    }
    Row(modifier.heightIn(min = 68.dp).background(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.shapes.medium),
        verticalAlignment = Alignment.CenterVertically) {
        button(-MOMENT_ADJUSTMENT_MS)
        Column(Modifier.weight(1f).padding(vertical = 6.dp).clearAndSetSemantics { contentDescription = label },
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(if (first) R.string.moments_start_label else R.string.moments_end_label),
                style = MaterialTheme.typography.bodySmall)
            Text(time, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        }
        button(MOMENT_ADJUSTMENT_MS)
    }
}

@Composable
private fun PreviewPosition(request: MomentStatus.Preview) {
    val position by request.position.collectAsStateWithLifecycle()
    val ms = position
    if (ms == null) Text(stringResource(R.string.moments_preview_loading), style = MaterialTheme.typography.labelLarge)
    else Text(stringResource(R.string.moments_preview_position, momentTime(ms)),
        Modifier.testTag("moment-preview-position"), style = MaterialTheme.typography.labelLarge)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MomentWave(
    bounds: PlaybackWindow, clip: MomentClip, wave: FloatArray?, preview: MomentStatus.Preview?,
    enabled: Boolean, change: (Long, Long) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val label = stringResource(R.string.moments_cut)
    val position = preview?.position?.collectAsStateWithLifecycle()
    val range = bounds.startMs.toFloat()..bounds.endMs.toFloat()
    // Draw the same absolute selection even when the optional waveform is unavailable.
    Surface(shape = MaterialTheme.shapes.medium, color = scheme.surfaceContainer) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            Canvas(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 36.dp, start = 2.dp, end = 2.dp)
                .height(112.dp).testTag("moment-wave")) {
                fun x(ms: Long) = (ms - bounds.startMs).toFloat() / (bounds.endMs - bounds.startMs) * size.width
                val left = x(clip.startMs)
                val right = x(clip.endMs)
                drawRect(scheme.primary.copy(alpha = .14f), Offset(left, 0f), Size(right - left, size.height))
                if (wave != null && wave.isNotEmpty()) {
                    val width = size.width / wave.size
                    wave.forEachIndexed { index, level ->
                        val bar = (index + .5f) * width
                        val height = maxOf(1f, level * size.height * .44f)
                        drawLine(if (bar in left..right) scheme.primary else scheme.outline,
                            Offset(bar, center.y - height), Offset(bar, center.y + height), width * .75f)
                    }
                }
                for (edge in listOf(left, right)) {
                    drawLine(scheme.primary, Offset(edge, 0f), Offset(edge, size.height),
                        3.dp.toPx(), StrokeCap.Round)
                    drawCircle(scheme.primary, 5.dp.toPx(), Offset(edge, 0f))
                }
                position?.value?.let { ms ->
                    val cursor = x(ms)
                    drawLine(scheme.surface, Offset(cursor, 0f), Offset(cursor, size.height), 5.dp.toPx())
                    drawLine(scheme.onSurface, Offset(cursor, 0f), Offset(cursor, size.height), 2.dp.toPx())
                }
            }
            RangeSlider(value = clip.startMs.toFloat()..clip.endMs.toFloat(), onValueChange = { next ->
                change(next.start.toLong(), next.endInclusive.toLong())
            }, modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().heightIn(min = 48.dp)
                .semantics { contentDescription = label }, enabled = enabled, valueRange = range)
        }
    }
}
