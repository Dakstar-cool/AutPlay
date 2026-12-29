package app.autplay.playback

import androidx.media3.common.util.UnstableApi
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/** Exercise the real async OkHttp path on loopback without a device or a session. */
@UnstableApi
class EarlyStreamConnectionJvmTest {
    private val client = PlaybackMediaSourceFactory.streamClient().newBuilder().proxy(Proxy.NO_PROXY).build()

    private fun server() = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private fun MockWebServer.get() = Request.Builder().url("http://127.0.0.1:$port/audio").build()

    private class Result : Callback {
        private val done = CompletableFuture<Any>()
        override fun onFailure(call: Call, e: IOException) { done.complete(e) }
        override fun onResponse(call: Call, response: Response) { response.use { done.complete(it.code) } }
        fun await(): Any = done.get(5, TimeUnit.SECONDS)
    }

    @Test fun onlyFailureBeforeSendCanFallBackWithTheSameAdmission() = server().use { stream ->
        val grants = AtomicInteger()
        val validation = AtomicInteger()
        val headers = mapOf("Authorization" to "Bearer fixture")
        val offline = client.newBuilder().addInterceptor { throw IOException("before TCP") }.build()
        val first = EarlyStreamConnection(offline, { grants.incrementAndGet(); headers }, { validation.incrementAndGet() })
        val rejected = Result()
        first.newCall(stream.get()).enqueue(rejected)
        assertTrue(rejected.await() is IOException)
        assertTrue(first.failedBeforeSend)
        assertEquals(0, stream.requestCount)
        stream.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val retry = EarlyStreamConnection(client, { headers }, { validation.incrementAndGet() })
        val lost = Result()
        retry.newCall(stream.get()).enqueue(lost)
        assertTrue(lost.await() is IOException)
        assertFalse(retry.failedBeforeSend)
        assertEquals(1, validation.get())
        assertEquals(1, grants.get())
        assertEquals(1, stream.requestCount)
        assertEquals("Bearer fixture", stream.takeRequest(1, TimeUnit.SECONDS)?.getHeader("Authorization"))
    }

    @Test fun cancellationDuringValidationDoesNotSendOrAffectAnotherReader() = server().use { stream ->
        val validating = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val gate = EarlyStreamConnection(client, { mapOf("Authorization" to "private") }, {
            validating.countDown()
            resume.await(5, TimeUnit.SECONDS)
        })
        val result = Result()
        val canceled = gate.newCall(stream.get())
        canceled.enqueue(result)
        try {
            assertTrue(validating.await(3, TimeUnit.SECONDS))
            assertEquals(0, stream.requestCount)
            canceled.cancel()
            stream.enqueue(MockResponse().setBody("neighbor"))
            client.newCall(stream.get()).execute().use { assertEquals("neighbor", it.body.string()) }
        } finally { resume.countDown() }
        assertTrue(result.await() is IOException)
        assertFalse(gate.failedBeforeSend)
        assertEquals(1, stream.requestCount)
        assertNull(stream.takeRequest(1, TimeUnit.SECONDS)?.getHeader("Authorization"))
    }

