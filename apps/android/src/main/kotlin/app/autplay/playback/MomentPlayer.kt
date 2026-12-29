package app.autplay.playback

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import app.autplay.AutPlayRuntime
import app.autplay.application.playback.RestoredPlaybackQueue
import app.autplay.data.local.MomentPlaylist
import app.autplay.data.settings.applicationNonSecretSettingsStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal object MomentStatus {
    val waiting = MutableStateFlow<MomentTransitions.Wait?>(null)
    class Preview(val profile: String, val ref: String, val clip: MomentClip) {
        // The clipped Media3 timeline starts at zero. Keep the cursor local to this
        // request so a late sample cannot appear on a new selection, even on repeat.
        private val cursor = MutableStateFlow<Long?>(null)
        val position = cursor.asStateFlow()

        fun sample(relativeMs: Long) {
            cursor.value = clip.startMs + relativeMs.coerceIn(0L, clip.endMs - clip.startMs)
        }
    }
    val preview = MutableStateFlow<Preview?>(null)
    val failed = MutableStateFlow<Preview?>(null)
}

/** Both players run on the service looper. Mirror the applied gain, including mute, ducking and silent QA. */
@UnstableApi
internal suspend fun Player.withMomentPreview(preview: ExoPlayer, use: suspend (ExoPlayer) -> Unit) {
    val listener = object : Player.Listener {
        override fun onVolumeChanged(volume: Float) { preview.volume = volume }
    }
    try {
        preview.volume = volume
        addListener(listener)
        use(preview)
    } finally {
        removeListener(listener)
        preview.release()
    }
}

