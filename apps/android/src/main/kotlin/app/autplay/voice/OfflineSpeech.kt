package app.autplay.voice

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.os.storage.StorageManager
import app.autplay.application.voice.SpeechWindow
import app.autplay.application.voice.VoiceSeries
import app.autplay.application.voice.CAPTURE_LIMIT
import app.autplay.application.voice.LEAD_IN
import app.autplay.application.voice.prepareSpeech
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.Model
import org.vosk.Recognizer

/** Also used while preparing, decoding and waiting for a confirmation, with no open recorder. */
internal class VoiceDeviceAccess(private val context: Context) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val screen = context.getSystemService(PowerManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)

    fun allowed(): Boolean = try {
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            manager.mode == AudioManager.MODE_NORMAL && !manager.isMicrophoneMute &&
            screen.isInteractive && !keyguard.isKeyguardLocked
    } catch (_: SecurityException) {
        false
    }
}

/** Serialized native ownership prevents release during decoding or a second microphone session. */
internal object OfflineSpeech {
    private const val NAME = "vosk-model-small-ru-0.22"
    private const val MODEL_SPACE = 110L * 1024 * 1024
    private const val SHA = "961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4"
    private val lock = Mutex()
    private var loaded: Model? = null

    suspend fun release() = withContext(Dispatchers.IO) {
        lock.withLock {
            loaded?.close()
            loaded = null
        }
    }

