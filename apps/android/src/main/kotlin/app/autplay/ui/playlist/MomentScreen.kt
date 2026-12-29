@file:Suppress("UnsafeOptInUsageError")

package app.autplay.ui.playlist

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.library.MomentRepository
import app.autplay.data.local.MomentEntry
import app.autplay.data.local.MomentPlaylist
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.playback.*
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.ui.rememberTrackArtwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

internal data class EditMoment(
    val ref: String, val mediaId: String? = null, val position: Long = 0, val duration: Long? = null,
    val old: MomentEntry? = null,
)

/** Keep the screen, artwork and preview commands on the same account or isolated fixture. */
internal class MomentSession(
    val repo: MomentRepository,
    val owner: PlaybackSessionOwner,
    val load: suspend (EditMoment) -> MomentSource,
    val waveform: suspend (MomentSource) -> FloatArray?,
    val artwork: @Composable (String?) -> Painter?,
    val playback: StateFlow<PlaybackUiState>,
    val preview: MutableStateFlow<MomentStatus.Preview?>,
    val failed: MutableStateFlow<MomentStatus.Preview?>,
)

@Composable
internal fun MomentButton(state: PlaybackPresentationState? = null, session: MomentSession? = null) {
    var open by remember { mutableStateOf(false) }
    var initial by remember { mutableStateOf<EditMoment?>(null) }
    if (state != null) {
        val waiting by MomentStatus.waiting.collectAsStateWithLifecycle()
        val scope = rememberCoroutineScope()
        val context = LocalContext.current.applicationContext
        waiting?.takeIf { it.entry == state.mediaId }?.let { wait ->
            MomentRest(wait) {
                if (MomentStatus.waiting.value === wait) scope.launch {
                    (session?.owner ?: ServicePlaybackSessionOwner(context)).dispatch(PlaybackCommand.Pause)
                }
            }
        }
        val invalid by remember(session, state.mediaId) {
            (session?.playback ?: PlaybackRuntimeState.state)
                .map { it.queueEntryId == state.mediaId && it.unavailableReason == "MOMENT_UNAVAILABLE" }
                .distinctUntilChanged()
        }.collectAsStateWithLifecycle(false)
        if (invalid) {
            MomentNotice(R.string.moments_unavailable, error = true)
            OutlinedButton(onClick = { initial = null; open = true }, modifier = Modifier.heightIn(min = 48.dp)) {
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
    if (session != null) MomentScreen(session, initial) { open = false }
    else AccountMoments(initial) { open = false }
}

@Composable
internal fun AccountMoments(initial: EditMoment?, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val settings by remember(context) { applicationNonSecretSettingsStore(context).settings }.collectAsState(null)
    val profile = settings?.let { it.activeServerProfileId?.value ?: "legacy-unscoped" } ?: return
    val owner = remember { profile }
    if (profile != owner || settings?.accountSignedOut == true) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val session = remember(profile, context) {
        MomentSession(
            MomentRepository(AutPlayRuntime.database(context), profile), ServicePlaybackSessionOwner(context),
            load = { loadMomentSource(context, profile, it.ref, it.mediaId, it.position, it.duration) },
            waveform = { momentWaveform(context, it) }, artwork = { rememberTrackArtwork(it) },
            playback = PlaybackRuntimeState.state, preview = MomentStatus.preview, failed = MomentStatus.failed,
        )
    }
    MomentScreen(session, initial, close)
}

@Composable
internal fun MomentRest(wait: MomentTransitions.Wait, cancel: () -> Unit) {
    val deadline = wait.deadline
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (deadline == null) {
                MomentNotice(R.string.moments_next_ready)
            } else {
                var left by remember(wait) { mutableLongStateOf(deadline - SystemClock.elapsedRealtime()) }
                LaunchedEffect(wait) {
                    while (left > 0) {
                        delay((left - 1) % 1000 + 1)
                        left = deadline - SystemClock.elapsedRealtime()
                    }
                }
                // Do not announce every tick. The service alone decides when to resume.
                if (left > 0) {
                    Text(stringResource(R.string.moments_rest, (left + 999) / 1000),
                        style = MaterialTheme.typography.headlineMedium)
                } else MomentNotice(R.string.moments_starting_next)
                OutlinedButton(onClick = cancel, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.moments_cancel_rest))
                }
            }
        }
    }
}

