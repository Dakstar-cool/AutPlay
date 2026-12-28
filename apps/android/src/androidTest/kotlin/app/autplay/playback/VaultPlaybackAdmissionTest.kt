package app.autplay.playback

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.domain.ServerProfileId
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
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
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VaultPlaybackAdmissionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun id() = UUID.randomUUID().toString()

    private fun withTestJournal(block: (Context) -> Unit) {
        val journal = "qa-admission-" + id()
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences(journal, mode)
        }
        try { block(isolated) } finally { context.deleteSharedPreferences(journal) }
    }

    @Test fun legacyEvidenceExpiresFrom404AndOverlappingChecksCannotRestoreIt() {
        var clock = 100L
        val window = LegacyPlaybackWindow { clock }
        val key = UUID.randomUUID()
        val first = window.begin(key)
        window.unsupported(first)
        val second = window.begin(key)
        assertFalse(second.reused)
        window.confirm(first, 200) // Delayed confirmation of the older check.
        assertFalse(window.begin(key).reused)
        val failed = window.begin(key)
        window.unsupported(failed)
        window.confirm(failed, 403)
        val active = window.begin(key)
        assertFalse(active.reused)
        window.unsupported(active)
        clock += 400
        window.confirm(active, 206)
        clock = 5_099
        val hit = window.begin(key)
        assertTrue(hit.reused)
        window.confirm(hit, 200)
        clock++
        val expired = window.begin(key)
        assertFalse(expired.reused)
        window.unsupported(expired)
        window.clear() // A concurrent successful admission invalidates pending checks.
        window.confirm(expired, 200)
        assertFalse(window.begin(key).reused)
    }

    @Test fun legacyWindowIsScopedToProfileBindingGenerationAndBothOrigins() = withTestJournal { isolated ->
        MockWebServer().use { api ->
            api.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404)
            }
            api.start()
            val profile = id()
            val variant = id()
            val initial = VaultAuthorization(Uri.parse("https://stream.test/file"), "fixture", 1,
                "http://127.0.0.1:${api.port}", id())
            fun unsupported(owner: String, auth: VaultAuthorization, reused: Boolean) {
                VaultPlaybackAdmission.remember(owner, variant, id())
                val open = requireNotNull(VaultPlaybackAdmission.prepareOpen(
                    isolated, owner, variant, auth, reuseLegacy = true,
                ))
                assertEquals(null, open())
                assertEquals(reused, open.reusedLegacy)
                open.confirm(200)
            }
            unsupported(profile, initial, false)
            unsupported(profile, initial, true)
            for (changed in listOf(
                initial.copy(generation = 2),
                initial.copy(accountBinding = id()),
                initial.copy(streamUri = Uri.parse("https://other.test/file")),
                initial.copy(apiBaseUrl = "http://localhost:${api.port}"),
            )) {
                unsupported(profile, changed, false)
                unsupported(profile, initial, false)
            }
            unsupported(id(), initial, false)
            assertEquals(10, api.requestCount)
        }
    }

    @UnstableApi
    @Test fun admissionDeadlineIsTransientAndReopenKeepsTheOperation() = withTestJournal { isolated ->
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setResponseCode(404))
            server.start()
            val profile = id()
            val variant = id()
            val auth = VaultAuthorization(Uri.EMPTY, "test-fixture", 1, server.url("/").toString(), id())
            VaultPlaybackAdmission.remember(profile, variant, id())
            fun open() = VaultPlaybackAdmission.open(isolated, profile, variant, auth)
            val failure = runCatching { open() }.exceptionOrNull()
            assertTrue(failure is VaultAuthorizationTransportException)
            assertTrue(failure?.cause is InterruptedIOException)
            assertEquals(1_000L, PlaybackLoadErrorPolicy().retryDelayMs(failure as IOException, 1))
            assertEquals(1, server.requestCount)
            assertEquals(null, open())
            val first = JSONObject(requireNotNull(server.takeRequest(1, TimeUnit.SECONDS)).body.readUtf8())
            val second = JSONObject(requireNotNull(server.takeRequest(1, TimeUnit.SECONDS)).body.readUtf8())
            for (field in listOf("operation_id", "resource_id")) {
                assertEquals(first.getString(field), second.getString(field))
            }
        }
    }

    @UnstableApi
    private fun LoopbackStream.readTrack(index: Int = 0, position: Long = 0, early: Boolean = false) {
        val source = factory(client(PlaybackMediaSourceFactory.streamClient()), early).createDataSource()
        try {
            source.open(DataSpec.Builder().setUri(uris[index]).setPosition(position).build())
            assertEquals(1, source.read(ByteArray(1), 0, 1))
        } finally { source.close() }
    }

    @UnstableApi
    private fun LoopbackStream.respond(second: MockResponse? = null) {
        val count = AtomicInteger()
        stream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (count.incrementAndGet() == 2 && second != null) return second
                return if (request.getHeader("Range") == "bytes=8-") MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 8-11/12").setBody("89ab")
                else MockResponse().setBody("0123456789ab")
            }
        }
    }

    @UnstableApi
    @Test fun legacySeekAndSwitchReuseOnlyTheProbeAndKeepAuthorizingEachGet() {
        LoopbackStream().use { test ->
            test.status = 404
            test.respond()
            test.readTrack()
            test.readTrack(position = 8)
            test.readTrack(index = 1)
            assertEquals(1, test.starts.get())
            for (range in listOf(null, "bytes=8-", null)) {
                val request = requireNotNull(test.stream.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("Bearer test-1", request.getHeader("Authorization"))
                assertEquals(range, request.getHeader("Range"))
                assertEquals(null, request.getHeader("AutPlay-Operation-ID"))
            }
            test.status = 403
            test.generation++
            val failure = runCatching { test.readTrack(position = 8) }.exceptionOrNull()
            assertEquals(403, (failure as VaultPlaybackAdmission.Rejected).status)
            assertEquals(2, test.starts.get())
            assertEquals(3, test.stream.requestCount)
        }
    }

    @UnstableApi
    @Test fun earlyConnectionNeverReusesOrSeedsLegacyEvidence() {
        LoopbackStream().use { test ->
            test.status = 404
            test.respond()
            test.readTrack()
            test.readTrack(early = true)
            test.readTrack(position = 8)
            assertEquals(3, test.starts.get())
        }
    }

    @UnstableApi
    @Test fun streamRequiringAdmissionReopensTheExactRangeWithARealGrant() {
        LoopbackStream().use { test ->
            test.status = 404
            test.respond(MockResponse().setResponseCode(409)
                .setBody("""{"error":{"code":"resource_admission_required"}}"""))
            test.readTrack()
            test.status = 200
            test.readTrack(position = 8)
            assertEquals(2, test.starts.get())
            assertEquals(1, test.attachments.get())
            assertEquals(3, test.stream.requestCount)
            test.stream.takeRequest(1, TimeUnit.SECONDS)
            val rejected = requireNotNull(test.stream.takeRequest(1, TimeUnit.SECONDS))
            val resumed = requireNotNull(test.stream.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("bytes=8-", rejected.getHeader("Range"))
            assertEquals(rejected.getHeader("Range"), resumed.getHeader("Range"))
            assertEquals(null, rejected.getHeader("AutPlay-Generation"))
            assertEquals("7", resumed.getHeader("AutPlay-Generation"))
            val deadline = SystemClock.elapsedRealtime() + 3_000
            while (test.releases.get() == 0 && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(25)
            assertEquals(1, test.releases.get())
        }
    }

    @UnstableApi
    @Test fun repeated404OrOtherStreamErrorCannotReplayAnUnleasedGet() {
        for (code in listOf("resource_admission_required", "resource_activation_stale", "forbidden")) {
            LoopbackStream().use { test ->
                val status = if (code == "forbidden") 403 else 409
                test.status = 404
                test.respond(MockResponse().setResponseCode(status).setBody("""{"error":{"code":"$code"}}"""))
                test.readTrack()
                val failure = runCatching { test.readTrack(position = 8) }.exceptionOrNull()
                assertEquals(status, (failure as HttpDataSource.InvalidResponseCodeException).responseCode)
                assertEquals(if (code == "resource_admission_required") 2 else 1, test.starts.get())
                assertEquals(2, test.stream.requestCount)
            }
        }
    }

    @UnstableApi
    @Test
    fun onlyServerAdmissionUnavailableGetsExtendedPlaybackRetries() {
        val policy = PlaybackLoadErrorPolicy()
        fun failure(code: Int, server: Boolean = true) =
            VaultAuthorizationTransportException(VaultPlaybackAdmission.Rejected(code, fromServer = server))

        for (attempt in 1..5) {
            assertEquals(5_000L, policy.retryDelayMs(IOException(failure(503)), attempt))
        }
        assertEquals(C.TIME_UNSET, policy.retryDelayMs(failure(503), 6))
        assertEquals(C.TIME_UNSET, policy.retryDelayMs(failure(503, server = false), 3))
        assertEquals(1_000L, policy.retryDelayMs(failure(502), 1))
        assertEquals(C.TIME_UNSET, PlaybackLoadErrorPolicy(timeSeekOnly = true).retryDelayMs(failure(502), 1))
        assertEquals(2_000L, policy.retryDelayMs(failure(502), 2))
        assertEquals(C.TIME_UNSET, policy.retryDelayMs(failure(502), 3))
        assertEquals(C.TIME_UNSET, policy.retryDelayMs(VaultPlaybackAdmission.Rejected(403, true), 1))
        assertEquals(C.TIME_UNSET, policy.retryDelayMs(VaultAuthorizationUnavailableException(), 1))
    }

    private fun withPlaybackRanges(
        releaseTimeoutMs: Long = 1500,
        exercise: VaultAuthorization.(Uri, () -> VaultPlaybackAdmission.Lease, CountDownLatch) -> Unit,
    ) {
        val profile = id()
        val variant = id()
        val recording = id()
        val activation = id()
        val released = CountDownLatch(1)
        val requests = AtomicInteger()
        val server = MockWebServer()
        var operation = ""
        var player = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val body = JSONObject(request.body.readUtf8())
                val step = requests.incrementAndGet()
                if (step == 1) {
                    check(path == "/api/v1/account/resource-admissions")
                    operation = body.getString("operation_id")
                    player = body.getString("resource_id")
                    check(body.getString("resource_type") == "PLAY_INSTANCE")
                } else {
                    check(body.getString("activation_id") == activation && body.getLong("generation") == 7L)
                    if (step == 2) {
                        check(path.endsWith("/$operation/attachments"))
                        check(body.getString("current_recording_id") == recording)
                    } else {
                        check(path.endsWith("/$operation/release"))
                        check(body.getString("reason") == "COMPLETE")
                        released.countDown()
                    }
                }
                val status = JSONObject().put("contract_version", "v1").put("schema_version", 1)
                    .put("operation_id", operation).put("resource_id", player)
                    .put("resource_type", "PLAY_INSTANCE").put("kind", "PLAYBACK")
                    .put("activation_id", activation).put("generation", 7)
                    .put("state", if (step == 3) "RELEASED" else "ACTIVE")
                    .put("attachment_revision", if (step == 1) 0 else 1)
                return MockResponse().setBody(status.toString())
            }
        }
        PlaybackRangeSeek.clear()
        server.start()
        try {
            val auth = VaultAuthorization(Uri.EMPTY, "test-fixture", 1, server.url("/").toString(), id())
            VaultPlaybackAdmission.remember(profile, variant, recording)
            val uri = Uri.parse("autplay-vault://$profile/audio-variants/$variant")
            fun open() = requireNotNull(VaultPlaybackAdmission.open(context, profile, variant, auth)).also {
                assertEquals("7", it.headers["AutPlay-Generation"])
                assertEquals(activation, it.headers["AutPlay-Activation-ID"])
            }
            auth.exercise(uri, ::open, released)
            assertTrue(released.await(releaseTimeoutMs, TimeUnit.MILLISECONDS))
            assertEquals(3, requests.get())
        } finally {
            PlaybackRangeSeek.clear()
            server.shutdown()
        }
    }

    private enum class ReadEnd { INTERRUPTED, ZERO, IO, TIMEOUT, EOF, NO_DATA, NO_FLAG, NO_SEEK }

    @UnstableApi
    private fun exerciseReadEnd(end: ReadEnd) = withPlaybackRanges { uri, _, released ->
        val auth = copy(streamUri = Uri.parse("https://vault.test/fixture"))
        val requests = mutableListOf<DataSpec>()
        val defaults = DefaultHttpDataSource.Factory()
        val http = object : HttpDataSource.Factory by defaults {
            override fun createDataSource(): HttpDataSource = object : HttpDataSource by defaults.createDataSource() {
                private var first = true
                override fun open(dataSpec: DataSpec): Long {
                    requests += dataSpec
                    return 8L - dataSpec.position
                }
                override fun getResponseCode() = 206
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (length == 0) return 0
                    if (first && end != ReadEnd.NO_DATA) {
                        first = false
                        buffer[offset] = 1
                        return 1
                    }
                    val cause = when (end) {
                        ReadEnd.EOF -> return C.RESULT_END_OF_INPUT
                        ReadEnd.IO -> IOException()
                        ReadEnd.TIMEOUT -> SocketTimeoutException()
                        else -> InterruptedIOException()
                    }
                    val failure = HttpDataSource.HttpDataSourceException.createForIOException(
                        cause, requests.last(), HttpDataSource.HttpDataSourceException.TYPE_READ,
                    )
                    if (end != ReadEnd.NO_FLAG) Thread.currentThread().interrupt()
                    throw failure
                }
            }
        }
        val provider = object : VaultAuthorizationProvider {
            override fun authorize(profileId: ServerProfileId, audioVariantId: String, rejectedGeneration: Long?) = auth
        }
        val source = VaultPlaybackDataSource(http, provider, context)
        val bytes = ByteArray(2)
        try {
            assertEquals(8L, source.open(DataSpec(uri)))
            if (end != ReadEnd.NO_DATA) assertEquals(1, source.read(bytes, 0, bytes.size))
            if (end == ReadEnd.ZERO) {
                assertEquals(0, source.read(bytes, 0, 0))
            } else {
                val error = try {
                    runCatching { source.read(bytes, 0, bytes.size) }.exceptionOrNull()
                } finally {
                    Thread.interrupted()
                }
                assertTrue(error is HttpDataSource.HttpDataSourceException)
            }
        } finally {
            source.close()
        }
        if (end != ReadEnd.NO_SEEK) PlaybackRangeSeek.mark(uri)
        if (end == ReadEnd.INTERRUPTED || end == ReadEnd.ZERO) {
            assertFalse(released.await(700, TimeUnit.MILLISECONDS))
            try {
                assertEquals(4L, source.open(DataSpec.Builder().setUri(uri).setPosition(4L).build()))
                assertEquals("7", requests.first().httpRequestHeaders["AutPlay-Generation"])
                assertEquals(requests.first().httpRequestHeaders, requests.last().httpRequestHeaders)
            } finally {
                source.close()
            }
        }
    }

    @UnstableApi
    @Test fun interruptedLoaderReopensPartialSourceAfterSeek() {
        exerciseReadEnd(ReadEnd.INTERRUPTED)
        exerciseReadEnd(ReadEnd.ZERO)
    }

    @UnstableApi
    @Test fun failedOrUnmarkedReadsReleasePlaybackPromptly() {
        for (end in ReadEnd.entries) {
            if (end != ReadEnd.INTERRUPTED && end != ReadEnd.ZERO) exerciseReadEnd(end)
        }
    }

    @Test fun interruptedLastCloseReleasesExactlyOnceAfterOverlappingRanges() {
        withPlaybackRanges(releaseTimeoutMs = 5000) { _, open, released ->
            val one = open()
            val two = open()
            assertEquals(one.headers, two.headers)
            one.close()
            one.close()
            assertFalse(released.await(150, TimeUnit.MILLISECONDS))
            val loader = thread {
                Thread.currentThread().interrupt()
                two.close()
                two.close()
            }
            loader.join(2000)
            assertFalse(loader.isAlive)
        }
    }

    @Test fun seekReopensSameRangeGrantAfterBufferedReplay() {
        withPlaybackRanges { uri, open, released ->
            val first = open()
            PlaybackRangeSeek.mark(uri)
            first.closeAfterPartialRead(uri)
            first.close()
            assertFalse(released.await(2250, TimeUnit.MILLISECONDS))
            // Seeking again on the same item must not invalidate the idle grant
            // while the player resolves the next range.
            PlaybackRangeSeek.mark(uri)
            assertFalse(released.await(500, TimeUnit.MILLISECONDS))
            open().use { next ->
                assertEquals(first.headers, next.headers)
                // Cross the original idle deadline while the next reader is active.
                assertFalse(released.await(1100, TimeUnit.MILLISECONDS))
            }
        }
    }

    @Test fun clearingSeekReleasesIdleGrantPromptly() {
        withPlaybackRanges { uri, open, released ->
            val lease = open()
            lease.closeAfterPartialRead(uri)
            // The loader may close just before the player dispatches the seek.
            PlaybackRangeSeek.mark(uri)
            assertFalse(released.await(700, TimeUnit.MILLISECONDS))
            PlaybackRangeSeek.clear()
        }
    }

    @Test fun seekWithoutAnotherRangeReleasesEvenWithoutClear() {
        withPlaybackRanges { uri, open, released ->
            val lease = open()
            PlaybackRangeSeek.mark(uri)
            lease.closeAfterPartialRead(uri)
            assertFalse(released.await(2400, TimeUnit.MILLISECONDS))
            PlaybackRangeSeek.mark(uri)
            // The second seek cannot extend the deadline of the first close.
            assertFalse(released.await(600, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun seekDoesNotHoldOtherVariantsOrOrdinaryCloses() {
        withPlaybackRanges { uri, open, _ ->
            val lease = open()
            PlaybackRangeSeek.mark(Uri.parse("autplay-vault://${uri.authority}/audio-variants/${id()}"))
            lease.closeAfterPartialRead(uri)
        }
        withPlaybackRanges { uri, open, _ ->
            val lease = open()
            PlaybackRangeSeek.mark(uri)
            lease.close()
        }
    }

    @Test fun staleSeekDoesNotHoldLaterPartialClose() {
        withPlaybackRanges { uri, open, _ ->
            val lease = open()
            PlaybackRangeSeek.mark(uri)
            Thread.sleep(1200)
            lease.closeAfterPartialRead(uri)
        }
    }

    @Test fun downloadAndUploadUseDifferentOperationsOnTheSameAccount() {
        val profile = id()
        val binding = id()
        val server = MockWebServer()
        val released = CountDownLatch(2)
        val requests = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val body = JSONObject(request.body.readUtf8())
                if (path.endsWith("/release")) {
                    val operation = path.substringBeforeLast("/").substringAfterLast("/")
                    val reply = requireNotNull(requests[operation])
                    check(body.getString("activation_id") == reply.getString("activation_id"))
                    check(body.getLong("generation") == reply.getLong("generation"))
                    released.countDown()
                    return MockResponse().setBody(reply.put("state", "RELEASED").toString())
                }
                check(path == "/api/v1/account/resource-admissions" && body.getString("kind") == "TRANSFER")
                val operation = body.getString("operation_id")
                body.put("activation_id", id()).put("state", "ACTIVE").put("generation", 2)
                check(requests.putIfAbsent(operation, body) == null)
                return MockResponse().setBody(body.toString())
            }
        }
        server.start()
        try {
            val grants = VaultPlaybackAdmission.Purpose.entries.map { purpose ->
                val intent = id()
                val target = id()
                val lease = requireNotNull(VaultPlaybackAdmission.openTransfer(
                    context, profile, server.url("/").toString(), binding, "fixture", purpose, intent, target,
                ))
                val operation = lease.headers.getValue("AutPlay-Operation-ID")
                val body = requireNotNull(requests[operation])
                assertEquals(intent, body.getString("resource_id"))
                assertEquals(target, body.getString("target_id"))
                assertEquals(purpose.name, body.getString("resource_type"))
                assertEquals(purpose.name, lease.headers["AutPlay-Resource-Type"])
                assertEquals(body.getString("activation_id"), lease.headers["AutPlay-Activation-ID"])
                assertEquals("2", lease.headers["AutPlay-Generation"])
                lease
            }
            assertEquals(2, requests.size)
            grants.forEach { it.close() }
            assertTrue(released.await(5, TimeUnit.SECONDS))
            assertEquals(4, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test fun admissionForAnotherTargetCannotAuthorizeATransfer() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val reply = JSONObject(request.body.readUtf8()).put("target_id", id())
                    .put("state", "ACTIVE").put("activation_id", id()).put("generation", 1)
                return MockResponse().setBody(reply.toString())
            }
        }
        server.start()
        try {
            val failure = runCatching {
                VaultPlaybackAdmission.openTransfer(
                    context, id(), server.url("/").toString(), id(), "fixture",
                    VaultPlaybackAdmission.Purpose.DOWNLOAD_INTENT, id(), id(),
                )?.close()
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test fun interruptedUploadCancelsWaitingOperationEvenIfPromotedMeanwhile() {
        val server = MockWebServer()
        val done = CountDownLatch(1)
        val digest = "a".repeat(64)
        val activation = id()
        lateinit var reply: JSONObject
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.endsWith("/resource-admissions")) {
                    reply = JSONObject(request.body.readUtf8()).put("state", "WAITING")
                        .put("operation_sha256", digest).put("retry_after_seconds", 1)
                } else if (request.method == "GET") {
                    check(path.endsWith("/" + reply.getString("operation_id")))
                    reply.put("state", "ACTIVE").put("activation_id", activation).put("generation", 4)
                } else {
                    check(path.endsWith("/" + reply.getString("operation_id") + "/release"))
                    val body = JSONObject(request.body.readUtf8())
                    check(body.getString("reason") == "CANCEL")
                    if (body.optString("operation_sha256") == digest) return MockResponse().setResponseCode(409)
                    check(body.getString("activation_id") == activation && body.getLong("generation") == 4L)
                    reply.put("state", "RELEASED")
                    done.countDown()
                }
                return MockResponse().setBody(reply.toString())
            }
        }
        server.start()
        try {
            val failure = runCatching {
                VaultPlaybackAdmission.openTransfer(
                    context, id(), server.url("/").toString(), id(), "fixture",
                    VaultPlaybackAdmission.Purpose.UPLOAD_INTENT, id(), id(),
                ) { throw InterruptedIOException() }
            }.exceptionOrNull()
            assertTrue(failure is InterruptedIOException)
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(4, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