    private fun digest(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val block = ByteArray(65536)
            while (true) {
                val n = input.read(block)
                if (n < 0) break
                hash.update(block, 0, n)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun prepare(context: Context): Model {
        // Android can address the same app directory as /data/user/0/... or /data/data/....
        // Compare both sides of the containment check in the same canonical namespace.
        val root = context.noBackupFilesDir.canonicalFile
        val active = File(root, "$NAME-$SHA")
        val staging = File(root, "$NAME.installing")
        val manifest = File(active, ".files")
        val valid = manifest.isFile && manifest.readLines().let { lines ->
            lines.size == 14 && lines.all { line ->
                currentCoroutineContext().ensureActive()
                val file = File(active, line.substringAfter(' '))
                file.canonicalPath.startsWith(active.canonicalPath + "/") && file.isFile &&
                    digest(file) == line.substringBefore(' ')
            }
        }
        if (!valid) {
            staging.deleteRecursively()
            val storage = checkNotNull(context.getSystemService(StorageManager::class.java))
            val allocatable = storage.getAllocatableBytes(storage.getUuidForPath(root))
            // Keep the free-space margin without relying on cache eviction.
            check(allocatable > MODEL_SPACE && StatFs(root.path).availableBytes > MODEL_SPACE)
            check(staging.mkdir())
            try {
                val hash = MessageDigest.getInstance("SHA-256")
                val files = mutableListOf<String>()
                DigestInputStream(context.assets.open("$NAME.zip"), hash).use { stream ->
                    val zip = ZipInputStream(stream)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val entry = zip.nextEntry ?: break
                        if (entry.isDirectory) continue
                        require(entry.name.startsWith("$NAME/"))
                        val name = entry.name.removePrefix("$NAME/")
                        val target = File(staging, name)
                        require(target.canonicalPath.startsWith(staging.canonicalPath + "/"))
                        target.parentFile?.mkdirs()
                        target.outputStream().use { zip.copyTo(it) }
                        files += digest(target) + " " + name
                    }
                    // ZipInputStream stops at the central directory.
                    val tail = ByteArray(8192)
                    while (stream.read(tail) >= 0) currentCoroutineContext().ensureActive()
                }
                check(files.size == 14 && hash.digest().joinToString("") { "%02x".format(it) } == SHA)
                File(staging, ".files").writeText(files.joinToString("\n"))
                if (active.exists()) check(active.deleteRecursively())
                check(staging.renameTo(active))
            } finally {
                staging.deleteRecursively()
            }
        }
        currentCoroutineContext().ensureActive()
        LibVosk.vosk_set_log_level(-1)
        return Model(active.absolutePath)
    }

    // Never use a partial hypothesis or bias the decoder towards the wake phrase.
    suspend fun awaitWake(
        context: Context,
        series: VoiceSeries,
        authorize: suspend () -> Unit,
        waiting: () -> Unit,
    ): Boolean =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val model = loaded ?: prepare(context).also { loaded = it }
                currentCoroutineContext().ensureActive()
                Recognizer(model, 16000f).use { detector ->
                    detector.setWords(true)
                    if (!series.startWaiting(SystemClock.elapsedRealtime())) return@withContext false
                    withRecorder(context, series, authorize, waitingForWake = true) { mic ->
                        val block = ShortArray(1600)
                        try {
                            withContext(Dispatchers.Main.immediate) { waiting() }
                            while (mic.read(block) { series.open(it) }) {
                                if (!detector.acceptWaveForm(block, block.size)) continue
                                currentCoroutineContext().ensureActive()
                                val final = JSONObject(detector.result)
                                val words = final.optJSONArray("result") ?: continue
                                if (words.length() != 2 || words.getJSONObject(0).optString("word") != "слушай" ||
                                    words.getJSONObject(1).optString("word") != "плеер") continue
                                val scores = List(2) { words.getJSONObject(it).optDouble("conf", 0.0) }
                                if (series.acceptFinal(final.optString("text"), scores, SystemClock.elapsedRealtime())) {
                                    return@withRecorder true
                                }
                            }
                            false
                        } finally {
                            block.fill(0)
                        }
                    } ?: false
                }
            }
        }

    suspend fun recognize(
        context: Context,
        series: VoiceSeries? = null,
        authorize: suspend () -> Unit,
        beforeCapture: suspend () -> Unit,
        listening: () -> Unit,
        processing: () -> Unit,
        finish: () -> Boolean = { false },
    ): String? = withContext(Dispatchers.IO) {
        lock.withLock {
            val model = loaded ?: prepare(context).also { loaded = it }
            currentCoroutineContext().ensureActive()
            Recognizer(model, 16000f).use { recognizer ->
                recognizer.setWords(true)
                withContext(Dispatchers.Main.immediate) { beforeCapture() }
                val samples = ShortArray(CAPTURE_LIMIT + LEAD_IN)
                try {
                    if (series?.startCommand(SystemClock.elapsedRealtime()) == false) return@withContext null
                    val count = withRecorder(context, series, authorize, waitingForWake = false) { mic ->
                        capture(mic, samples, series, listening, finish)
                    } ?: return@withContext null
                    withContext(Dispatchers.Main.immediate) { processing() }
                    if (count == 0) return@withContext null
                    currentCoroutineContext().ensureActive()
                    recognizer.acceptWaveForm(samples, prepareSpeech(samples, count))
                    samples.fill(0)
                    currentCoroutineContext().ensureActive()
                    val final = JSONObject(recognizer.finalResult)
                    val words = final.optJSONArray("result") ?: return@withContext null
                    if (words.length() !in 1..24 || (0 until words.length()).any {
                            words.getJSONObject(it).optDouble("conf", 0.0) !in .80..1.0
                        }) return@withContext null
                    final.optString("text").takeIf { it.isNotBlank() }
                } finally {
                    samples.fill(0)
                }
            }
        }
    }

    private suspend fun capture(
        mic: Input,
        samples: ShortArray,
        series: VoiceSeries?,
        listening: () -> Unit,
        finish: () -> Boolean,
    ): Int {
        val frame = ShortArray(320)
        val window = SpeechWindow()
        try {
            val start = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main.immediate) { listening() }
            var written = 0
            while (written < CAPTURE_LIMIT) {
                val ready = mic.read(frame) { now ->
                    now - start < (if (window.hasSpeech) COMMAND_CAPTURE_MS else 3000L) && series?.open(now) != false
                }
                if (!ready) return 0
                frame.copyInto(samples, written)
                written += frame.size
                when (window.accept(frame, finish())) {
                    SpeechWindow.State.Complete -> return written
                    SpeechWindow.State.Listening -> Unit
                    else -> return 0
                }
            }
            return 0
        } finally {
            frame.fill(0)
        }
    }

    private class Input(private val access: VoiceDeviceAccess, private val recorder: AudioRecord) {
        fun checkAccess() {
            check(access.allowed())
            if (android.os.Build.VERSION.SDK_INT >= 29) check(recorder.activeRecordingConfiguration?.isClientSilenced != true)
        }

        suspend fun read(block: ShortArray, withinLimit: (Long) -> Boolean): Boolean {
            var offset = 0
            while (offset < block.size) {
                currentCoroutineContext().ensureActive()
                if (!withinLimit(SystemClock.elapsedRealtime())) return false
                checkAccess()
                val n = recorder.read(block, offset, block.size - offset, AudioRecord.READ_NON_BLOCKING)
                check(n >= 0)
                offset += n
                if (offset < block.size) delay(8)
            }
            currentCoroutineContext().ensureActive()
            return withinLimit(SystemClock.elapsedRealtime())
        }
    }

    private suspend fun <T> withRecorder(
        context: Context,
        series: VoiceSeries?,
        authorize: suspend () -> Unit,
        waitingForWake: Boolean,
        block: suspend (Input) -> T,
    ): T? {
        currentCoroutineContext().ensureActive()
        val access = VoiceDeviceAccess(context)
        check(access.allowed())
        if (series?.open(SystemClock.elapsedRealtime()) == false) return null
        val size = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(size > 0)
        val recorder = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(32000, size))
        } catch (_: SecurityException) {
            // Permission may have been withdrawn after the device access check.
            return null
        }
        var echo: AcousticEchoCanceler? = null
        val mic = Input(access, recorder)
        var started = 0L
        return withVoiceCapture(
            authorize = {
                check(recorder.state == AudioRecord.STATE_INITIALIZED)
                if (series != null && AcousticEchoCanceler.isAvailable()) {
                    try {
                        echo = AcousticEchoCanceler.create(recorder.audioSessionId)
                        echo?.setEnabled(true)
                    } catch (_: RuntimeException) {
                        // Optional device effect. Never change the global audio mode or route.
                    }
                }
                withContext(Dispatchers.Main.immediate) { authorize() }
                mic.checkAccess()
                started = SystemClock.elapsedRealtime()
            },
            remainingMs = { captureRemainingMs(series, waitingForWake, started, SystemClock.elapsedRealtime()) },
            start = recorder::startRecording,
            stop = { if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() },
            release = { try { echo?.release() } finally { recorder.release() } },
        ) {
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            block(mic)
        }
    }
}