@Composable
internal fun MomentNotice(message: Int, error: Boolean = false) {
    Text(stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
}

@Composable
private fun MomentScreen(session: MomentSession, initial: EditMoment?, close: () -> Unit) {
    val repo = session.repo
    val scope = rememberCoroutineScope()
    val summaries by repo.summaries.collectAsStateWithLifecycle(null)
    var selected by remember { mutableStateOf<String?>(null) }
    var edit by remember { mutableStateOf(initial) }
    var choosing by remember { mutableStateOf(false) }
    var configuring by remember { mutableStateOf(false) }
    var reordering by remember(selected) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var savedId by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf(false) }
    val list = summaries?.find { it.playlist.id == selected }?.playlist
    val editor = edit
    // Keep source, waveform, range and title across both nested screens.
    val draft = editor?.let { rememberMomentDraft(session, it) }

    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = false
        savedId = null
        scope.launch {
            try { action() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    fun back() {
        if (busy) return
        error = false
        when {
            reordering -> reordering = false
            configuring -> configuring = false
            choosing -> choosing = false
            editor != null && selected != null -> edit = null
            selected != null -> { selected = null; savedId = null; edit = null }
            else -> close()
        }
    }
    fun saved(entry: MomentEntry) {
        selected = entry.playlistId
        savedId = entry.id
        choosing = false
        edit = null
    }
    fun save(id: String, target: EditMoment, value: MomentClip) = run {
        saved(repo.save(id, target.ref, value, target.old, title = checkNotNull(draft).customTitle))
    }
    val nested = configuring || choosing || selected != null
    Dialog(onDismissRequest = ::back, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
    )) {
        Surface(Modifier.fillMaxSize().testTag("moment-screen")) {
            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 720.dp).fillMaxSize().padding(horizontal = 16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(when {
                            configuring && selected == null -> stringResource(R.string.moments_new_list)
                            choosing -> stringResource(R.string.moments_choose)
                            editor != null -> stringResource(if (editor.old == null) R.string.moments_save else R.string.moments_edit_title)
                            else -> list?.name ?: stringResource(R.string.moments_title)
                        }, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = ::back, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(if (nested) R.string.moments_back else R.string.moments_finish))
                        }
                    }
                    if (busy) {
                        var pending by remember { mutableStateOf(false) }
                        LaunchedEffect(Unit) { delay(400); pending = true }
                        if (pending) MomentNotice(R.string.moments_working)
                    }
                    if (error) MomentNotice(R.string.moments_error, error = true)
                    when {
                        configuring -> MomentSettings(list, busy) { old, name, mode, rest, delete ->
                            run {
                                if (choosing && editor != null) {
                                    val current = checkNotNull(draft)
                                    saved(repo.createWithEntry(name, mode, rest, editor.ref, checkNotNull(current.clip),
                                        title = current.customTitle))
                                } else {
                                    selected = repo.configure(old, name, mode, rest, delete).takeUnless { delete }
                                }
                                configuring = false
                            }
                        }
                        editor != null && draft != null && !choosing -> MomentEditor(session, editor, draft, busy) { clip ->
                            if (editor.old != null) save(editor.old.playlistId, editor, clip)
                            else choosing = true
                        }
                        selected == null -> MomentPlaylists(session, summaries, choosing, busy,
                            onNew = { configuring = true },
                            onOpen = { id ->
                                if (choosing && editor != null) save(id, editor, checkNotNull(draft?.clip))
                                else selected = id
                            })
                        list != null -> MomentList(session, list, savedId, busy, reordering,
                            onToggleOrder = { savedId = null; reordering = !reordering },
                            onSettings = { savedId = null; configuring = true },
                            onEdit = { savedId = null; edit = EditMoment(checkNotNull(it.ref), old = it.entry) },
                            onPlay = { run { repo.play(it, session.owner); close() } },
                            onMove = { row, target, after -> run { repo.move(row, target, after) } },
                            onRemove = { run { repo.remove(it) } })
                        else -> {
                            // A commit can reach this screen before Room invalidates its list.
                            val current by remember(selected) {
                                repo.dao.observe(repo.profile, checkNotNull(selected))
                            }.collectAsStateWithLifecycle(null)
                            if (current?.deleted == true) MomentNotice(R.string.moments_error, error = true)
                            else MomentNotice(R.string.moments_loading_list)
                        }
                    }
                }
            }
        }
    }
}
