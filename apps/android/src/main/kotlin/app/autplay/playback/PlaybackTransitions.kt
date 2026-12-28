package app.autplay.playback

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.upstream.DefaultAllocator
import java.util.concurrent.atomic.AtomicReference

internal object PlaybackTransitions {
    @UnstableApi
    fun loadControl(seek: VaultSeekBuffer = VaultSeekBuffer()): DefaultLoadControl = RestoreLoadControl(seek)

    /** Preload samples without changing source boundaries, encoder delay or encoder padding. */
    fun preloadDurationUs(enabled: Boolean, queueType: String? = null): Long =
        if (enabled || queueType == "WAVE" || queueType == "GUEST_WAVE") 8_000_000L else 0L
}

/**
 * Allow a manual seek to start with 300 ms of audio growing at twice real time.
 * The application thread replaces the request. Only the playback thread samples its buffer.
 */
@UnstableApi
internal class VaultSeekBuffer(private val nowMs: () -> Long = SystemClock::elapsedRealtime) {
    private class Request(val item: MediaItem, val targetMs: Long, val createdMs: Long) {
        var firstUs = 0L
        var firstMs = 0L
    }

    private val pending = AtomicReference<Request?>()

    fun clear() = pending.set(null)

    fun arm(item: MediaItem, positionMs: Long) {
        pending.set(
            if (positionMs > 0 && item.localConfiguration?.uri?.scheme == AndroidPlaybackSourceResolver.VAULT_SCHEME)
                Request(item, positionMs, nowMs()) else null,
        )
    }

    fun ready(p: LoadControl.Parameters, period: Timeline.Period, window: Timeline.Window): Boolean {
        val request = pending.get() ?: return false
        val now = nowMs()
        if (now - request.createdMs !in 0L..2_000L || p.rebuffering || p.playbackSpeed != 1f ||
            p.targetLiveOffsetUs != C.TIME_UNSET || p.lastRebufferRealtimeMs != C.TIME_UNSET || p.mediaPeriodId.isAd) {
            pending.compareAndSet(request, null)
            return false
        }
        if (!p.playWhenReady || p.bufferedDurationUs <= 0L) return false
        val index = p.timeline.getIndexOfPeriod(p.mediaPeriodId.periodUid)
        if (index == C.INDEX_UNSET) return false
        p.timeline.getPeriod(index, period)
        val item = p.timeline.getWindow(period.windowIndex, window).mediaItem
        if (window.isLive || item.mediaId != request.item.mediaId ||
            item.localConfiguration?.uri != request.item.localConfiguration?.uri ||
            kotlin.math.abs((p.playbackPositionUs + period.positionInWindowUs) / 1_000 - request.targetMs) > 50) return false

        if (request.firstUs == 0L) {
            request.firstUs = p.bufferedDurationUs
            request.firstMs = now
            return false
        }
        val growthUs = p.bufferedDurationUs - request.firstUs
        return p.bufferedDurationUs >= 300_000 && growthUs >= 100_000 &&
            growthUs >= (now - request.firstMs) * 2_000 && pending.compareAndSet(request, null)
    }
}

/** Keep a restored Vault item ready without filling the whole playback buffer before the first play. */
@UnstableApi
private class RestoreLoadControl(private val seek: VaultSeekBuffer) : DefaultLoadControl(
    DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
    // Keep the same thresholds for streaming and local playback as setBufferDurationsMs.
    15_000, 15_000, 50_000, 50_000, 1_000, 1_000, 2_000, 2_000,
    DEFAULT_TARGET_BUFFER_BYTES,
    DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS,
    DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS_FOR_LOCAL_PLAYBACK,
    DEFAULT_BACK_BUFFER_DURATION_MS,
    DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME,
) {
    private val period = Timeline.Period()
    private val window = Timeline.Window()
    private var playbackRequested = false

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean =
        super.shouldStartPlayback(parameters) || seek.ready(parameters, period, window)

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (parameters.playWhenReady) playbackRequested = true
        if (!playbackRequested && parameters.bufferedDurationUs >= 2_000_000L) {
            val timeline = parameters.timeline
            val index = timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
            if (index != C.INDEX_UNSET) {
                val item = timeline.getWindow(timeline.getPeriod(index, period).windowIndex, window).mediaItem
                if (item.localConfiguration?.uri?.scheme == AndroidPlaybackSourceResolver.VAULT_SCHEME) return false
            }
        }
        return super.shouldContinueLoading(parameters)
    }
}
