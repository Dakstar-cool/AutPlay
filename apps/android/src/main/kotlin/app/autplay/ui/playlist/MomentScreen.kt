@file:Suppress("UnsafeOptInUsageError")

package app.autplay.ui.playlist

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.library.MomentRepository
import app.autplay.data.local.*
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.playback.*
import app.autplay.playback.presentation.PlaybackPresentationState
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private data class EditMoment(
    val ref: String, val mediaId: String? = null, val position: Long = 0, val duration: Long? = null,
    val old: MomentEntry? = null,
)

@Composable
internal fun MomentButton(state: PlaybackPresentationState? = null) {
    var open by remember { mutableStateOf(false) }
    var initial by remember { mutableStateOf<EditMoment?>(null) }
    if (state != null) {
        MomentRest(state.mediaId)
        val invalid by remember(state.mediaId) {
            PlaybackRuntimeState.state.map { it.queueEntryId == state.mediaId && it.unavailableReason == "MOMENT_UNAVAILABLE" }
                .distinctUntilChanged()
        }.collectAsState(false)
        if (invalid) {
            Text(stringResource(R.string.moments_unavailable), color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            OutlinedButton(onClick = { initial = null; open = true }) {
                Text(stringResource(R.string.moments_title))
            }
        }
    }
    TextButton(onClick = {
        initial = state?.localTrackRefId?.let { EditMoment(it, state.mediaId, state.positionMs, state.durationMs) }
        open = true
    }, modifier = Modifier.heightIn(min = 48.dp).testTag(if (state == null) "moments" else "save-moment")) {
        Text(stringResource(if (state?.localTrackRefId == null) R.string.moments_title else R.string.moments_save))
    }
    if (!open) return
    val context = LocalContext.current.applicationContext
    val settings by remember(context) { applicationNonSecretSettingsStore(context).settings }.collectAsState(null)
    val profile = settings?.let { it.activeServerProfileId?.value ?: "legacy-unscoped" } ?: return
    val owner = remember { profile }
    if (owner != profile || settings?.accountSignedOut == true) {
        LaunchedEffect(Unit) { open = false }
        return
    }
    val repo = remember(profile) { MomentRepository(AutPlayRuntime.database(context), profile) }
    MomentDialog(repo, initial) { open = false }
}

@Composable
private fun MomentRest(mediaId: String?) {
    val waiting by MomentStatus.waiting.collectAsState()
    val wait = waiting?.takeIf { it.entry == mediaId } ?: return
    val deadline = wait.deadline
    if (deadline == null) {
        Text(stringResource(R.string.moments_wait), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    } else {
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        var left by remember(wait) { mutableLongStateOf(deadline - SystemClock.elapsedRealtime()) }
        LaunchedEffect(wait) {
            while (left > 0) {
                delay(minOf(left, 1000L))
                left = deadline - SystemClock.elapsedRealtime()
            }
        }
        Text(stringResource(R.string.moments_rest, (left.coerceAtLeast(0) + 999) / 1000))
        TextButton(onClick = { scope.launch { ServicePlaybackSessionOwner(context).dispatch(PlaybackCommand.Pause) } }) {
            Text(stringResource(R.string.moments_cancel_rest))
        }
    }
}

@Composable
private fun MomentDialog(repo: MomentRepository, initial: EditMoment?, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lists by repo.playlists.collectAsState(emptyList())
    var selected by remember { mutableStateOf<String?>(initial?.old?.playlistId) }
    var edit by remember { mutableStateOf(initial) }
    var clip by remember { mutableStateOf<MomentClip?>(null) }
    var configure by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val list = lists.find { it.id == selected }
    val editor = edit
    val range = clip
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = false
        saved = false
        scope.launch {
            try { action() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    fun back() {
        error = false
        when {
            configure -> configure = false
            range != null -> clip = null
            editor != null && initial == null -> edit = null
            list != null -> { selected = null; saved = false }
            else -> close()
        }
    }
    fun save(id: String, target: EditMoment, value: MomentClip) = run {
        repo.save(id, target.ref, value, target.old)
        saved = true
        clip = null
        edit = null
        selected = id
    }
    Dialog(onDismissRequest = ::back) {
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(when {
                        configure && creating -> stringResource(R.string.moments_new_list)
                        range != null -> stringResource(R.string.moments_choose)
                        editor != null -> stringResource(R.string.moments_save)
                        else -> list?.name ?: stringResource(R.string.moments_title)
                    }, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 2)
                    TextButton(onClick = ::back) {
                        Text(stringResource(if (configure || range != null || list != null || editor != null && initial == null)
                            R.string.moments_back else R.string.moments_finish))
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (saved && list != null && !configure && editor == null) Text(stringResource(R.string.moments_saved),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.primary)
                if (error) Text(stringResource(R.string.moments_error), color = MaterialTheme.colorScheme.error)
                when {
                    configure -> MomentSettings(list.takeUnless { creating }, busy) { old, name, mode, rest, delete ->
                        run {
                            if (range != null && editor != null && creating) {
                                selected = repo.createWithMoment(name, mode, rest, editor.ref, range)
                                saved = true
                                edit = null
                                clip = null
                            } else {
                                selected = repo.configure(old, name, mode, rest, delete).takeUnless { delete }
                            }
                            configure = false
                        }
                    }
                    editor != null && range == null -> MomentEditor(repo.profile, editor) { value ->
                        if (editor.old != null) save(editor.old.playlistId, editor, value) else clip = value
                    }
                    list == null || range != null -> LazyColumn {
                        item {
                            Button(onClick = { creating = true; configure = true }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.moments_new_list))
                            }
                        }
                        itemsIndexed(lists, key = { _, row -> row.id }) { _, row ->
                            TextButton(onClick = {
                                if (range != null && editor != null) save(row.id, editor, range)
                                else selected = row.id
                            }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                                Column(Modifier.fillMaxWidth()) {
                                    Text(row.name, style = MaterialTheme.typography.titleMedium)
                                    Text(modeText(MomentMode.valueOf(row.mode)), style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                    else -> MomentList(repo, list, onSettings = { creating = false; configure = true },
                        onEdit = { edit = EditMoment(checkNotNull(it.ref), old = it.entry) },
                        onPlay = { run { repo.play(it, ServicePlaybackSessionOwner(context)); close() } },
                        onMove = { row, step -> run { repo.move(row, step) } },
                        onRemove = { run { repo.remove(it) } })
                }
            }
        }
    }
}

@Composable
private fun modeText(mode: MomentMode) = stringResource(when (mode) {
    MomentMode.CONTINUOUS -> R.string.moments_continuous
    MomentMode.SETS -> R.string.moments_sets
    MomentMode.INTERVAL -> R.string.moments_interval
})

@Composable
private fun MomentSettings(
    list: MomentPlaylist?, busy: Boolean,
    submit: (MomentPlaylist?, String, MomentMode, Int, Boolean) -> Unit,
) {
    val old = remember { list }
    var name by remember { mutableStateOf(old?.name.orEmpty()) }
    var seconds by remember { mutableStateOf((old?.restSeconds ?: 60).toString()) }
    var mode by remember { mutableStateOf(old?.mode?.let(MomentMode::valueOf) ?: MomentMode.CONTINUOUS) }
    var confirm by remember { mutableStateOf(false) }
    val rest = seconds.toIntOrNull() ?: 0
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(name, { if (it.length <= 120) name = it }, singleLine = true,
            label = { Text(stringResource(R.string.moments_name)) })
        MomentMode.entries.forEach { option ->
            TextButton(onClick = { mode = option }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .semantics { selected = mode == option }) {
                RadioButton(selected = mode == option, onClick = null)
                Spacer(Modifier.width(10.dp))
                Text(modeText(option), Modifier.weight(1f))
            }
        }
        if (mode == MomentMode.SETS) Text(stringResource(R.string.moments_set_hint))
        if (mode == MomentMode.INTERVAL) OutlinedTextField(seconds, {
            if (it.length <= 4 && it.all(Char::isDigit)) seconds = it
        }, label = { Text(stringResource(R.string.moments_seconds)) }, isError = rest !in 1..3600, singleLine = true)
        Button(onClick = { submit(old, name, mode, rest.takeIf { it in 1..3600 } ?: old?.restSeconds ?: 60, false) },
            enabled = !busy && name.isNotBlank() && (mode != MomentMode.INTERVAL || rest in 1..3600),
            modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.moments_done)) }
        if (old != null) {
            if (confirm) Text(stringResource(R.string.moments_remove, old.name))
            TextButton(onClick = {
                if (confirm) submit(old, old.name, MomentMode.valueOf(old.mode), old.restSeconds, true)
                else confirm = true
            }) { Text(stringResource(R.string.moments_delete), color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun MomentList(
    repo: MomentRepository, list: MomentPlaylist, onSettings: () -> Unit, onEdit: (MomentRow) -> Unit,
    onPlay: (MomentRow) -> Unit, onMove: (MomentEntry, Int) -> Unit, onRemove: (MomentEntry) -> Unit,
) {
    val rows by remember(list.id) { repo.dao.rows(repo.profile, list.id) }.collectAsState(emptyList())
    var removal by remember { mutableStateOf<String?>(null) }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            TextButton(onClick = onSettings) {
                val rest = if (list.mode == MomentMode.INTERVAL.name)
                    " · " + stringResource(R.string.moments_rest, list.restSeconds) else ""
                Text(modeText(MomentMode.valueOf(list.mode)) + rest + " · " + stringResource(R.string.moments_edit))
            }
            if (rows.isEmpty()) Text(stringResource(R.string.moments_empty))
        }
        itemsIndexed(rows, key = { _, row -> row.entry.id }) { index, row ->
            val entry = row.entry
            val title = entry.title ?: stringResource(R.string.moments_track)
            Column {
                HorizontalDivider()
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
                RangeText(entry.startMs, entry.endMs)
                if (row.ref == null) Text(stringResource(R.string.moments_unavailable))
                Row {
                    Button(onClick = { onPlay(row) }, enabled = row.ref != null, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.moments_play))
                    }
                    TextButton(onClick = { onEdit(row) }, enabled = row.ref != null, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.moments_edit))
                    }
                }
                if (removal == entry.id) Text(stringResource(R.string.moments_remove, title))
                Row {
                    TextButton({ onMove(entry, -1) }, Modifier.weight(1f), enabled = index > 0) {
                        Text(stringResource(R.string.moments_move_up))
                    }
                    TextButton({ onMove(entry, 1) }, Modifier.weight(1f), enabled = index < rows.lastIndex) {
                        Text(stringResource(R.string.moments_move_down))
                    }
                    TextButton({
                        if (removal == entry.id) onRemove(entry) else removal = entry.id
                    }, Modifier.weight(1.3f)) {
                        Text(stringResource(R.string.moments_delete), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

private fun clock(ms: Long): String =
    String.format(Locale.getDefault(), "%02d:%02d.%03d", ms / 60_000, ms / 1000 % 60, ms % 1000).trimEnd('0').trimEnd('.')

@Composable
private fun RangeText(start: Long, end: Long) {
    Text(stringResource(R.string.moments_range, clock(start), clock(end), clock(end - start)),
        style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun MomentEditor(profile: String, edit: EditMoment, choose: (MomentClip) -> Unit) {
    val context = LocalContext.current.applicationContext
    var source by remember(edit) { mutableStateOf<MomentSource?>(null) }
    var failed by remember(edit) { mutableStateOf(false) }
    LaunchedEffect(edit) {
        try {
            source = loadMomentSource(context, profile, edit.ref, edit.mediaId, edit.position, edit.duration)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failed = true }
    }
    val ready = source
    if (ready == null) {
        Text(stringResource(if (failed) R.string.moments_unavailable else R.string.moments_loading))
        return
    }
    val bounds = ready.bounds
    val recent = MomentClip.recent(ready.version, bounds, ready.position)
    val existing = edit.old?.takeIf {
        it.version == ready.version && it.startMs >= bounds.startMs && it.endMs <= bounds.endMs
    }
    val initial = existing?.let { MomentClip(it.version, it.startMs, it.endMs) } ?: recent
        ?: MomentClip(ready.version, bounds.startMs, minOf(bounds.endMs, bounds.startMs + 30_000))
    var start by remember(ready) { mutableLongStateOf(initial.startMs) }
    var end by remember(ready) { mutableLongStateOf(initial.endMs) }
    val clip = MomentClip(ready.version, start, end)
    var request by remember { mutableStateOf<MomentStatus.Preview?>(null) }
    val scope = rememberCoroutineScope()
    val preview by MomentStatus.preview.collectAsState()
    val failure by MomentStatus.failed.collectAsState()
    val playing = request != null && request === preview
    fun stop() { request?.let { MomentStatus.preview.compareAndSet(it, null) } }
    DisposableEffect(ready) { onDispose { stop() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { stop() }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ready.title?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
        if (edit.old != null && existing == null || request != null && failure === request) {
            Text(stringResource(R.string.moments_unavailable), color = MaterialTheme.colorScheme.error)
        }
        RangeText(start, end)
        MomentWave(ready, start, end) { left, right ->
            stop()
            start = left
            end = right
        }
        FineControl(stringResource(R.string.moments_start, clock(start)), start, bounds.startMs, end - 1) { stop(); start = it }
        FineControl(stringResource(R.string.moments_end, clock(end)), end, start + 1, bounds.endMs) { stop(); end = it }
        if (edit.old == null) {
            OutlinedButton(onClick = {
                stop()
                recent?.let { start = it.startMs; end = it.endMs }
            }, enabled = recent != null, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.moments_last)) }
        }
        OutlinedButton(onClick = {
            if (playing) stop() else {
                val command = MomentStatus.Preview(profile, ready.ref, clip)
                request = command
                MomentStatus.preview.value = command
                scope.launch {
                    // Ensure the session service is running even if the editor was opened
                    // directly from the library after a cold launch.
                    try {
                        ServicePlaybackSessionOwner(context).dispatch(PlaybackCommand.ObserveOnline)
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) {
                        MomentStatus.failed.value = command
                        MomentStatus.preview.compareAndSet(command, null)
                    }
                }
            }
        }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (playing) R.string.moments_stop else R.string.moments_preview))
        }
        Button(onClick = { stop(); choose(clip) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (edit.old == null) R.string.moments_choose else R.string.moments_done))
        }
    }
}

@Composable
private fun FineControl(label: String, value: Long, low: Long, high: Long, change: (Long) -> Unit) {
    Text(label)
    Row {
        listOf(-1000L, -100L, 100L, 1000L).forEach { delta ->
            val text = (if (delta > 0) "+" else "") +
                java.text.NumberFormat.getInstance().format(delta / 1000.0)
            val description = stringResource(R.string.moments_fine, label, text)
            TextButton(onClick = { change((value + delta).coerceIn(low, high)) },
                enabled = if (delta > 0) value < high else value > low,
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = description }) {
                Text(text)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MomentWave(source: MomentSource, start: Long, end: Long, change: (Long, Long) -> Unit) {
    val context = LocalContext.current.applicationContext
    var wave by remember(source) { mutableStateOf<FloatArray?>(null) }
    var loading by remember(source) { mutableStateOf(true) }
    LaunchedEffect(source) {
        try { wave = momentWaveform(context, source) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { wave = null }
        finally { loading = false }
    }
    val bounds = source.bounds
    val scheme = MaterialTheme.colorScheme
    val label = stringResource(R.string.moments_cut)
    val range = bounds.startMs.toFloat()..bounds.endMs.toFloat()
    Box(Modifier.fillMaxWidth().height(96.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().padding(horizontal = 10.dp)) {
            val data = wave ?: return@Canvas
            val width = size.width / data.size
            data.forEachIndexed { index, level ->
                val t = bounds.startMs + (bounds.endMs - bounds.startMs) * index / data.size
                val x = (index + .5f) * width
                val height = maxOf(1f, level * size.height * .45f)
                drawLine(if (t in start until end) scheme.primary else scheme.outlineVariant,
                    Offset(x, center.y - height), Offset(x, center.y + height), width * .8f)
            }
        }
        RangeSlider(start.toFloat()..end.toFloat(), { next ->
            val left = next.start.toLong().coerceIn(bounds.startMs, bounds.endMs - 1)
            change(left, next.endInclusive.toLong().coerceIn(left + 1, bounds.endMs))
        }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            valueRange = range, colors = SliderDefaults.colors(activeTrackColor = scheme.primary.copy(alpha = .45f),
                inactiveTrackColor = scheme.outlineVariant.copy(alpha = .45f)))
    }
    if (wave == null) Text(stringResource(if (loading) R.string.moments_analyzing else R.string.moments_wave_error),
        style = MaterialTheme.typography.bodySmall)
}
