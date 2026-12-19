package app.autplay.playback

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/** Match decoded PCM windows to the output head, even when the sink buffers ahead. */
internal class PcmRhythmMeter(
    private val sampleRate: Int,
    channels: Int,
    private val executor: Executor = Executor { it.run() },
) {
    private val frames = (sampleRate / 10).coerceAtLeast(1)
    private val channelCount = channels.coerceAtLeast(1)
    private val windowBytes = frames * channelCount * 2
    private val buffers = ArrayBlockingQueue<ByteArray>(4)
    // The production executor has a single worker. Its FFT scratch space is never used by the sink.
    private val analyzer by lazy { PcmSpectrum(sampleRate, frames, channelCount) }
    private val positions = LongArray(128) { -1 }
    private val windows = Array(positions.size) { PlaybackPulse() }
    private var written = 0L
    private var originUs = 0L
    private var lastTimestampUs: Long? = null
    private var collecting: ByteArray? = null
    @Volatile private var generation = 0L
    private var observed = false
    private var lastRead = -1L
    private var phase = 0f

    @Synchronized fun record(buffer: ByteBuffer, start: Int, measure: Boolean, mediaTimeUs: Long? = null) {
        val count = buffer.position() - start
        // A retried write carries the same timestamp as the first part of the buffer.
        if (count > 0 && mediaTimeUs != null && mediaTimeUs != lastTimestampUs) {
            originUs = mediaTimeUs - written / (2 * channelCount) * 1_000_000L / sampleRate
            lastTimestampUs = mediaTimeUs
        }
        if (!measure) {
            if (observed) invalidate()
            written += count
            observed = false
            return
        }
        observed = true
        if (count == 0) return
        val pcm = buffer.duplicate().apply { limit(start + count); position(start) }
        while (pcm.hasRemaining()) {
            val offset = (written % windowBytes).toInt()
            if (offset == 0) collecting = buffers.poll() ?: ByteArray(windowBytes)
            val length = minOf(windowBytes - offset, pcm.remaining())
            val bytes = collecting
            if (bytes == null) pcm.position(pcm.position() + length)
            else pcm.get(bytes, offset, length)
            written += length
            if (bytes != null && offset + length == windowBytes) {
                collecting = null
                val window = written / windowBytes - 1
                val mediaSeconds = (originUs / 1e6 + window * frames.toDouble() / sampleRate).coerceAtLeast(0.0)
                val windowPhase = ((mediaSeconds * .22) % (2 * PI)).toFloat()
                val epoch = generation
                executor.execute {
                    if (generation == epoch) {
                        val bands = analyzer.measure(bytes)
                        synchronized(this) {
                            if (generation == epoch) {
                                val slot = (window % positions.size).toInt()
                                windows[slot] = bands.copy(phase = windowPhase)
                                positions[slot] = window
                            }
                        }
                    }
                    buffers.offer(bytes)
                }
            }
        }
    }

    @Synchronized fun atPosition(positionUs: Long): PlaybackPulse? {
        if (positionUs < 0 || !observed) return null
        var window = minOf(positionUs * sampleRate / 1_000_000 / frames, written / windowBytes - 1)
        if (window < 0 || window == lastRead) return null
        if (positions[(window % positions.size).toInt()] != window) {
            // A freshly submitted window can still be on the worker when the output head reaches it.
            window--
            if (window <= lastRead) return null
        }
        val slot = (window % positions.size).toInt()
        if (positions[slot] != window) return null
        val bands = windows[slot]
        // Phase belongs to the audible window, so reopening Home never restarts its motion at zero.
        if (bands.level > .001f) phase = bands.phase
        lastRead = window
        return bands.copy(phase = phase)
    }

    @Synchronized fun reset() {
        written = 0
        originUs = 0L
        lastTimestampUs = null
        observed = false
        invalidate()
    }

    private fun invalidate() {
        generation++
        collecting = null
        positions.fill(-1)
        lastRead = -1
        phase = 0f
    }
}

/** Hann-windowed radix-2 FFT. Pick the strongest channel so stereo phase cancellation cannot hide a beat. */
private class PcmSpectrum(private val rate: Int, private val frames: Int, private val channels: Int) {
    private val size = Integer.highestOneBit((frames - 1).coerceAtLeast(1)) * 2
    private val window = DoubleArray(frames) { .5 - .5 * cos(2 * PI * it / frames) }
    private val normalization = 2.0 / (size * window.sumOf { it * it }).coerceAtLeast(1.0)
    private val bits = Integer.numberOfTrailingZeros(size)
    private val reversed = IntArray(size) { Integer.reverse(it) ushr (32 - bits) }
    private val cosine = DoubleArray(size / 2) { cos(-2 * PI * it / size) }
    private val sine = DoubleArray(size / 2) { sin(-2 * PI * it / size) }
    private val real = DoubleArray(size)
    private val imaginary = DoubleArray(size)
    private val energy = DoubleArray(channels)

    private val edges = intArrayOf(32, 80, 160, 400, 1000, 2500, 6300, 16000)
    private val powers = DoubleArray(edges.size - 1)

    fun measure(bytes: ByteArray): PlaybackPulse {
        val samples = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asShortBuffer()
        energy.fill(0.0)
        for (frame in 0 until frames) for (channel in 0 until channels) {
            val value = samples[frame * channels + channel] / 32768.0
            energy[channel] += value * value
        }
        val channel = energy.indices.maxBy { energy[it] }
        if (energy[channel] < 1e-8) return PlaybackPulse()
        real.fill(0.0)
        imaginary.fill(0.0)
        for (i in 0 until frames) real[reversed[i]] = samples[i * channels + channel] / 32768.0 * window[i]
        var width = 2
        while (width <= size) {
            val half = width / 2
            for (base in 0 until size step width) for (j in 0 until half) {
                val a = base + j
                val b = a + half
                val k = j * (size / width)
                val re = real[b] * cosine[k] - imaginary[b] * sine[k]
                val im = real[b] * sine[k] + imaginary[b] * cosine[k]
                real[b] = real[a] - re
                imaginary[b] = imaginary[a] - im
                real[a] += re
                imaginary[a] += im
            }
            width *= 2
        }
        powers.fill(0.0)
        var band = 0
        var bass = 0.0
        var mid = 0.0
        for (i in 1 until size / 2) {
            val hz = i.toDouble() * rate / size
            if (hz >= edges.last()) break
            while (hz >= edges[band + 1]) band++
            val power = real[i] * real[i] + imaginary[i] * imaginary[i]
            if (hz >= edges.first()) powers[band] += power
            if (hz >= 250 && hz < 4000) mid += power else if (hz >= 35 && hz < 250) bass += power
        }
        fun compress(power: Double) = (1 - exp(-4.0 * sqrt(power))).toFloat()
        return PlaybackPulse(compress(energy[channel] / frames), compress(bass * normalization),
            compress(mid * normalization), bands = powers.map { compress(it * normalization) })
    }
}
