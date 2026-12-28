package app.autplay.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import app.autplay.application.voice.SpeechWindow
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

/** Serialized native ownership prevents release during decoding or a second microphone session. */
internal object OfflineSpeech {
    private const val NAME = "vosk-model-small-ru-0.22"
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
            check(root.usableSpace > 110L * 1024 * 1024 && staging.mkdir())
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

    suspend fun recognize(
        context: Context,
        beforeCapture: suspend () -> Unit,
        listening: () -> Unit,
        processing: () -> Unit,
    ): String? = withContext(Dispatchers.IO) {
        lock.withLock {
            val model = loaded ?: prepare(context).also { loaded = it }
            currentCoroutineContext().ensureActive()
            Recognizer(model, 16000f).use { recognizer ->
                recognizer.setWords(true)
                withContext(Dispatchers.Main.immediate) { beforeCapture() }
                val samples = ShortArray(160000)
                try {
                    val count = capture(context, samples, listening)
                    if (count == 0) return@withContext null
                    withContext(Dispatchers.Main.immediate) { processing() }
                    currentCoroutineContext().ensureActive()
                    recognizer.acceptWaveForm(samples, count)
                    samples.fill(0)
                    currentCoroutineContext().ensureActive()
                    val final = JSONObject(recognizer.finalResult)
                    val words = final.optJSONArray("result") ?: return@withContext null
                    if (words.length() !in 1..24 || (0 until words.length()).any {
                            words.getJSONObject(it).optDouble("conf", 0.0) < .80
                        }) return@withContext null
                    final.optString("text").takeIf { it.isNotBlank() }
                } finally {
                    samples.fill(0)
                }
            }
        }
    }

    private suspend fun capture(context: Context, samples: ShortArray, listening: () -> Unit): Int {
        val manager = context.getSystemService(AudioManager::class.java)
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("RECORD_AUDIO")
        }
        val size = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(size > 0)
        val frame = ShortArray(320)
        val window = SpeechWindow()
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(6400, size))
        try {
            currentCoroutineContext().ensureActive()
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val start = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main.immediate) { listening() }
            var written = 0
            var offset = 0
            var speechStarted = false
            while (written < samples.size) {
                currentCoroutineContext().ensureActive()
                val elapsed = SystemClock.elapsedRealtime() - start
                if (elapsed >= 10000 || !speechStarted && elapsed >= 3000) return 0
                check(manager.mode == AudioManager.MODE_NORMAL && !manager.isMicrophoneMute &&
                    context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                if (android.os.Build.VERSION.SDK_INT >= 29) check(recorder.activeRecordingConfiguration?.isClientSilenced != true)
                val n = recorder.read(frame, offset, frame.size - offset, AudioRecord.READ_NON_BLOCKING)
                check(n >= 0)
                offset += n
                if (offset < frame.size) {
                    delay(8)
                    continue
                }
                frame.copyInto(samples, written)
                written += offset
                offset = 0
                when (window.accept(frame)) {
                    SpeechWindow.State.Complete -> return written
                    SpeechWindow.State.Listening -> speechStarted = window.hasSpeech
                    else -> return 0
                }
            }
            return 0
        } finally {
            frame.fill(0)
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } finally {
                recorder.release()
            }
        }
    }
}
