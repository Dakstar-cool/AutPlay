package app.autplay.playback

import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject

/** A single interrupted, uncached Vault item in an otherwise local QA queue. */
@UnstableApi
internal class LongQueueStream(
    private val fixture: PlaybackServiceLifecycleTest.Fixture,
    private val index: Int,
    private val audio: ByteArray,
) {
    private val started = SystemClock.elapsedRealtime()
    private val gate = CountDownLatch(1)
    private val heads = AtomicInteger()
    private val gets = AtomicInteger()
    private val ranges = CopyOnWriteArrayList<String>()
    private val path = "/api/v1/stream/audio-variants/${fixture.audioIds[index]}"

    @Volatile private var openedMs = -1L
    @Volatile private var rangeMs = -1L
    @Volatile private var timedOut = false
    private var bufferingMs = -1L
    private var releasedMs = -1L
    private var resumedMs = -1L
    private var pausedAt = -1L
    private var resumedAt = -1L
    private var transition: JSONObject? = null
    private var last: JSONObject? = null

    private fun elapsed() = SystemClock.elapsedRealtime() - started

    private val grants = AtomicInteger()
    private val holdNext = java.util.concurrent.atomic.AtomicBoolean()
    private val grantGate = CountDownLatch(1)
    val holdEntered = CountDownLatch(1)
    fun holdNextGrant() { check(holdNext.compareAndSet(false, true)) }
    fun allowGrant() = grantGate.countDown()
    private val leaseChecks = AtomicInteger()
    private val releases = AtomicInteger()
    private val leasePath = "/api/v1/online-playback"
    suspend fun install(online: Boolean = false) {
        require(audio.size > 96_044) // More than six seconds of mono PCM16 at 8 kHz.
        fixture.vaultServer(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.requestUrl?.encodedPath == leasePath) {
                    if (request.method == "GET") return MockResponse().setBody("""{"state":"idle"}""")
                    if (request.method != "POST") return MockResponse().setResponseCode(405)
                    val body = JSONObject(request.body.readUtf8())
                    when (body.optString("action")) {
                        "acquire" -> {
                            if (holdNext.compareAndSet(true, false)) {
                                holdEntered.countDown()
                                check(grantGate.await(3, TimeUnit.SECONDS))
                            }
                            grants.incrementAndGet()
                        }
                        "checkpoint" -> {
                            if (body.optString("lease_id") != "fixture") return MockResponse().setResponseCode(400)
                            leaseChecks.incrementAndGet()
                        }
                        "release" -> {
                            releases.incrementAndGet()
                            return MockResponse().setBody("""{"state":"idle"}""")
                        }
                        else -> return MockResponse().setResponseCode(400)
                    }
                    return MockResponse().setBody("""{"state":"granted","lease_id":"fixture","lease_ms":60000}""")
                }
                if (request.requestUrl?.encodedPath != path) return MockResponse().setResponseCode(404)
                if (request.method == "HEAD") {
                    heads.incrementAndGet()
                    return audioResponse(request, audio)
                }
                val range = request.getHeader("Range") ?: "full"
                val attempt = gets.incrementAndGet()
                if (attempt <= 4) ranges.add(if (RANGE.matches(range)) range else "invalid")
                val start = when {
                    range == "full" -> 0
                    RANGE.matches(range) -> range.substringAfter('=').substringBefore('-').toIntOrNull()
                    else -> null
                } ?: return MockResponse().setResponseCode(416)
                // A manual skip can cancel the speculative read after just the first WAV sample.
                // Honor its cached prefix, but always terminate the stream at the same absolute offset.
                if (attempt == 1 && start == 0) openedMs = elapsed()
                else if (start !in 1..CUT || attempt !in 2..3 || rangeMs >= 0) {
                    return MockResponse().setResponseCode(416)
                }
                if (start < CUT) {
                    if (attempt > 2) return MockResponse().setResponseCode(416)
                    return audioResponse(request, audio, CUT - start)
                        .throttleBody(16_384, 500, TimeUnit.MILLISECONDS)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                }
                rangeMs = elapsed()
                if (!gate.await(15, TimeUnit.SECONDS)) {
                    timedOut = true
                    return MockResponse().setResponseCode(504)
                }
                return audioResponse(request, audio)
            }
        }, if (online) setOf(leasePath) else emptySet())
    }

    /** Called during the first seconds of this item. Never send a transport command here. */
    suspend fun recover(): JSONObject {
        val player = requireNotNull(fixture.controller)
        val expected = fixture.entries[index].value
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (transition == null) transition = snapshot(player).put("reason", reason)
            }
        }
        suspend fun sample(ready: (Player) -> Boolean): Boolean = fixture.main {
            last = snapshot(player)
            check(player.currentMediaItem?.mediaId == expected && transition == null) {
                "Unexpected transition during stream interruption: ${report()}"
            }
            check(!timedOut && gets.get() <= 3 && player.playerError == null) {
                "Stream recovery failed: ${report()}"
            }
            ready(player)
        }
        try {
            fixture.main { player.addListener(listener) }
            fixture.await("playing before TCP loss at index $index", 5_000) {
                sample { it.isPlaying && it.currentPosition in 1L..4_000L }
            }
            fixture.await("drain prefix at index $index") {
                sample {
                    it.playbackState == Player.STATE_BUFFERING && it.currentPosition in 3_000L..4_100L
                }
            }
            bufferingMs = elapsed()
            pausedAt = requireNotNull(last).getLong("positionMs")
            fixture.await("missing byte range at index $index", 5_000) {
                sample { rangeMs >= 0 }
            }
            delay(300)
            check(sample { it.playbackState == Player.STATE_BUFFERING && it.playWhenReady }) {
                "Playback left buffering before HTTP resume: ${report()}"
            }
            releasedMs = elapsed()
            release()
            fixture.await("resume same entry after TCP loss at index $index") {
                sample { it.isPlaying && it.currentPosition > maxOf(pausedAt + 100, 4_100L) }
            }
            resumedAt = requireNotNull(last).getLong("positionMs")
            resumedMs = elapsed()
            check(resumedAt <= 5_500L && gets.get() in 2..3 && rangeMs in openedMs..releasedMs &&
                ranges.last().startsWith("bytes=$CUT-")) {
                "Unexpected range recovery: ${report()}"
            }
            return report()
        } finally {
            release()
            withContext(NonCancellable) { fixture.main { player.removeListener(listener) } }
        }
    }

    fun release() = gate.countDown()

    private fun snapshot(player: Player): JSONObject = JSONObject()
        .put("ms", elapsed()).put("index", player.currentMediaItemIndex)
        .put("positionMs", player.currentPosition).put("bufferedMs", player.bufferedPosition)
        .put("state", player.playbackState).put("playing", player.isPlaying)
        .put("playWhenReady", player.playWhenReady).put("error", player.playerError?.errorCode ?: 0)

    fun report(): JSONObject = JSONObject()
        .put("qaGrants", grants.get()).put("qaCheckpoints", leaseChecks.get()).put("qaReleases", releases.get())
        .put("index", index).put("cutBytes", CUT).put("sizeBytes", audio.size)
        .put("heads", heads.get()).put("gets", gets.get()).put("ranges", JSONArray(ranges))
        .put("openedMs", openedMs).put("rangeMs", rangeMs).put("bufferingMs", bufferingMs)
        .put("releasedMs", releasedMs).put("resumedMs", resumedMs)
        .put("pausedAt", pausedAt).put("resumedAt", resumedAt)
        .put("timedOut", timedOut).put("firstTransition", transition).put("last", last)

    private companion object {
        const val CUT = 64_044
        val RANGE = Regex("full|bytes=[0-9]{1,10}-[0-9]{0,10}")
    }
}
