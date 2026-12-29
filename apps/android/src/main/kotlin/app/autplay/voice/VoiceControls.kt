package app.autplay.voice

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.withResumed
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.util.UnstableApi
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import app.autplay.ui.AutPlayDialog
import app.autplay.R
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.voice.*
import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.data.settings.PlayerControls
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.playback.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

internal data class VoiceChoice(val title: String, val options: List<String>, val reply: CompletableDeferred<Int>)

internal class VoiceSession(
    var target: VoiceTarget,
    var settings: PlayerControls,
    preparing: String,
    val series: VoiceSeries? = if (settings.seriesEnabled) VoiceSeries() else null,
    val previous: String? = null,
    needsPermission: Boolean = false,
) {
    val id = UUID.randomUUID().toString()
    var job: Job? = null
    var stage by mutableStateOf(preparing)
    var transcript by mutableStateOf<String?>(null)
    var choice by mutableStateOf<VoiceChoice?>(null)
    var awaitingPermission by mutableStateOf(needsPermission)
        private set
    var capturing by mutableStateOf(false)
    @Volatile var finishRequested = false
    var done by mutableStateOf(false)
    @Volatile var cancelled = false
    @Volatile var route = 0

    fun remaining() = series?.remaining(SystemClock.elapsedRealtime()) ?: VOICE_SERIES_MS

    fun takePermissionResult(current: VoiceSession?): Boolean {
        if (this !== current || !awaitingPermission || cancelled) return false
        awaitingPermission = false
        return true
    }

    fun activeInPlayer(
        allowed: Boolean,
        resumed: Boolean,
        owner: ClientEventBinding?,
        controls: PlayerControls?,
        now: Long,
    ): Boolean = !cancelled && !done && !awaitingPermission && job?.isActive != false &&
        allowed && resumed && owner == target.owner && controls?.voiceEnabled == true &&
        (series == null || controls.seriesEnabled && series.remaining(now) > 0L)

    suspend fun ask(title: String, options: List<String>): Int? {
        val reply = CompletableDeferred<Int>()
        choice = VoiceChoice(title, options, reply)
        return try {
            withTimeoutOrNull(remaining()) { reply.await() }?.takeIf { remaining() > 0L }
        } finally { choice = null }
    }

    fun cancel() {
        cancelled = true
        awaitingPermission = false
        capturing = false
        series?.close()
        job?.cancel()
        choice = null
        transcript = null
        PlayerGain.end(id)
    }
}

private val releaseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