    @Test fun lateApprovalAfterInterruptionNeverOpensTheGate() = server().use { stream ->
        val waiting = CountDownLatch(1)
        val gate = EarlyStreamConnection(client, {
            waiting.countDown()
            try { Thread.sleep(5_000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            mapOf("Authorization" to "late")
        }, {})
        val result = Result()
        val worker = thread {
            try { gate.newCall(stream.get()).enqueue(result) } catch (_: IOException) { /* loader canceled */ }
        }
        assertTrue(waiting.await(3, TimeUnit.SECONDS))
        worker.interrupt()
        worker.join(3_000)
        assertFalse(worker.isAlive)
        assertTrue(result.await() is IOException)
        assertTrue(gate.rejection is java.io.InterruptedIOException)
        assertFalse(gate.failedBeforeSend)
        assertEquals(0, stream.requestCount)
    }

    @Test fun immediate503DoesNotReplayOrdinaryFallbackOrSeekInsideOkHttp() = server().use { stream ->
        // Control: disabling connection retries alone still lets OkHttp follow a 503.
        fun busy() = MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
        stream.enqueue(busy())
        stream.enqueue(MockResponse().setBody("unexpected replay"))
        val raw = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false).build()
        raw.newCall(stream.get()).execute().use { assertEquals(200, it.code) }
        assertEquals(2, stream.requestCount)
        repeat(4) { stream.enqueue(busy()) }
        for (request in listOf(stream.get(), stream.get().newBuilder().header("Range", "bytes=900-").build())) {
            client.newCall(request).execute().use { assertEquals(503, it.code) }
        }
        assertEquals(4, stream.requestCount)
    }

    @Test fun failedOriginalThen406ReturnsToAnOriginalRangeAndDoesNotPoisonTheNextTrack() = server().use { stream ->
        val policy = StreamQualityPolicy()
        val owner = PlaybackRecoveryOwner(1, "track", "profile")
        val gate = EarlyStreamConnection(client, { mapOf("Authorization" to "fixture") }, {})
        stream.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val lost = Result()
        gate.newCall(stream.get()).enqueue(lost)
        assertTrue(lost.await() is IOException)
        assertFalse(gate.failedBeforeSend)
        assertTrue(policy.failure(owner, transient = true, unsupported = false))
        assertTrue(policy.economy(owner))
        stream.enqueue(MockResponse().setResponseCode(406))
        val opus = stream.get().newBuilder()
            .header("AutPlay-Audio", "opus-128").header("AutPlay-Start-Ms", "4000").build()
        client.newCall(opus).execute().use {
            assertTrue(policy.failure(owner, transient = false, unsupported = economyUnavailableStatus(it.code)))
        }
        assertFalse(policy.economy(owner))
        assertFalse(policy.failure(owner, transient = true, unsupported = false))
        stream.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 64044-64047/64048").setBody("tail"))
        val range = stream.get().newBuilder().header("Range", "bytes=64044-").build()
        client.newCall(range).execute().use { assertEquals("tail", it.body.string()) }
        assertEquals(3, stream.requestCount)
        policy.select(owner.copy(entryId = "next"))
        assertFalse(policy.economy(owner.copy(entryId = "next")))
        assertFalse(economyUnavailableStatus(401))
        assertFalse(economyUnavailableStatus(503))
    }

    @Test fun repeatAndSeekResetRequestSizeAndStopAtTheRealEndOfFile() {
        val small = 48L * 1024
        val large = 192L * 1024
        val size = 6 * small + 123
        for (grow in listOf(false, true)) {
            val window = StreamWindow(grow)
            for (start in listOf(0L, 0L, small + 17)) {
                window.begin(start, -1)
                val offsets = mutableListOf<Long>()
                while (window.remaining > 0) {
                    val requested = window.requestBytes(playing = true)
                    val from = window.position
                    val end = minOf(from + requested, size) - 1
                    window.accept("bytes $from-$end/$size", "tag", requested)
                    offsets.add(requested)
                    while (window.inRange > 0) window.consume(minOf(window.inRange, 1024).toInt())
                }
                assertEquals(size, window.position)
                assertEquals(small, offsets.first())
                assertEquals(if (grow) large else small, offsets[1])
                assertEquals(if (grow) 3 else if (start == 0L) 7 else 6, offsets.size)
            }
        }
    }

    @Test fun noGrowthBeforePlaybackAndNoConcatenationAfterATruncatedOrChangedRange() {
        val window = StreamWindow(true)
        val small = 48L * 1024
        window.begin(0, -1)
        window.accept("bytes 0-49151/100000", "v1", small)
        assertThrows(IOException::class.java) { window.consume(-1) }
        window.consume(small.toInt())
        assertEquals(small, window.requestBytes(playing = false))
        assertThrows(IOException::class.java) { window.accept("bytes 49152-98303/100000", "v2", small) }
        assertThrows(IOException::class.java) { window.accept("bytes 0-49151/100000", "v1", small) }
        assertThrows(IOException::class.java) { window.accept(null, "v1", small) }
        assertEquals(small, window.position)
    }

    @Test fun fewerGetsCanTransferMoreWhenASeekDiscardsTheBufferedTail() = server().use { stream ->
        // A fast server delivers complete ranges before a seek at 112 KiB.
        // Measure the actual response bodies under this condition, not device latency.
        val data = ByteArray(512 * 1024) { (it % 239).toByte() }
        fun run(grow: Boolean): Pair<Int, Int> {
            val before = stream.requestCount
            val window = StreamWindow(grow)
            var received = 0
            fun fetch(playing: Boolean) {
                val count = window.requestBytes(playing)
                val from = window.position.toInt()
                val end = minOf(data.size, from + count.toInt())
                stream.enqueue(MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $from-${end - 1}/${data.size}")
                    .setHeader("ETag", "\"track\"")
                    .setBody(Buffer().write(data, from, end - from)))
                val range = "bytes=$from-${from + count - 1}"
                client.newCall(stream.get().newBuilder().header("Range", range).build()).execute().use {
                    window.accept(it.header("Content-Range"), it.header("ETag"), count)
                    val payload = it.body.bytes()
                    assertArrayEquals(data.copyOfRange(from, end), payload)
                    window.consume(payload.size)
                    received += payload.size
                }
                assertEquals(range, stream.takeRequest(1, TimeUnit.SECONDS)?.getHeader("Range"))
            }
            window.begin(0, -1)
            while (window.position < 112 * 1024) fetch(playing = window.position > 0)
            window.begin(480L * 1024, -1)
            fetch(playing = false)
            assertEquals(0L, window.remaining)
            return (stream.requestCount - before) to received
        }
        assertEquals(4 to (176 * 1024), run(grow = false))
        assertEquals(3 to (272 * 1024), run(grow = true))
    }
}
