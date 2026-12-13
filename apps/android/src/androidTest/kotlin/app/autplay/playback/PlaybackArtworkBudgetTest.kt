package app.autplay.playback

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.room3.useWriterConnection
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.application.library.TrackMetadataRepository
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The clock starts immediately before dispatching each fresh QA queue. */
@UnstableApi
class PlaybackArtworkBudgetTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val settings = applicationNonSecretSettingsStore(context)
    private val report = File(context.cacheDir, "artwork-budget.json")

    @Test fun compareArtworkUnderBandwidthLimit(): Unit = runBlocking {
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" &&
            InstrumentationRegistry.getArguments().getString("artworkBudget") == "true")
        val initial = settings.settings.first()
        check(initial.activeServerProfileId == null && initial.activeUserId == null)
        check(AutPlayRuntime.database(context).queueDao().activeSnapshotOnce() == null)
        val audio = fixtureBytes()
        check(audio.size == 640_044)
        val jpeg = image(500, 117)
        val runs = JSONArray()
        val document = JSONObject().put("order", "ABBA").put("sharedBytesPerSecond", RATE)
            .put("wavBytes", audio.size).put("jpegBytes", jpeg.size).put("jpegSha256", sha256(jpeg)).put("runs", runs)
            .put("firstPcm", "First positive 100 ms PCM window at output head")
            .put("stall", "Hold WAV after 64044 bytes until BUFFERING plus 300 ms")
        for (enabled in listOf(false, true, true, false)) {
            val row = JSONObject().put("artwork", enabled)
            runs.put(row)
            sample(row, audio, jpeg, enabled) { report.writeText(document.toString(2)) }
        }
        check(settings.settings.first() == initial)
        document.put("complete", true)
        report.writeText(document.toString(2))
    }

    private suspend fun sample(
        row: JSONObject, audio: ByteArray, jpeg: ByteArray, enabled: Boolean, save: () -> Unit,
    ) = coroutineScope {
        val fixture = PlaybackServiceLifecycleTest.Fixture(2)
        val owner = fixture.binding()
        val credentials = AndroidKeystoreCredentialStore(context)
        val repository = TrackMetadataRepository(context)
        val link = Link(audio, jpeg, fixture.audioIds.first())
        val monitor = Monitor(link)
        val server = MockWebServer()
        var localSha: String? = null
        try {
            server.dispatcher = link
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val origin = "http://127.0.0.1:" + server.port
            fixture.start(listOf("vault", "readable")) {
                credentials.write(owner.serverProfileId, "a".repeat(64).toByteArray())
                settings.update(NonSecretSettings(activeServerProfileId = owner.serverProfileId,
                    activeUserId = owner.userId, deviceId = owner.deviceId, serverBaseUrl = origin, streamBaseUrl = origin))
                val sha = repository.storeArtwork(LOCAL, image(112, fixture.tracks.first().hashCode()))
                localSha = sha
                repository.project(LOCAL, fixture.tracks.first(), buildJsonObject {
                    put("revision", 1)
                    put("state", "READY")
                    put("artwork_sha256", sha)
                    putJsonObject("fields") { put("title", "Budget A") }
                })
                link.begin = SystemClock.elapsedRealtime()
            }
            val player = requireNotNull(fixture.controller)
            fixture.await("held Vault GET and local thumbnail before playback") { fixture.main {
                link.audioEntered.count == 0L && player.playWhenReady && player.playbackState == Player.STATE_BUFFERING &&
                    player.currentMediaItem?.mediaMetadata?.artworkData != null
            } }
            fixture.main { player.addListener(monitor) }
            row.put("localThumbnailMs", link.ms())
            val api = AutPlayRuntime.serverFeatures(context, owner)
            val pcm = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(12_000) { HomePlaybackRhythm.liveFrames.first { it.level > .001f } }
                link.ms()
            }
            // The same first-byte hold in both arms. B queues the network cover before release.
            row.put("armMs", link.ms())
            val cover = if (enabled) async(start = CoroutineStart.UNDISPATCHED) {
                val bytes = api.catalogCover(link.releaseId)
                val digest = sha256(bytes)
                check(bytes.contentEquals(jpeg) && digest == sha256(jpeg))
                row.put("decodedSha256", digest)
                val decoded = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                check(decoded.width == 500 && decoded.height == 500)
                decoded.recycle()
                link.ms()
            } else null
            delay(250)
            check(link.coverAt < 0)
            row.put("releaseFirstByteMs", link.ms())
            link.start.countDown()
            fixture.await("stream plays before reaching the held prefix") { fixture.main {
                player.isPlaying && player.currentPosition in 1L..3_999L
            } }
            row.put("firstProgressMs", link.ms())
            row.put("firstPcmMs", pcm.await())
            fixture.await("forced stall on the first track") { fixture.main {
                player.currentMediaItemIndex == 0 && player.playbackState == Player.STATE_BUFFERING &&
                    player.currentPosition in 3_000L..4_100L
            } }
            row.put("stallObservedMs", link.ms())
            delay(300)
            check(link.coverAt < 0) { "Cover started without a five-second reserve" }
            row.put("releaseStallMs", link.ms())
            link.resume.countDown()
            fixture.await("advance past the missing audio") { fixture.main {
                player.isPlaying && player.currentPosition >= 4_100
            } }
            row.put("progressAfterStallMs", link.ms())
            fixture.await("same source position in both arms") { fixture.main {
                player.isPlaying && player.currentPosition >= 7_800 && (!enabled || link.firstBodyStarted())
            } }
            row.put("coverInFlightAtSeek", cover?.isCompleted == false)
            check(!enabled || cover?.isCompleted == false)
            check(link.audioSent.get() < audio.size)
            fixture.main {
                row.put("seekPositionMs", player.currentPosition)
                row.put("seekCommandMs", link.ms())
                monitor.phase = "seek"
                player.seekTo(26_000L)
            }
            fixture.await("uncached seek into a blocked range") { fixture.main {
                link.seekEntered.count == 0L && player.playbackState == Player.STATE_BUFFERING
            } }
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                try {
                    api.trackMetadata(link.ref)
                    error("Expected the delayed metadata failure")
                } catch (error: ServerFeatureHttpException) {
                    check(error.status == 503)
                    link.ms()
                }
            }
            delay(250)
            check(link.metadataAt < 0) { "Metadata overtook the seek" }
            if (enabled) check(link.attempts.size == 1) { "Cover restarted during blocked seek" }
            // Observe the actual service gate independently of the HTTP retry.
            val reserve = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                PlaybackNetworkPriority.current.awaitAudio()
                link.ms()
            }
            check(!reserve.isCompleted) { "Audio priority lost during seek" }
            row.put("releaseSeekMs", link.ms())
            link.seek.countDown()
            fixture.await("seek resumes") { fixture.main {
                player.isPlaying && player.currentMediaItemIndex == 0 && player.currentPosition >= 26_100
            } }
            row.put("seekProgressMs", link.ms())
            fixture.await("metadata released after rebuilding the reserve", 15_000) { link.metadataAt >= 0 }
            val ready = withTimeout(3_000) { reserve.await() }
            row.put("reserveRestoredMs", ready)
            if (cover != null) {
                row.put("coverDecodedMs", withTimeout(10_000) { cover.await() })
                fixture.await("completion of the retried JPEG", 2_000) {
                    link.attempts.lastOrNull()?.completedMs?.let { it >= 0 } == true
                }
                link.verifyRetry(ready, row.getLong("seekCommandMs"), row.getLong("seekProgressMs"))
            } else check(link.attempts.isEmpty())
            fixture.main {
                monitor.phase = "skip"
                row.put("skipCommandMs", link.ms())
                player.seekToNextMediaItem()
            }
            fixture.await("next entry advances while first metadata remains pending") { fixture.main {
                player.isPlaying && player.currentMediaItem?.mediaId == fixture.entries[1].value && player.currentPosition > 150
            } }
            row.put("nextProgressMs", link.ms())
            link.reply.countDown()
            row.put("metadata503Ms", withTimeout(5_000) { pending.await() })
            check(api.trackMetadata(link.ref)["revision"].toString() == "2")
            row.put("metadataRetry200Ms", link.ms())
            val position = fixture.main { player.currentPosition }
            fixture.await("current entry survives the delayed error") { fixture.main {
                player.isPlaying && player.currentMediaItem?.mediaId == fixture.entries[1].value &&
                    player.currentPosition > position + 350 && player.playerError == null &&
                    player.mediaMetadata.title?.toString() == "Lifecycle fixture"
            } }
            check((link.coverAt >= 0) == enabled && link.metadataCalls.get() == 2)
            row.put("measured", true)
        } finally {
            withContext(NonCancellable) {
                link.unblock()
                try {
                    fixture.main { fixture.controller?.removeListener(monitor) }
                    monitor.write(row)
                    link.write(row)
                    save()
                } finally {
                    try {
                        fixture.close()
                    } finally {
                        try {
                            credentials.clear(owner.serverProfileId)
                            localSha?.let { sha ->
                                fixture.database.trackMetadataDao().artwork(LOCAL, sha)?.filePath?.let {
                                    val file = File(it).canonicalFile
                                    val root = File(context.filesDir, "metadata-art").canonicalFile.toPath()
                                    check(file.toPath().startsWith(root) && (!file.exists() || file.delete()))
                                }
                                fixture.database.useWriterConnection { db ->
                                    db.usePrepared("DELETE FROM metadata_artwork_cache WHERE server_profile_id=? AND sha256=?") {
                                        it.bindText(1, LOCAL)
                                        it.bindText(2, sha)
                                        it.step()
                                    }
                                }
                            }
                        } finally { server.close() }
                    }
                }
            }
        }
    }

    private class Monitor(private val link: Link) : Player.Listener {
        var phase = "stream"
        private val events = JSONArray()
        private val pauses = JSONArray()
        private var played = false
        private var stoppedAt = -1L
        private var kind = ""
        private var total = 0L

        override fun onEvents(player: Player, events: Player.Events) {
            val ms = link.ms()
            this.events.put(JSONObject().put("ms", ms).put("phase", phase).put("index", player.currentMediaItemIndex)
                .put("state", player.playbackState).put("playing", player.isPlaying).put("position", player.currentPosition)
                .put("bufferedPosition", player.bufferedPosition))
            if (player.isPlaying) {
                if (stoppedAt >= 0) {
                    total += ms - stoppedAt
                    pauses.put(JSONObject().put("phase", kind).put("startMs", stoppedAt).put("durationMs", ms - stoppedAt))
                    stoppedAt = -1
                }
                played = true
            } else if (played && stoppedAt < 0) {
                stoppedAt = ms
                kind = phase
            }
        }

        fun write(row: JSONObject) {
            row.put("events", events).put("pauses", pauses).put("pauseCount", pauses.length())
                .put("totalPauseMs", total).put("openPauseStartMs", stoppedAt)
        }
    }

    private class Attempt(val requestMs: Long, val seekAudioBytes: Int, val fullGet: Boolean) {
        val sent = AtomicInteger()
        @Volatile var abortedMs = -1L
        @Volatile var completedMs = -1L

        fun json(): JSONObject = JSONObject().put("requestMs", requestMs).put("seekAudioBytes", seekAudioBytes)
            .put("fullGet", fullGet).put("bytes", sent.get()).put("abortedMs", abortedMs).put("completedMs", completedMs)
    }

    /** Both sockets reserve slots on one byte clock. They never hold the clock lock during a write. */
    private class Link(val audio: ByteArray, val jpeg: ByteArray, val audioId: String) : Dispatcher() {
        val releaseId = UUID.randomUUID().toString()
        val ref = UUID.randomUUID().toString()
        val start = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val seek = CountDownLatch(1)
        val reply = CountDownLatch(1)
        val audioEntered = CountDownLatch(1)
        val seekEntered = CountDownLatch(1)
        val metadataCalls = AtomicInteger()
        val audioSent = AtomicInteger()
        val attempts = java.util.concurrent.CopyOnWriteArrayList<Attempt>()
        private val jpegSent = AtomicInteger()
        private val seekAudioSent = AtomicInteger()
        private val ranges = java.util.concurrent.CopyOnWriteArrayList<Int>()
        private var nextNs = 0L
        @Volatile var begin = 0L
        @Volatile var coverAt = -1L
        @Volatile var metadataAt = -1L
        @Volatile private var audioAtCover = 0
        @Volatile private var jpegAtSeek = 0
        @Volatile private var jpegAtSeekRelease = 0
        @Volatile private var firstByte = -1L

        fun ms(): Long = SystemClock.elapsedRealtime() - begin

        fun firstBodyStarted(): Boolean = attempts.firstOrNull()?.sent?.get()?.let { it in 1 until jpeg.size } == true

        fun verifyRetry(ready: Long, seekCommand: Long, progress: Long) {
            check(attempts.size == 2) { "Expected one interrupted and one complete JPEG response" }
            val (first, retry) = attempts
            check(first.fullGet && retry.fullGet)
            check(first.requestMs < seekCommand && first.abortedMs in seekCommand..progress &&
                first.sent.get() in 1 until jpeg.size && first.completedMs == -1L) { "JPEG did not yield to audio" }
            check(retry.requestMs >= ready && retry.requestMs >= progress && retry.seekAudioBytes >= 80_000) {
                "JPEG retry started before the seek recovered a five-second PCM reserve"
            }
            check(retry.completedMs >= retry.requestMs && retry.abortedMs < 0 && retry.sent.get() == jpeg.size)
            check(jpegSent.get() == first.sent.get() + jpeg.size)
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.url.encodedPath
            val response = MockResponse.Builder()
            if (path == "/api/v1/music/discovery/releases/$releaseId/cover") {
                val attempt = Attempt(ms(), seekAudioSent.get(), request.method == "GET" && request.headers["Range"] == null)
                if (attempts.isEmpty()) {
                    audioAtCover = audioSent.get()
                    coverAt = attempt.requestMs
                }
                attempts.add(attempt)
                return response.setHeader("Content-Type", "image/jpeg").body(body(jpeg, 0, jpeg.size, attempt)).build()
            }
            if (path == "/api/v1/music/user-tracks/$ref/metadata") {
                if (metadataCalls.incrementAndGet() == 1) {
                    metadataAt = ms()
                    if (!reply.await(12, TimeUnit.SECONDS)) return response.code(504).build()
                    return response.code(503).body("""{"error":{"code":"music_catalogue_busy"}}""").build()
                }
                return response.body("""{"revision":2,"state":"READY","fields":{"title":"First entry"}}""").build()
            }
            if (path != "/api/v1/stream/audio-variants/$audioId") return response.code(404).build()
            response.setHeader("Content-Type", "audio/wav").setHeader("Accept-Ranges", "bytes")
            if (request.method == "HEAD") return response.setHeader("Content-Length", audio.size).build()
            val range = request.headers["Range"]?.removePrefix("bytes=")
            val from = range?.substringBefore('-')?.toIntOrNull() ?: 0
            val last = (range?.substringAfter('-')?.toIntOrNull() ?: audio.lastIndex).coerceAtMost(audio.lastIndex)
            if (from !in 0..last) return response.code(416).build()
            if (range != null) response.code(206).setHeader("Content-Range", "bytes $from-$last/" + audio.size)
            ranges.add(from)
            return response.body(body(audio, from, last + 1)).build()
        }

        private fun body(bytes: ByteArray, from: Int, end: Int, attempt: Attempt? = null) = object : MockResponseBody {
            override val contentLength = (end - from).toLong()

            override fun writeTo(sink: BufferedSink) {
                val wav = bytes === audio
                if (wav && from == 0) {
                    audioEntered.countDown()
                    waitFor(start)
                } else if (wav && from > 320_000) {
                    jpegAtSeek = jpegSent.get()
                    seekEntered.countDown()
                    waitFor(seek)
                    jpegAtSeekRelease = jpegSent.get()
                }
                var pos = from
                while (pos < end) {
                    if (wav && pos == CUT) waitFor(resume)
                    val boundary = if (wav && pos < CUT) minOf(CUT, end) else end
                    val count = minOf(2048, boundary - pos)
                    val cost = count * 1_000_000_000L / RATE
                    val deadline = synchronized(this@Link) {
                        nextNs = maxOf(System.nanoTime(), nextNs) + cost
                        nextNs
                    }
                    TimeUnit.NANOSECONDS.sleep(deadline - System.nanoTime())
                    try {
                        sink.write(bytes, pos, count)
                        sink.flush()
                    } catch (closed: IOException) {
                        // Only flushed blocks consume the shared budget. Never simulate a client cancellation.
                        synchronized(this@Link) { nextNs -= cost }
                        attempt?.abortedMs = ms()
                        throw closed
                    }
                    if (wav) {
                        if (firstByte < 0) firstByte = ms()
                        audioSent.addAndGet(count)
                        if (from > 320_000) seekAudioSent.addAndGet(count)
                    } else {
                        jpegSent.addAndGet(count)
                        attempt?.sent?.addAndGet(count)
                    }
                    pos += count
                }
                attempt?.completedMs = ms()
            }

            private fun waitFor(latch: CountDownLatch) {
                if (!latch.await(12, TimeUnit.SECONDS)) throw IOException("Fixture hold timed out")
            }
        }

        fun unblock() = listOf(start, resume, seek, reply).forEach { it.countDown() }

        fun write(row: JSONObject) {
            row.put("firstAudioWriteMs", firstByte).put("audioBytes", audioSent.get()).put("jpegBytes", jpegSent.get())
                .put("rangeStarts", JSONArray(ranges)).put("coverRequestMs", coverAt).put("metadataRequestMs", metadataAt)
                .put("audioBytesAtCover", audioAtCover).put("jpegBytesAtSeekGet", jpegAtSeek)
                .put("jpegBytesAtSeekRelease", jpegAtSeekRelease).put("metadataRequests", metadataCalls.get())
                .put("jpegAttempts", JSONArray(attempts.map { it.json() }))
                .put("jpegCompleted", attempts.count { it.completedMs >= 0 })
                .put("jpegAbortedBytes", attempts.filter { it.abortedMs >= 0 }.sumOf { it.sent.get() })
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun image(size: Int, seed: Int): ByteArray {
        val random = Random(seed)
        val pixels = IntArray(size * size) { i ->
            Color.rgb(40 + i % size * 90 / size + random.nextInt(90),
                16 + i / size * 100 / size + random.nextInt(70), 128 + random.nextInt(120))
        }
        val bitmap = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        return try {
            val output = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, output))
            output.toByteArray()
        } finally { bitmap.recycle() }
    }

    private companion object {
        const val LOCAL = "legacy-unscoped"
        const val RATE = 40_960L
        const val CUT = 64_044
    }
}