@UnstableApi
@Composable
internal fun VoiceControls(
    owner: ServicePlaybackSessionOwner,
    binding: ClientEventBinding?,
    queue: ActiveQueueContext,
    wave: PersonalWaveQueue,
    feed: app.autplay.application.recommendation.HomeFeed?,
    hiddenEntries: (String) -> Set<String>,
    allowed: Boolean,
) {
    val context = LocalContext.current
    val currentContext by rememberUpdatedState(context)
    val currentResources by rememberUpdatedState(LocalResources.current)
    val store = remember(context) { applicationNonSecretSettingsStore(context) }
    val controls by remember(store) {
        store.playerControls.map<PlayerControls, PlayerControls?> { it }.catch { emit(null) }
    }.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val audio = remember(context) { context.getSystemService(AudioManager::class.java) }
    val access = remember(context) { VoiceDeviceAccess(context) }
    val currentAllowed by rememberUpdatedState(allowed)
    val currentOwner by rememberUpdatedState(binding)
    val currentQueue by rememberUpdatedState(queue)
    val currentFeed by rememberUpdatedState(feed)
    val currentHiddenEntries by rememberUpdatedState(hiddenEntries)
    val currentSettings by rememberUpdatedState(controls)
    var session by remember { mutableStateOf<VoiceSession?>(null) }
    var settingsOpen by remember { mutableStateOf(false) }
    var messageRes by remember { mutableStateOf<Int?>(null) }
    var release by remember { mutableStateOf<Job?>(null) }

    fun idle() {
        release?.cancel()
        release = scope.launch { delay(60000); OfflineSpeech.release() }
    }
    fun close() {
        session?.cancel()
        session = null
        idle()
    }
    fun unload() {
        close()
        release?.cancel()
        releaseScope.launch { OfflineSpeech.release() }
    }
    fun active(s: VoiceSession) = session === s && s.activeInPlayer(
        currentAllowed, lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
        currentOwner, currentSettings, SystemClock.elapsedRealtime(),
    ) && access.allowed()

    suspend fun authorize(s: VoiceSession, requireTarget: Boolean) {
        store.checkedVoiceControls(s.target.owner, s.series != null)
        check(active(s) && (!requireTarget || s.target.matches(PlaybackRuntimeState.state.value)))
    }

    DisposableEffect(lifecycle, binding, allowed, controls?.voiceEnabled, controls?.seriesEnabled) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && session?.awaitingPermission != true) close()
            if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) {
                settingsOpen = false
                unload()
            }
        }
        val memory = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onLowMemory() = unload()
            override fun onTrimMemory(level: Int) { if (level >= 10) unload() }
        }
        fun routeChanged() {
            session?.let { s ->
                s.route++
                if (s.series != null) close()
            }
        }
        val routes = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
                if (added.any { it.isSink || it.isSource }) routeChanged()
            }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
                if (removed.any { it.isSink || it.isSource }) routeChanged()
            }
        }
        lifecycle.addObserver(observer)
        context.registerComponentCallbacks(memory)
        audio.registerAudioDeviceCallback(routes, null)
        onDispose {
            lifecycle.removeObserver(observer)
            context.unregisterComponentCallbacks(memory)
            audio.unregisterAudioDeviceCallback(routes)
            unload()
        }
    }

    fun runSession(s: VoiceSession): Unit {
        if (session !== s || s.cancelled || s.awaitingPermission || s.job != null) return
        release?.cancel()
        s.job = scope.launch {
            lifecycle.withResumed { }
            val series = s.series
            var continueSeries = false
            val monitor = launch monitorLoop@{
                while (isActive) {
                    delay(100)
                    if (s.remaining() == 0L && session === s) {
                        s.cancel()
                        s.stage = currentResources.getString(R.string.voice_expired)
                        s.done = true
                        idle()
                        return@monitorLoop
                    }
                    if (session !== s) return@monitorLoop
                    if (!active(s)) { close(); return@monitorLoop }
                }
            }
            try {
                authorize(s, requireTarget = series == null)
                if (series != null) {
                    val woke = OfflineSpeech.awaitWake(context, series, authorize = { authorize(s, requireTarget = false) }) {
                        check(active(s))
                        s.stage = currentResources.getString(R.string.voice_waiting)
                    }
                    if (!woke) {
                        s.stage = currentResources.getString(R.string.voice_expired)
                        return@launch
                    }
                    check(active(s))
                    s.stage = currentResources.getString(R.string.voice_start)
                    s.settings = store.checkedVoiceControls(s.target.owner, series = true)
                    check(active(s))
                    val state = PlaybackRuntimeState.state.value
                    s.target = VoiceTarget(s.target.owner, currentQueue, state.localUserTrackRefId,
                        PlaybackRuntimeState.selection.get())
                }
                val text = OfflineSpeech.recognize(context, series, authorize = {
                    authorize(s, requireTarget = true)
                }, beforeCapture = {
                    check(active(s) && s.target.matches(PlaybackRuntimeState.state.value))
                    PlayerGain.begin(s.id)
                    check(active(s) && series?.open(SystemClock.elapsedRealtime()) != false)
                }, listening = {
                    check(active(s))
                    s.capturing = true
                    s.stage = currentResources.getString(R.string.voice_speak)
                }, processing = {
                    s.capturing = false
                    s.stage = currentResources.getString(R.string.voice_recognizing)
                }, finish = { s.finishRequested })
                ensureActive()
                if (series?.open(SystemClock.elapsedRealtime()) == false) {
                    s.stage = currentResources.getString(R.string.voice_expired)
                    return@launch
                }
                authorize(s, requireTarget = true)
                s.transcript = text
                val command = text?.let(VoiceParser::parse)
                if (command !is VoiceIntent.Volume) PlayerGain.end(s.id)
                check(active(s) && s.target.matches(PlaybackRuntimeState.state.value))
                s.stage = currentResources.getString(R.string.voice_checking)
                s.stage = when (command) {
                    null -> currentResources.getString(if (text.isNullOrBlank()) R.string.voice_speech_unclear else R.string.voice_uncertain)
                    is VoiceIntent.Volume -> {
                        val before = store.playerControls.first()
                        check(before == s.settings)
                        val target = before.volume.target(command)
                        val route = s.route
                        val maximum = before.volume.needsConfirmation(target)
                        if (maximum) {
                            PlayerGain.end(s.id)
                            val confirmation = MaximumConfirmation(s.id, before.revision, route, SystemClock.elapsedRealtime())
                            val choice = withTimeoutOrNull(10000) {
                                s.ask(currentResources.getString(R.string.voice_maximum, before.volume.percent), listOf(currentResources.getString(R.string.voice_confirm_maximum)))
                            }
                            if (choice != 0 || !confirmation.accept(s.id, store.playerControls.first().revision,
                                    s.route, SystemClock.elapsedRealtime())) {
                                s.stage = currentResources.getString(R.string.voice_no_change)
                                return@launch
                            }
                        }
                        if (target != before.volume) {
                            BindingAuthorityWriteGate.serialized {
                                authorize(s, requireTarget = true)
                                store.editPlayerControls {
                                    check(it == before && active(s) && s.target.matches(PlaybackRuntimeState.state.value) &&
                                        (!maximum || route == s.route))
                                    it.copy(volume = target)
                                }
                            }
                            if (!maximum) check(PlayerGain.awaitVolume(s.id, target))
                        }
                        currentResources.getString(if (target.muted) R.string.voice_percent_muted else R.string.voice_percent, target.percent)
                    }
                    else -> VoiceActions(currentContext, owner, wave, currentFeed, currentHiddenEntries).execute(
                        s.target, command, { active(s) }, s::ask,
                    )
                }
                continueSeries = series != null && command != null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutOfMemoryError) {
                releaseScope.launch { OfflineSpeech.release() }
                s.stage = currentResources.getString(R.string.voice_memory)
            } catch (_: LinkageError) {
                s.stage = currentResources.getString(R.string.voice_unavailable)
            } catch (_: Exception) {
                s.stage = currentResources.getString(R.string.voice_failed)
            } finally {
                monitor.cancel()
                PlayerGain.end(s.id)
                s.capturing = false
                if (continueSeries && series != null && active(s) && series.open(SystemClock.elapsedRealtime())) {
                    // New ID, confirmation, target and capture for every turn. No transcript is carried over.
                    s.transcript = null
                    val next = VoiceSession(s.target, s.settings, currentResources.getString(R.string.voice_start), series, s.stage)
                    session = next
                    runSession(next)
                } else {
                    series?.close()
                    s.done = true
                    if (!s.cancelled) idle()
                }
            }
        }
    }
    IconButton(onClick = {
        if (session != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@IconButton
        val initial = controls ?: return@IconButton
        if (!initial.voiceEnabled) { settingsOpen = true; return@IconButton }
        val state = PlaybackRuntimeState.state.value
        val target = VoiceTarget(binding, queue, state.localUserTrackRefId, PlaybackRuntimeState.selection.get())
        if (!allowed || !target.matches(state)) {
            messageRes = R.string.voice_room
            return@IconButton
        }
        val s = VoiceSession(target, initial, currentResources.getString(R.string.voice_start),
            needsPermission = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
        session = s
        if (!s.awaitingPermission) runSession(s)
    }, enabled = controls != null && session == null,
        modifier = Modifier.size(48.dp).testTag("voice-microphone")) {
        Icon(painterResource(R.drawable.ic_voice_mic), stringResource(R.string.voice_mic))
    }
    if (settingsOpen) {
        AutPlayDialog(onDismissRequest = { settingsOpen = false }, title = { Text(stringResource(R.string.voice_mic)) },
            text = { VoiceSettings(voiceOnly = true) },
            confirmButton = { TextButton(onClick = { settingsOpen = false }) { Text(stringResource(R.string.voice_done)) } })
    }
    session?.let { s ->
        // Each OS callback belongs to one tap. Leaving the player discards its launcher too.
        if (s.awaitingPermission) key(s.id) {
            val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                if (s.takePermissionResult(session)) {
                    if (granted) runSession(s) else {
                        close()
                        messageRes = R.string.voice_denied
                    }
                }
            }
            LaunchedEffect(s) {
                if (session !== s || s.cancelled) return@LaunchedEffect
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    close()
                    return@LaunchedEffect
                }
                try {
                    permission.launch(Manifest.permission.RECORD_AUDIO)
                } catch (_: RuntimeException) {
                    close()
                    messageRes = R.string.voice_failed
                }
            }
        }
        AutPlayDialog(secure = true, onDismissRequest = { close() }, title = { Text(stringResource(R.string.voice_mic)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    s.previous?.takeIf { !s.capturing && !s.done && s.choice == null && s.transcript == null }?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium)
                    }
                    s.transcript?.let { Text(stringResource(R.string.voice_spoken, it), style = MaterialTheme.typography.bodyMedium) }
                    val choice = s.choice
                    Text(choice?.title ?: s.stage, Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite })
                    if (s.capturing) {
                        TextButton(onClick = { s.finishRequested = true }, modifier = Modifier.testTag("voice-finish")) {
                            Text(stringResource(R.string.voice_finish))
                        }
                    }
                    choice?.options?.forEachIndexed { index, label ->
                        TextButton(onClick = { choice.reply.complete(index) }) { Text(label) }
                    }
                }
            }, confirmButton = {
                TextButton(onClick = { close() }, modifier = Modifier.testTag("voice-close")) {
                    Text(stringResource(when {
                        s.done -> R.string.voice_done
                        s.series != null -> R.string.voice_end
                        else -> R.string.voice_cancel
                    }))
                }
            })
    }
    messageRes?.let { resId ->
        AutPlayDialog(onDismissRequest = { messageRes = null }, text = { Text(stringResource(resId)) },
            confirmButton = { TextButton(onClick = { messageRes = null }) { Text(stringResource(R.string.voice_close)) } })
    }
}
