package app.autplay.voice

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.Context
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.util.UnstableApi
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import app.autplay.ui.AutPlayDialog
import app.autplay.R
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.voice.*
import app.autplay.data.settings.PlayerControls
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.playback.*
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first

private data class Choice(val title: String, val options: List<String>, val reply: CompletableDeferred<Int>)

private class Session(val target: VoiceTarget, val settings: PlayerControls, preparing: String) {
    val id = UUID.randomUUID().toString()
    var job: Job? = null
    var stage by mutableStateOf(preparing)
    var transcript by mutableStateOf<String?>(null)
    var choice by mutableStateOf<Choice?>(null)
    var done by mutableStateOf(false)
    @Volatile var cancelled = false
    @Volatile var route = 0

    suspend fun ask(title: String, options: List<String>): Int? {
        val reply = CompletableDeferred<Int>()
        choice = Choice(title, options, reply)
        return try { withTimeoutOrNull(30000) { reply.await() } } finally { choice = null }
    }

    fun cancel() {
        cancelled = true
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
    val store = remember(context) { applicationNonSecretSettingsStore(context) }
    val controls by remember(store) { store.playerControls.catch { } }.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val audio = remember(context) { context.getSystemService(AudioManager::class.java) }
    val currentAllowed by rememberUpdatedState(allowed)
    val currentOwner by rememberUpdatedState(binding)
    val currentSettings by rememberUpdatedState(controls)
    var session by remember { mutableStateOf<Session?>(null) }
    var awaitingPermission by remember { mutableStateOf<Session?>(null) }
    var settingsOpen by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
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
    fun active(s: Session) = !s.cancelled && session === s && currentAllowed &&
        currentOwner == s.target.owner && currentSettings?.voiceEnabled == true &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && audio.mode == AudioManager.MODE_NORMAL &&
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    DisposableEffect(lifecycle, binding, allowed, controls?.voiceEnabled) {
        val observer = LifecycleEventObserver { _, event ->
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
        val routes = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
                if (added.any { it.isSink }) session?.let { it.route++ }
            }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
                if (removed.any { it.isSink }) session?.let { it.route++ }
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

    fun runSession(s: Session) {
        if (session !== s || s.job != null) return
        release?.cancel()
        s.job = scope.launch {
            val monitor = launch monitorLoop@{
                while (isActive) {
                    delay(100)
                    if (!active(s)) { close(); return@monitorLoop }
                }
            }
            try {
                check(active(s))
                val text = OfflineSpeech.recognize(context, {
                    check(active(s) && s.target.matches(PlaybackRuntimeState.state.value))
                    PlayerGain.begin(s.id)
                    check(active(s))
                }, { s.stage = context.getString(R.string.voice_speak) }, { s.stage = context.getString(R.string.voice_recognizing) })
                ensureActive()
                s.transcript = text
                val command = text?.let(VoiceParser::parse)
                if (command !is VoiceIntent.Volume) PlayerGain.end(s.id)
                check(active(s) && s.target.matches(PlaybackRuntimeState.state.value))
                s.stage = context.getString(R.string.voice_checking)
                s.stage = when (command) {
                    null -> context.getString(if (text.isNullOrBlank()) R.string.voice_speech_unclear else R.string.voice_uncertain)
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
                                s.ask(context.getString(R.string.voice_maximum, before.volume.percent), listOf(context.getString(R.string.voice_confirm_maximum)))
                            }
                            if (choice != 0 || !confirmation.accept(s.id, store.playerControls.first().revision,
                                    s.route, SystemClock.elapsedRealtime())) {
                                s.stage = context.getString(R.string.voice_no_change)
                                return@launch
                            }
                        }
                        if (target != before.volume) {
                            check(active(s) && s.target.matches(PlaybackRuntimeState.state.value))
                            store.editPlayerControls {
                                check(it == before && !s.cancelled && (!maximum || route == s.route))
                                it.copy(volume = target)
                            }
                            if (!maximum) check(PlayerGain.awaitVolume(s.id, target))
                        }
                        context.getString(if (target.muted) R.string.voice_percent_muted else R.string.voice_percent, target.percent)
                    }
                    else -> VoiceActions(context, owner, wave, feed, hiddenEntries).execute(
                        s.target, command, { active(s) }, s::ask,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutOfMemoryError) {
                releaseScope.launch { OfflineSpeech.release() }
                s.stage = context.getString(R.string.voice_memory)
            } catch (_: LinkageError) {
                s.stage = context.getString(R.string.voice_unavailable)
            } catch (_: Exception) {
                s.stage = context.getString(R.string.voice_failed)
            } finally {
                monitor.cancel()
                PlayerGain.end(s.id)
                s.done = true
                if (!s.cancelled) idle()
            }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val s = awaitingPermission
        awaitingPermission = null
        if (s != null && s === session) {
            if (granted) runSession(s) else {
                close()
                message = context.getString(R.string.voice_denied)
            }
        }
    }
    IconButton(onClick = {
        val initial = controls ?: return@IconButton
        if (!initial.voiceEnabled) { settingsOpen = true; return@IconButton }
        val state = PlaybackRuntimeState.state.value
        val target = VoiceTarget(binding, queue, state.localUserTrackRefId, PlaybackRuntimeState.selection.get())
        if (!allowed || !target.matches(state)) {
            message = context.getString(R.string.voice_room)
            return@IconButton
        }
        val s = Session(target, initial, context.getString(R.string.voice_start))
        session = s
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            awaitingPermission = s
            permission.launch(Manifest.permission.RECORD_AUDIO)
        } else runSession(s)
    }, enabled = controls != null && session == null && awaitingPermission == null,
        modifier = Modifier.size(48.dp).testTag("voice-microphone")) {
        Icon(painterResource(R.drawable.ic_voice_mic), context.getString(R.string.voice_mic))
    }
    IconButton(onClick = { settingsOpen = true }, modifier = Modifier.size(48.dp).testTag("voice-volume")) {
        Icon(painterResource(R.drawable.ic_voice_volume), context.getString(R.string.voice_volume_action))
    }
    if (settingsOpen) {
        fun update(transform: (PlayerControls) -> PlayerControls) {
            close()
            scope.launch {
                try { store.editPlayerControls(transform) }
                catch (_: java.io.IOException) { message = context.getString(R.string.voice_save_error) }
            }
        }
        AutPlayDialog(onDismissRequest = { settingsOpen = false }, title = { Text(context.getString(R.string.voice_settings)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val current = controls
                    if (current == null) Text(context.getString(R.string.voice_settings_error)) else {
                        val volume = current.volume
                        var percent by remember(volume) { mutableFloatStateOf(volume.percent.toFloat()) }
                        val levelLabel = context.getString(R.string.voice_level)
                        Text(context.getString(R.string.voice_setting_value, levelLabel, percent.roundToInt()))
                        Slider(percent, { percent = it }, valueRange = 0f..100f,
                            modifier = Modifier.semantics { contentDescription = levelLabel },
                            onValueChangeFinished = { update { it.copy(volume = it.volume.copy(percent = percent.roundToInt())) } })
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(context.getString(R.string.voice_mute), Modifier.weight(1f))
                            Switch(volume.muted, { mute -> update { it.copy(volume = it.volume.copy(muted = mute)) } },
                                modifier = Modifier.semantics { contentDescription = context.getString(R.string.voice_mute) })
                        }
                        var step by remember(volume) { mutableFloatStateOf(volume.step.toFloat()) }
                        val stepLabel = context.getString(R.string.voice_step)
                        Text(context.getString(R.string.voice_setting_value, stepLabel, step.roundToInt()))
                        Slider(step, { step = it }, valueRange = 1f..20f, steps = 18,
                            modifier = Modifier.semantics { contentDescription = stepLabel },
                            onValueChangeFinished = { update { it.copy(volume = it.volume.copy(step = step.roundToInt())) } })
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(context.getString(R.string.voice_mic), Modifier.weight(1f))
                            Switch(current.voiceEnabled, { on -> update { it.copy(voiceEnabled = on) } },
                                modifier = Modifier.testTag("voice-enabled").semantics {
                                    contentDescription = context.getString(R.string.voice_mic)
                                })
                        }
                        Text(context.getString(R.string.voice_hint),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }, confirmButton = { TextButton(onClick = { settingsOpen = false }) { Text(context.getString(R.string.voice_done)) } })
    }
    session?.let { s ->
        AutPlayDialog(secure = true, onDismissRequest = { close() }, title = { Text(context.getString(R.string.voice_mic)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    s.transcript?.let { Text(context.getString(R.string.voice_spoken, it), style = MaterialTheme.typography.bodyMedium) }
                    val choice = s.choice
                    Text(choice?.title ?: s.stage, Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite })
                    if (!s.done) {
                        TextButton(onClick = {
                            close()
                            settingsOpen = true
                        }) { Text(context.getString(R.string.voice_manual)) }
                    }
                    choice?.options?.forEachIndexed { index, label ->
                        TextButton(onClick = { choice.reply.complete(index) }) { Text(label) }
                    }
                }
            }, confirmButton = { TextButton(onClick = { close() }) { Text(if (s.done) context.getString(R.string.voice_done) else context.getString(R.string.voice_cancel)) } })
    }
    message?.let {
        AutPlayDialog(onDismissRequest = { message = null }, text = { Text(it) },
            confirmButton = { TextButton(onClick = { message = null }) { Text(context.getString(R.string.voice_close)) } })
    }
}
