package app.autplay.playback

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class PlaybackPulse(
    val level: Float = 0f,
    val bass: Float = 0f,
    val mid: Float = 0f,
    val phase: Float = 0f,
    val bands: List<Float> = emptyList(),
)

internal object HomePlaybackRhythm {
    private val pulse = MutableStateFlow(PlaybackPulse())
    private var activeOutput: Any? = null
    val state = pulse.asStateFlow()
    // A returning screen waits for the current output head instead of replaying the previous track.
    private val frames = MutableSharedFlow<PlaybackPulse>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val liveFrames = frames.asSharedFlow()
    val isObserved: Boolean get() = frames.subscriptionCount.value > 0

    private fun emit(value: PlaybackPulse) {
        pulse.value = value
        frames.tryEmit(value)
    }

    @Synchronized fun start(output: Any) {
        if (activeOutput !== output) {
            activeOutput = output
            emit(PlaybackPulse())
        }
    }

    @Synchronized fun publish(output: Any, value: PlaybackPulse) {
        if (activeOutput === output) emit(value)
    }

    @Synchronized fun stop(output: Any) {
        if (activeOutput === output) {
            activeOutput = null
            emit(PlaybackPulse())
        }
    }
}

@UnstableApi
internal class RhythmAudioOutputProvider(private val delegate: AudioOutputProvider) : AudioOutputProvider by delegate {
    @Volatile var streamOffsetUs = 0L
    private val worker = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, ArrayBlockingQueue(24),
        { task -> Thread(task, "AutPlay spectrum").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy())

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        val output = delegate.getAudioOutput(config)
        if (config.encoding != C.ENCODING_PCM_16BIT) return output
        val meter = PcmRhythmMeter(config.sampleRate, Integer.bitCount(config.channelMask), worker)
        return object : ForwardingAudioOutput(output) {
            private var playing = false

            override fun play() {
                super.play()
                playing = true
                HomePlaybackRhythm.start(this)
            }

            override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
                val start = buffer.position()
                val finished = super.write(buffer, encodedAccessUnitCount, presentationTimeUs)
                val mediaUs = if (presentationTimeUs >= 0L) presentationTimeUs - streamOffsetUs else null
                meter.record(buffer, start, HomePlaybackRhythm.isObserved, mediaUs)
                return finished
            }

            override fun getPositionUs(): Long {
                val positionUs = super.getPositionUs()
                if (playing && HomePlaybackRhythm.isObserved) {
                    meter.atPosition(positionUs)?.let { HomePlaybackRhythm.publish(this, it) }
                }
                return positionUs
            }

            override fun pause() {
                super.pause()
                idle()
            }

            override fun stop() {
                super.stop()
                idle()
            }

            override fun flush() {
                super.flush()
                meter.reset()
                idle()
            }

            override fun release() {
                meter.reset()
                idle()
                super.release()
            }

            private fun idle() {
                playing = false
                HomePlaybackRhythm.stop(this)
            }
        }
    }
}
