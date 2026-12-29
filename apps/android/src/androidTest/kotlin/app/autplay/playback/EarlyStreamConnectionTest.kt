package app.autplay.playback

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.domain.ServerProfileId
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class EarlyStreamConnectionTest {
    private fun LoopbackStream.open(
        base: OkHttpClient = PlaybackMediaSourceFactory.streamClient(),
        spec: DataSpec = DataSpec(uris.first()),
    ) {
        factory(client(base), early = true).readOne(spec)
    }

    private fun DataSource.Factory.readOne(spec: DataSpec) {
        val source = createDataSource()
        try {
            source.open(spec)
            assertEquals(spec.uri, source.uri)
            assertEquals(1, source.read(ByteArray(1), 0, 1))
        } finally { source.close() }
    }

    private fun LoopbackStream.awaitRelease() {
        val deadline = SystemClock.elapsedRealtime() + 3_000
        while (releases.get() == 0 && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(25)
        assertEquals(1, releases.get())
    }

    @Test fun connectionOverlapsAdmissionButRequestWaitsForAttachment() {
        LoopbackStream().use { test ->
            val connected = CountDownLatch(1)
            var beforeGrant = false
            test.beforeAttach = {
                beforeGrant = connected.await(1, TimeUnit.SECONDS) && test.stream.requestCount == 0
            }
            val client = PlaybackMediaSourceFactory.streamClient().newBuilder()
                .eventListener(object : EventListener() {
                    override fun connectionAcquired(call: Call, connection: Connection) { connected.countDown() }
                }).build()
            test.open(client)
            test.awaitRelease()
            assertTrue(beforeGrant)
            assertEquals(1, test.starts.get())
            assertEquals(1, test.attachments.get())
            val request = requireNotNull(test.stream.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("Bearer test-1", request.getHeader("Authorization"))
            assertEquals("7", request.getHeader("AutPlay-Generation"))
            assertEquals(1, test.stream.requestCount)
        }
    }

    @Test fun inactiveOrChangedIdentityCannotUseAnEarlierAuthorization() {
        LoopbackStream().use { test ->
            test.beforeAttach = { test.generation++ }
            val failure = runCatching { test.open() }.exceptionOrNull()
            assertTrue(failure is VaultAuthorizationUnavailableException)
            test.awaitRelease()
            assertEquals(0, test.stream.requestCount)
        }
    }

    @Test fun coldStartOverlapsConnectionButRevalidatesBeforeSending() {
        LoopbackStream().use { test ->
            val connected = CountDownLatch(1)
            var beforeGrant = false
            test.beforeAttach = {
                beforeGrant = connected.await(1, TimeUnit.SECONDS) && test.stream.requestCount == 0
                test.generation++
            }
            val client = test.client(PlaybackMediaSourceFactory.streamClient()).newBuilder()
                .eventListener(object : EventListener() {
                    override fun connectionAcquired(call: Call, connection: Connection) { connected.countDown() }
                }).build()
            val factory = test.factory(client, early = false, coldStart = true)
            val failure = runCatching { factory.readOne(DataSpec(test.uris.first())) }.exceptionOrNull()
            assertTrue(beforeGrant)
            assertTrue(failure is VaultAuthorizationUnavailableException)
            test.awaitRelease()
            assertEquals(0, test.stream.requestCount)
        }
    }

    private fun LoopbackStream.countGates(gates: AtomicInteger): OkHttpClient =
        client(PlaybackMediaSourceFactory.streamClient()).newBuilder()
            .eventListener(object : EventListener() {
                override fun callStart(call: Call) {
                    // Only the gate defers adding the credential to the network interceptor.
                    if (call.request().header("Authorization") == null) gates.incrementAndGet()
                }
            }).build()

    @Test fun coldCacheMissUsesOneGateAndReplayNeedsNoNetwork() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "qa-cold-${UUID.randomUUID()}")
        val downloads = SimpleCache(File(root, "downloads"), NoOpCacheEvictor())
        val streams = SimpleCache(File(root, "streams"), NoOpCacheEvictor())
        try {
            LoopbackStream().use { test ->
                test.status = 404
                val gates = AtomicInteger()
                val client = test.countGates(gates)
                val spec = DataSpec(test.uris.first())
                // A fresh factory on a cache hit must not preconnect or acquire admission.
                repeat(2) {
                    val upstream = test.factory(client, early = false, coldStart = true)
                    val source = cachedVaultDataSourceFactory(downloads, streams, upstream).createDataSource()
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    try {
                        source.open(spec)
                        while (true) {
                            val n = source.read(buffer, 0, buffer.size)
                            if (n < 0) break
                            total += n
                        }
                    } finally { source.close() }
                    client.connectionPool.evictAll()
                    assertTrue(total > 0 && streams.isCached(spec.uri.toString(), 0, total))
                    assertEquals(0L, downloads.cacheSpace)
                    assertEquals(1, gates.get())
                    assertEquals(1, test.starts.get())
                    assertEquals(1, test.stream.requestCount)
                }
            }
        } finally {
            streams.release()
            downloads.release()
            root.deleteRecursively()
        }
    }

    @Test fun rangeProbeResetsOnSeekAndDoesNotPrefetchOrMixOpusAndOriginal() {
        for (mode in listOf("fixed48", "48to192")) LoopbackStream().use { test ->
            val upstream = test.factory(test.client(PlaybackMediaSourceFactory.streamClient()), early = false)
            assertTrue(upstream === streamWindowProbe(upstream, "unknown") { true })
            var playing = false
            val probe = streamWindowProbe(upstream, mode) { playing }
            val source = probe.createDataSource()
            val first = DataSpec(test.uris.first())
            val buffer = ByteArray(48 * 1024)
            try {
                assertEquals(1_920_044L, source.open(first))
                var read = 0
                while (read < buffer.size) {
                    val count = source.read(buffer, read, buffer.size - read)
                    check(count > 0)
                    read += count
                }
                assertEquals(1, test.stream.requestCount)
                playing = true
                assertEquals(1, source.read(buffer, 0, 1))
            } finally { source.close() }
            probe.readOne(first.buildUpon().setPosition(600_000).build())
            test.awaitRelease()
            val ranges = listOf("bytes=0-49151", if (mode == "fixed48") "bytes=49152-98303" else "bytes=49152-245759",
                "bytes=600000-649151")
            assertEquals(ranges.size, test.stream.requestCount)
            for (range in ranges) {
                val request = requireNotNull(test.stream.takeRequest(1, TimeUnit.SECONDS))
                assertEquals(range, request.getHeader("Range"))
                assertEquals("Bearer test-1", request.getHeader("Authorization"))
                assertEquals(null, request.getHeader("AutPlay-Audio"))
            }
            assertEquals(1, test.starts.get())
            assertEquals(1, test.attachments.get())
        }
    }

    @Test fun coldStartSeedsLegacyRangesAndSwitchesWithoutOpeningAnotherGate() {
        LoopbackStream().use { test ->
            test.status = 404
            val gates = AtomicInteger()
            val client = test.countGates(gates)
            val factory = test.factory(client, early = false, coldStart = true)
            val first = DataSpec(test.uris.first())
            factory.readOne(first)
            factory.readOne(first.buildUpon().setPosition(8).build())
            client.connectionPool.evictAll()
            factory.readOne(DataSpec(test.uris.last()))
            assertEquals(1, gates.get())
            assertEquals(1, test.starts.get())
            assertEquals(3, test.stream.requestCount)
            for (range in listOf(null, "bytes=8-", null)) {
                val request = requireNotNull(test.stream.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("Bearer test-1", request.getHeader("Authorization"))
                assertEquals(range, request.getHeader("Range"))
            }
        }
    }

    @Test fun initialRangeAndExistingConnectionExcludeEvenALaterColdSwitch() {
        LoopbackStream().use { test ->
            test.status = 404
            test.stream.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.getHeader("Range") == "bytes=8-") MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes 8-8/9").setBody("x")
                    else MockResponse().setBody("x")
            }
            val gates = AtomicInteger()
            val client = test.countGates(gates)
            val factory = test.factory(client, early = false, coldStart = true)
            val first = DataSpec(test.uris.first())
            factory.readOne(first.buildUpon().setPosition(8).build())
            assertTrue(client.connectionPool.connectionCount() > 0)
            val warm = test.factory(client, early = false, coldStart = true)
            warm.readOne(first)
            for (used in listOf(factory, warm)) {
                client.connectionPool.evictAll()
                used.readOne(DataSpec(test.uris.last()))
            }
            assertEquals(0, gates.get())
            assertEquals(1, test.starts.get())
            assertEquals(4, test.stream.requestCount)
        }
    }

    @Test fun freshFactoryUsingConfirmedLegacyCanOnlyRetry409WithARealGrant() {
        for (enforced in listOf(false, true)) LoopbackStream().use { test ->
            test.status = 404
            val calls = AtomicInteger()
            test.stream.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (calls.incrementAndGet() == 2) MockResponse().setResponseCode(409)
                        .setBody("""{"error":{"code":"resource_admission_required"}}""")
                    else MockResponse().setBody("x")
            }
            test.factory(test.client(PlaybackMediaSourceFactory.streamClient()), early = false)
                .readOne(DataSpec(test.uris.first()))
            if (enforced) test.status = 200
            val gates = AtomicInteger()
            val factory = test.factory(test.countGates(gates), early = false, coldStart = true)
            val failure = runCatching { factory.readOne(DataSpec(test.uris.last())) }.exceptionOrNull()
            assertEquals(2, test.starts.get())
            assertEquals(1, gates.get())
            assertEquals(if (enforced) 3 else 2, test.stream.requestCount)
            test.stream.takeRequest(1, TimeUnit.SECONDS)
            val rejected = requireNotNull(test.stream.takeRequest(1, TimeUnit.SECONDS))
            assertEquals(null, rejected.getHeader("AutPlay-Generation"))
            if (enforced) {
                assertEquals(null, failure)
                val retried = requireNotNull(test.stream.takeRequest(1, TimeUnit.SECONDS))
                assertEquals(rejected.path, retried.path)
                assertEquals("7", retried.getHeader("AutPlay-Generation"))
                test.awaitRelease()
            } else {
                assertEquals(409, (failure as HttpDataSource.InvalidResponseCodeException).responseCode)
            }
        }
    }

    @Test fun deniedAdmissionAndServerOverloadNeverSendAudioGet() {
        for (code in listOf(403, 503)) LoopbackStream().use { test ->
            test.status = code
            val error = runCatching { test.open() }.exceptionOrNull()
            val rejection = (if (code == 503) error?.cause else error) as VaultPlaybackAdmission.Rejected
            assertTrue(rejection.fromServer)
            assertEquals(code, rejection.status)
            assertEquals(1, test.starts.get())
            assertEquals(0, test.stream.requestCount)
        }
    }

    @Test fun legacy404KeepsTheOriginalCallAndSendsOneAuthorizedGet() {
        LoopbackStream().use { test ->
            test.status = 404
            val calls = AtomicInteger()
            val client = PlaybackMediaSourceFactory.streamClient().newBuilder()
                .eventListener(object : EventListener() {
                    override fun callStart(call: Call) { calls.incrementAndGet() }
                }).build()
            test.open(client)
            val request = requireNotNull(test.stream.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("GET", request.method)
            assertEquals("Bearer test-1", request.getHeader("Authorization"))
            assertEquals(null, request.getHeader("AutPlay-Generation"))
            assertEquals(null, request.getHeader("AutPlay-Operation-ID"))
            assertEquals(1, calls.get())
            assertEquals(1, test.stream.requestCount)
            assertEquals(1, test.starts.get())
            assertEquals(0, test.attachments.get())
            assertEquals(0, test.releases.get())
        }
    }

    @Test fun changedBindingAfterLegacy404PreventsGet() = assertNoGetAfter404(legacy = true)

    @Test fun missingAttachmentIsNotLegacyAndReleasesGrant() = assertNoGetAfter404(legacy = false)

    private fun assertNoGetAfter404(legacy: Boolean) {
        val journal = "qa-admission-" + UUID.randomUUID()
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences(journal, mode)
        }
        try {
            LoopbackStream().use { test ->
                MockWebServer().use { api ->
                    val released = CountDownLatch(1)
                    val checks = AtomicInteger()
                    val activation = UUID.randomUUID().toString()
                    api.dispatcher = object : Dispatcher() {
                        private lateinit var receipt: JSONObject
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.path.orEmpty()
                            if (legacy || path.endsWith("/attachments")) return MockResponse().setResponseCode(404)
                            if (path.endsWith("/release")) {
                                receipt.put("state", "RELEASED")
                                released.countDown()
                            } else {
                                receipt = JSONObject(request.body.readUtf8())
                                    .put("activation_id", activation).put("generation", 7)
                                    .put("state", "ACTIVE").put("attachment_revision", 0)
                            }
                            return MockResponse().setBody(receipt.toString())
                        }
                    }
                    api.start()
                    val provider = object : VaultAuthorizationProvider {
                        override fun authorize(profileId: ServerProfileId, audioVariantId: String,
                            rejectedGeneration: Long?): VaultAuthorization {
                            checks.incrementAndGet()
                            val binding = if (legacy && api.requestCount > 0) "changed" else "original"
                            return VaultAuthorization(
                                Uri.parse("https://127.0.0.1:${test.stream.port}/api/v1/stream/audio-variants/$audioVariantId"),
                                "fixture", 1, api.url("/").toString(), binding,
                            )
                        }
                    }
                    val source = VaultPlaybackDataSource(
                        EarlyStreamHttp(test.client(PlaybackMediaSourceFactory.streamClient())), provider, context,
                    )
                    val failure = try {
                        runCatching { source.open(DataSpec(test.uris.first())) }.exceptionOrNull()
                    } finally { source.close() }
                    if (legacy) {
                        assertTrue(failure is VaultAuthorizationUnavailableException)
                        assertEquals(2, checks.get())
                        assertEquals(1, api.requestCount)
                    } else {
                        assertEquals(404, (failure as VaultPlaybackAdmission.Rejected).status)
                        assertTrue(released.await(3, TimeUnit.SECONDS))
                        assertEquals(3, api.requestCount)
                    }
                    assertEquals(0, test.stream.requestCount)
                }
            }
        } finally { context.deleteSharedPreferences(journal) }
    }

    @Test fun connectionFailureFallsBackOnceWithoutReacquiring() {
        LoopbackStream().use { test ->
            val calls = AtomicInteger()
            val client = PlaybackMediaSourceFactory.streamClient().newBuilder()
                .addInterceptor { chain ->
                    if (calls.incrementAndGet() == 1) throw IOException("pre-connect")
                    chain.proceed(chain.request())
                }.build()
            test.open(client)
            test.awaitRelease()
            assertEquals(2, calls.get())
            assertEquals(1, test.stream.requestCount)
            assertEquals(1, test.starts.get())
            assertEquals(1, test.attachments.get())
        }
    }

    @Test fun changedGenerationDuringFallbackConnectionCannotSendTheOldGrant() {
        LoopbackStream().use { test ->
            val calls = AtomicInteger()
            val client = PlaybackMediaSourceFactory.streamClient().newBuilder()
                .addInterceptor { chain ->
                    if (calls.incrementAndGet() == 1) throw IOException("pre-connect")
                    chain.proceed(chain.request())
                }
                .eventListener(object : EventListener() {
                    override fun connectionAcquired(call: Call, connection: Connection) { test.generation++ }
                }).build()
            val failure = runCatching { test.open(client) }.exceptionOrNull()
            assertTrue(failure is VaultAuthorizationUnavailableException)
            test.awaitRelease()
            assertEquals(2, calls.get())
            assertEquals(0, test.stream.requestCount)
            assertEquals(1, test.starts.get())
            assertEquals(1, test.attachments.get())
        }
    }

    @Test fun noGetReplayOnLostResponseOrImmediate503Retry() {
        for (disconnect in listOf(false, true)) LoopbackStream().use { test ->
            test.stream.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (disconnect) MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    else MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
            }
            val error = runCatching { test.open() }.exceptionOrNull()
            assertTrue(error is IOException)
            if (!disconnect) assertEquals(503, (error as HttpDataSource.InvalidResponseCodeException).responseCode)
            test.awaitRelease()
            assertEquals(1, test.stream.requestCount)
            assertEquals(1, test.starts.get())
        }
    }

    @Test fun rejectedCredentialRefreshesOnceAndUsesSameLease() {
        LoopbackStream().use { test ->
            test.stream.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.getHeader("Authorization") == "Bearer test-2") MockResponse().setBody("x")
                    else MockResponse().setResponseCode(401)
            }
            test.open()
            test.awaitRelease()
            assertEquals(2, test.stream.requestCount)
            assertEquals(1, test.starts.get())
            assertEquals(1, test.attachments.get())
        }
    }

    @Test fun interruptedLoaderCannotSendAfterLateApproval() {
        LoopbackStream().use { test ->
            val awaiting = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            val gate = EarlyStreamHttp(test.client(PlaybackMediaSourceFactory.streamClient())).connect({
                awaiting.countDown()
                try { Thread.sleep(5_000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                mapOf("Authorization" to "test")
            }, {})
            val worker = thread {
                val source = OkHttpDataSource.Factory(gate).createDataSource()
                try {
                    source.open(DataSpec(Uri.parse("https://127.0.0.1:${test.stream.port}/test")))
                } catch (error: IOException) {
                    failure.set(error)
                } finally { source.close() }
            }
            assertTrue(awaiting.await(3, TimeUnit.SECONDS))
            worker.interrupt()
            worker.join(3_000)
            assertFalse(worker.isAlive)
            assertTrue(failure.get() is IOException)
            assertTrue(gate.rejection is InterruptedIOException)
            assertEquals(0, test.stream.requestCount)
        }
    }

    @Test fun noSpeculationOnRangePrefixHeadEconomyOrUnboundTarget() {
        val factory = EarlyStreamHttp(PlaybackMediaSourceFactory.streamClient())
        val auth = VaultAuthorization(Uri.parse("https://test.example/api/v1/stream/audio-variants/v"),
            "fixture", 1, "https://api.example", "binding")
        val spec = DataSpec(Uri.parse("autplay-vault://profile/audio-variants/v"))
        assertTrue(factory.eligible(spec, auth, "v"))
        for (excluded in listOf(
            spec.buildUpon().setHttpMethod(DataSpec.HTTP_METHOD_HEAD).build(),
            spec.buildUpon().setPosition(1).build(),
            spec.buildUpon().setLength(128).build(),
            spec.buildUpon().setHttpRequestHeaders(mapOf("Range" to "bytes=0-")).build(),
            spec.buildUpon().setHttpRequestHeaders(mapOf("AutPlay-Audio" to "opus-128")).build(),
        )) assertFalse(factory.eligible(excluded, auth, "v"))
        assertFalse(factory.eligible(spec, auth.copy(accountBinding = null), "v"))
        assertFalse(factory.eligible(spec, auth.copy(streamUri = Uri.parse("http://test.example/api/v1/stream/audio-variants/v")), "v"))
        assertFalse(factory.eligible(spec, auth, "other"))
    }
}
