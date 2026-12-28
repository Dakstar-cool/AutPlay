package app.autplay.playback

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.json.JSONArray
import org.json.JSONObject

/** Opt-in acoustic check for the disposable APK. No PCM leaves the reader thread. */
internal class MomentToneProbe : Closeable {
    private val first = Series()
    private val second = Series()
    private var count = 0
    private var zeroBlocks = 0
    private var startMs = 0L
    private var stopMs = 0L
    private var error = 0
    private var reader: Thread? = null
    @Volatile private var closed = false

    val blocks: Int get() = synchronized(this) { count }
    val a: Int get() = synchronized(this) { first.hits }
    val b: Int get() = synchronized(this) { second.hits }

    @Synchronized
    fun start() {
        check(!closed && reader == null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.autplay.qa.moments119")
        check(InstrumentationRegistry.getArguments().getString("momentPhysical") == "true")
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val mic = checkNotNull(context.getSystemService(AudioManager::class.java))
            .getDevices(AudioManager.GET_DEVICES_INPUTS).first { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val channel = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(RATE, channel, format)
        check(minimum > 0)
        val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, channel, format,
            maxOf(minimum * 4, RATE))
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED && record.setPreferredDevice(mic))
            startMs = SystemClock.elapsedRealtime()
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val thread = Thread({ read(record) }, "F01-tone-probe")
            reader = thread
            thread.start()
        } catch (failure: Throwable) {
            closed = true
            release(record)
            throw failure
        }
    }

    private fun read(record: AudioRecord) {
        val samples = ShortArray(SAMPLES)
        val tones = listOf(Tone(900), Tone(1400), Tone(1100), Tone(1700))
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var filled = 0
            val deadline = startMs + 35_000
            while (!closed && count < 3500 && SystemClock.elapsedRealtime() < deadline) {
                val n = record.read(samples, filled, SAMPLES - filled, AudioRecord.READ_NON_BLOCKING)
                if (n < 0) {
                    synchronized(this) { error = 1 }
                    break
                }
                if (n == 0) {
                    Thread.sleep(2)
                    continue
                }
                filled += n
                if (filled != SAMPLES) continue
                val time = SystemClock.elapsedRealtime()
                if (closed || time >= deadline) break
                if (record.routedDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                    synchronized(this) { error = 2 }
                    break
                }
                val zero = samples.all { it == 0.toShort() }
                for (tone in tones) tone.accept(samples, count)
                samples.fill(0)
                filled = 0
                val matchA = tones[0].stable && tones[1].stable
                val matchB = tones[2].stable && tones[3].stable
                synchronized(this) {
                    first.accept(matchA && !matchB, time)
                    second.accept(matchB && !matchA, time)
                    if (zero) zeroBlocks++
                    count++
                }
            }
        } catch (_: Exception) {
            synchronized(this) { error = 3 }
        } finally {
            samples.fill(0)
            for (tone in tones) tone.clear()
            release(record)
        }
    }

    private fun release(record: AudioRecord) {
        try {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
        } finally {
            record.release()
            synchronized(this) { stopMs = SystemClock.elapsedRealtime() }
        }
    }

    override fun close() {
        val thread = synchronized(this) {
            closed = true
            reader
        }
        thread?.join()
    }

    // Runs contain [first block read time, last block read time, count], in elapsedRealtime ms.
    @Synchronized
    fun snapshot(): String = JSONObject()
        .put("startMs", startMs).put("stopMs", stopMs).put("error", error)
        .put("blocks", count).put("zeroBlocks", zeroBlocks).put("a", first.hits).put("b", second.hits)
        .put("runsA", first.runs).put("runsB", second.runs).toString()

    private class Series {
        val runs = JSONArray()
        var hits = 0
        private var run: JSONArray? = null

        fun accept(match: Boolean, time: Long) {
            if (!match) {
                run = null
                return
            }
            hits++
            val current = run ?: JSONArray().put(time).put(time).put(0).also { runs.put(it); run = it }
            current.put(1, time)
            current.put(2, current.getInt(2) + 1)
        }
    }

    // All four tones complete an integer number of cycles in 10 ms. For a sustained tone
    // the phase vectors line up even if the microphone starts at an arbitrary offset.
    private class Tone(hz: Int) {
        private val re = DoubleArray(SAMPLES) { cos(2 * PI * it * hz / RATE) }
        private val im = DoubleArray(SAMPLES) { sin(2 * PI * it * hz / RATE) }
        private val x = DoubleArray(WINDOW)
        private val y = DoubleArray(WINDOW)
        private val strength = DoubleArray(WINDOW)
        var stable = false

        fun accept(block: ShortArray, index: Int) {
            var real = 0.0
            var imaginary = 0.0
            for (i in block.indices) {
                real += block[i] * re[i]
                imaginary += block[i] * im[i]
            }
            val slot = index % WINDOW
            val amplitude = hypot(real, imaginary) * 2 / SAMPLES
            val weight = minOf(1.0, 65.0 / (0.01 + amplitude)) * 2 / SAMPLES
            x[slot] = real * weight
            y[slot] = imaginary * weight
            strength[slot] = hypot(x[slot], y[slot])
            val coherent = hypot(x.sum(), y.sum())
            stable = index + 1 >= WINDOW && amplitude >= 4 && strength.count { it >= 4 } >= 8 &&
                coherent >= WINDOW * 8 && coherent > 0.76 * strength.sum()
        }

        fun clear() {
            x.fill(0.0)
            y.fill(0.0)
            strength.fill(0.0)
        }
    }

    private companion object {
        const val RATE = 48_000
        const val SAMPLES = RATE / 100
        const val WINDOW = 12
    }
}