/** The service owns both the real queue and a transient, history-free editor preview. */
@UnstableApi
internal class MomentPlayer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val player: ExoPlayer,
    private val stopAfter: () -> Boolean,
    private val authorize: (() -> Unit) -> Unit,
    private val resume: () -> Unit,
    private val cancelResume: () -> Unit,
) {
    private val database = AutPlayRuntime.database(context)
    private val audio = checkNotNull(context.getSystemService(AudioManager::class.java))
    private val transitions = MomentTransitions()
    private var queueId: String? = null
    private var list: MomentPlaylist? = null
    private var settingsJob: Job? = null
    private var timer: Job? = null
    data class Rest(val snapshot: String, val from: String, val next: String, val startedAt: Long)
    private var rest: Rest? = null

    fun shutdownRest(): Rest? = rest?.takeIf {
        it.next == player.currentMediaItem?.mediaId && !player.playWhenReady &&
            transitions.pending?.entry == it.next && queueId == it.snapshot
    }
    private val routes = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            if (removed.any { it.isSink }) cancel()
        }
    }

    init {
        audio.registerAudioDeviceCallback(routes, null)
        scope.launch {
            MomentStatus.preview.collectLatest { request ->
                if (request == null) return@collectLatest
                cancelRest()
                cancelResume()
                player.pause()
                try {
                    val source = loadMomentSource(context, request.profile, request.ref, null, 0, null)
                    val window = checkNotNull(request.clip.window(source.version, source.bounds.durationMs, source.bounds))
                    ensureActive()
                    if (MomentStatus.preview.value !== request || player.playWhenReady) {
                        MomentStatus.preview.compareAndSet(request, null)
                        return@collectLatest
                    }
                    val item = MediaItem.Builder().setUri(source.source.runtimeUri)
                        .setTag(PlaybackMeasurements(null, window)).build()
                    val preview = ExoPlayer.Builder(context).setMediaSourceFactory(PlaybackMediaSourceFactory.create(context))
                        .setAudioAttributes(AudioAttributes.DEFAULT, true).setHandleAudioBecomingNoisy(true).build()
                    player.withMomentPreview(preview) {
                        it.addListener(object : Player.Listener {
                            override fun onPlaybackStateChanged(playbackState: Int) {
                                if (playbackState == Player.STATE_ENDED) MomentStatus.preview.compareAndSet(request, null)
                            }
                            override fun onPlayerError(error: PlaybackException) {
                                MomentStatus.failed.value = request
                                MomentStatus.preview.compareAndSet(request, null)
                            }
                        })
                        it.setMediaItem(item)
                        it.prepare()
                        it.play()
                        // Sample the player on its own looper. Neither time spent resolving
                        // the source nor a buffering stall advances the displayed position.
                        while (MomentStatus.preview.value === request) {
                            if (it.isPlaying) request.sample(it.currentPosition)
                            delay(100)
                        }
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) {
                    MomentStatus.failed.value = request
                    MomentStatus.preview.compareAndSet(request, null)
                }
            }
        }
    }

    fun bind(queue: RestoredPlaybackQueue, initial: MomentPlaylist?) {
        settingsJob?.cancel()
        cancelRest()
        queueId = queue.snapshot.queueSnapshotId
        list = initial
        updatePause()
        if (initial == null) return
        settingsJob = scope.launch {
            database.momentDao().observe(initial.profile, initial.id).collect { next ->
                if (next?.mode != list?.mode || next?.restSeconds != list?.restSeconds || next?.deleted != false) cancelRest()
                list = next
                updatePause()
            }
        }
    }

    fun updatePause() {
        player.setPauseAtEndOfMediaItems(stopAfter() || list?.let { it.mode != MomentMode.CONTINUOUS.name } == true)
    }

    fun cancelRest() {
        transitions.cancel()
        rest = null
        departure = null
        timer?.cancel()
        timer = null
        MomentStatus.waiting.value = null
    }

    fun cancel() {
        cancelRest()
        MomentStatus.preview.value = null
    }

    private var departure: Pair<String, String>? = null

    fun finished(from: String, to: String?): Boolean {
        val expected = departure
        departure = null
        return expected == Pair(from, to)
    }

    fun end() {
        val current = list ?: return
        val index = player.nextMediaItemIndex
        if (index == C.INDEX_UNSET || stopAfter() || player.playWhenReady) return
        val id = player.getMediaItemAt(index).mediaId
        val snapshot = queueId ?: return
        val from = player.currentMediaItem?.mediaId ?: return
        val now = SystemClock.elapsedRealtime()
        val wait = transitions.prepare(current, id, now) ?: return
        rest = Rest(snapshot, from, id, now)
        departure = from to id
        player.seekTo(index, 0L)
        if (player.currentMediaItem?.mediaId != id || transitions.pending !== wait) {
            cancelRest()
            return
        }
        MomentStatus.waiting.value = wait
        val deadline = wait.deadline ?: return
        timer = scope.launch {
            delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            val settings = applicationNonSecretSettingsStore(context).settings.first()
            val latest = database.momentDao().playlist(current.profile, current.id)
            val snapshot = database.queueDao().activeSnapshotOnce()
            ensureActive()
            timer = null
            if (latest?.deleted != false || latest.mode != current.mode || latest.restSeconds != current.restSeconds ||
                settings.accountSignedOut || (settings.activeServerProfileId?.value ?: "legacy-unscoped") != current.profile ||
                snapshot?.sourceContextId != "moments:${current.id}" || snapshot.queueSnapshotId != queueId ||
                player.playWhenReady || player.playerError != null) {
                cancelRest()
                return@launch
            }
            // An online playback lease can finish after a pause, unplug, profile change
            // or manual Play. Consume the same ticket on the player looper at actual start.
            authorize {
                if (transitions.expire(wait, player.currentMediaItem?.mediaId, SystemClock.elapsedRealtime())) {
                    rest = null
                    MomentStatus.waiting.value = null
                    if (!player.playWhenReady && player.playerError == null) resume()
                }
            }
        }
    }

    fun close() {
        audio.unregisterAudioDeviceCallback(routes)
        settingsJob?.cancel()
        cancel()
    }
}
