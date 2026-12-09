package app.autplay.playback

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.sqrt

internal data class PlaybackPulse(val level: Float = 0f, val attack: Float = 0f, val phase: Float = 0f)

internal object HomePlaybackRhythm {
    private val pulse = MutableStateFlow(PlaybackPulse())
    private var activeOutput: Any? = null
    val state = pulse.asStateFlow()
    val isObserved: Boolean get() = pulse.subscriptionCount.value > 0

    @Synchronized fun start(output: Any) {
        if (activeOutput !== output) {
            activeOutput = output
            pulse.value = PlaybackPulse()
        }
    }

    @Synchronized fun publish(output: Any, value: PlaybackPulse) {
        if (activeOutput === output) pulse.value = value
    }

    @Synchronized fun stop(output: Any) {
        if (activeOutput === output) {
            activeOutput = null
            pulse.value = PlaybackPulse()
        }
    }
}

@UnstableApi
internal class RhythmAudioOutputProvider(private val delegate: AudioOutputProvider) : AudioOutputProvider by delegate {
    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        val output = delegate.getAudioOutput(config)
        if (config.encoding != C.ENCODING_PCM_16BIT) return output
        val meter = PcmRhythmMeter(config.sampleRate, Integer.bitCount(config.channelMask))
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
                meter.record(buffer, start, HomePlaybackRhythm.isObserved)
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

/** Holds short PCM summaries until their frames reach the output head. */
internal class PcmRhythmMeter(sampleRate: Int, channels: Int) {
    private val windowFrames = (sampleRate / 50).coerceAtLeast(1)
    private val frameBytes = 2 * channels.coerceAtLeast(1)
    private val windowBytes = windowFrames * frameBytes
    private val rate = sampleRate
    private val positions = LongArray(256) { -1 }
    private val pulses = Array(positions.size) { PlaybackPulse() }
    private var written = 0L
    private var lastRead = -1L
    private var peak = 0f
    private var level = 0f
    private var attack = 0f
    private var phase = 0f
    private var energy = 0.0
    private var samples = 0
    private var observed = false

    fun record(buffer: ByteBuffer, start: Int, measure: Boolean) {
        val end = buffer.position()
        if (!measure) {
            if (observed) clear()
            observed = false
            written += end - start
            return
        }
        if (end == start) return
        observed = true
        val pcm = buffer.duplicate().order(ByteOrder.nativeOrder())
        var cursor = start
        while (cursor < end) {
            val window = written / windowBytes
            val offset = (written % windowBytes).toInt()
            val length = minOf(end - cursor, windowBytes - offset)
            // Measure every fourth whole frame, with all channels contributing independently.
            val stride = 4 * frameBytes
            var frame = cursor + (stride - offset % stride) % stride
            while (frame + frameBytes <= cursor + length) {
                for (channel in 0 until frameBytes step 2) {
                    val sample = pcm.getShort(frame + channel) / 32768.0
                    energy += sample * sample
                    samples++
                }
                frame += stride
            }
            cursor += length
            written += length
            if (written % windowBytes == 0L) finishWindow(window)
        }
    }

    fun atPosition(positionUs: Long): PlaybackPulse? {
        if (positionUs < 0) return null
        val headWindow = (positionUs * rate / 1_000_000) / windowFrames
        val latestWindow = written / windowBytes - 1
        val window = minOf(headWindow, latestWindow)
        if (window < 0 || lastRead == window) return null
        lastRead = window
        val slot = (window % positions.size).toInt()
        return if (positions[slot] == window) pulses[slot] else PlaybackPulse()
    }

    fun reset() {
        written = 0
        observed = false
        clear()
    }

    private fun finishWindow(window: Long) {
        if (samples > 0) {
            val rms = sqrt(energy / samples).toFloat()
            peak = maxOf(.035f, rms, peak * .993f)
            val target = (rms / peak).coerceAtMost(1f)
            attack = maxOf(attack * .81f, (target - level).coerceAtLeast(0f))
            level += (target - level) * if (target > level) .58f else .20f
            // Phase only advances when the music contributes energy.
            phase = (phase + level * .057f + attack * .034f) % (2f * Math.PI.toFloat())
            val slot = (window % positions.size).toInt()
            positions[slot] = window
            pulses[slot] = PlaybackPulse(level, attack, phase)
        }
        energy = 0.0
        samples = 0
    }

    private fun clear() {
        positions.fill(-1)
        lastRead = -1
        peak = 0f
        level = 0f
        attack = 0f
        phase = 0f
        energy = 0.0
        samples = 0
    }
}
