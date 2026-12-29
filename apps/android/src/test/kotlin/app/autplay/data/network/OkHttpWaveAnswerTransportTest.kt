package app.autplay.data.network

import app.autplay.application.recommendation.WaveAnswerBinding
import app.autplay.application.recommendation.WaveAnswerMutation
import app.autplay.application.recommendation.WaveAnswerSession
import app.autplay.application.recommendation.WaveAnswerState
import app.autplay.application.recommendation.WaveAnswerStatus
import app.autplay.application.recommendation.WaveAnswerWire
import app.autplay.data.local.entity.WaveFit
import app.autplay.data.security.SessionAccess
import app.autplay.domain.DeviceId
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OkHttpWaveAnswerTransportTest {
    private val api = "https://qa.invalid/api/v1"
    private val binding = WaveAnswerBinding(
        UUID(1, 1), UUID(1, 2), UUID(1, 3), UUID(1, 4), DeviceId.random(),
        1, UUID(1, 5).toString(), 0, UUID(1, 6).toString(),
    )
    private val rotated = binding.copy(sessionId = UUID(1, 7).toString(), sessionGeneration = 1)
    private val session = WaveAnswerSession(binding, supported = true)
    private val recording = UUID(1, 8).toString()
    private val epoch = "efabedcb-0000-4000-8000-000000000001"
    private val answer = WaveAnswerMutation(
        UUID(1, 9).toString(), recording, "running", 0, WaveFit.STRONG,
        2000, 1000, "playlist-indirect-v1", 8,
    )
    private val state = WaveAnswerWire.encodeState(WaveAnswerState(1, answer))
    private val capability = """{"version":1}"""

    /** An application interceptor terminates every request before DNS, sockets and the TLS stack. */
    private inner class Fixture {
        var active: WaveAnswerBinding? = binding
        var issue: suspend (WaveAnswerBinding) -> SessionAccess? = {
            SessionAccess("test-only".encodeToByteArray(), 0)
        }
        var code = 200
        var contentType = "application/json"
        var cacheControl = "private, no-store"
        var results = emptyList<String>()
        var raw = capability.encodeToByteArray()
        var length: Long? = null
        var sourceThread: Thread? = null
        var intercept: () -> Unit = {}
        val issued = mutableListOf<ByteArray>()
        val sent = mutableListOf<Request>()
        val bodies = mutableListOf<String?>()
        private val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            sent.add(request)
            bodies.add(request.body?.let { body -> Buffer().also { body.writeTo(it) }.readUtf8() })
            intercept()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(code).message("QA")
                .header("Content-Type", contentType).header("Cache-Control", cacheControl)
                .body(object : ResponseBody() {
                    private val source = Buffer().write(raw)
                    override fun contentType() = "application/json".toMediaType()
                    override fun contentLength() = length ?: raw.size.toLong()
                    override fun source() = source.also { sourceThread = Thread.currentThread() }
                })
            if (code in 300..399) response.header("Location", "https://other.invalid/")
            for (value in results) response.addHeader("AutPlay-Wave-Result", value)
            response.build()
        }.build()

        fun transport(origin: String = api) = OkHttpWaveAnswerTransport(
            origin, { active }, { expected -> issue(expected)?.also { issued.add(it.token) } }, client,
        )
    }

    @Test
    fun onlyDocumentedHttpsEndpointsReceiveCurrentBearerAndMinimalBodies(): Unit = runBlocking {
        val fake = Fixture()
        val transport = fake.transport()
        assertTrue(transport.supported(binding))
        fake.raw = "null".encodeToByteArray()
        assertEquals("null", transport.read(session, recording, "running"))
        fake.raw = state.encodeToByteArray()
        assertEquals(state, transport.read(session, recording, "running"))
        fake.results = listOf("APPLIED")
        val reply = requireNotNull(transport.write(session, answer, epoch))
        assertEquals(WaveAnswerStatus.APPLIED, reply.status)
        assertEquals(state, reply.raw)
        assertEquals("WaveAnswerReply(<redacted>)", reply.toString())
        assertEquals(listOf("GET", "POST", "POST", "POST"), fake.sent.map { it.method })
        assertEquals(listOf("", "/read", "/read", "/write").map { "$api/wave-answers/v1$it" },
            fake.sent.map { it.url.toString() })
        val read = """{"recording_id":"$recording","theme":"running"}"""
        assertEquals(listOf(null, read, read, WaveAnswerWire.encodeMutation(answer)), fake.bodies)
        assertTrue(fake.sent.dropLast(1).all { it.headers("AutPlay-Journal-Epoch").isEmpty() })
        assertEquals(listOf(epoch), fake.sent.last().headers("AutPlay-Journal-Epoch"))
        assertTrue(fake.bodies.none { it?.contains(epoch) == true })
        assertTrue(fake.sent.all {
            it.headers("Authorization") == listOf("Bearer test-only") && it.header("Cache-Control") == "no-store" &&
                it.header("Accept") == "application/json" && it.header("Cookie") == null
        })
        assertEquals(4, fake.issued.size)
        assertTrue(fake.issued.all { token -> token.all { it.toInt() == 0 } })
    }

    @Test
    fun rejectNonCanonicalJournalEpochBeforeTakingCredentials(): Unit = runBlocking {
        val fake = Fixture()
        val transport = fake.transport()
        for (invalid in listOf(
            "", "00000000-0000-0000-0000-000000000000", epoch.uppercase(), " $epoch", "$epoch\n",
            "$epoch,$epoch", "1-1-1-1-1", "not-an-epoch",
        )) assertNull(transport.write(session, answer, invalid))
        assertTrue(fake.issued.isEmpty())
        assertTrue(fake.sent.isEmpty())
    }

    @Test
    fun secondPhoneCanReadEightStatesAndAFinalEmptyPageOffTheCallerThread(): Unit = runBlocking {
        val fake = Fixture()
        val transport = fake.transport()
        val states = (1L..8L).map { n ->
            WaveAnswerState(1, answer.copy(recordingId = UUID(2, n).toString(), eventId = UUID(3, n).toString()))
        }
        val rows = states.joinToString(",") { WaveAnswerWire.encodeState(it) }
        fake.raw = """{"states":[$rows],"next":8}""".encodeToByteArray()
        val page = requireNotNull(transport.page(session, 0))
        assertEquals(states, page.states)
        assertEquals(8, page.next)
        assertEquals("WaveAnswerPage(<redacted>)", page.toString())
        assertTrue(fake.sourceThread != null && fake.sourceThread !== Thread.currentThread())
        assertEquals("POST", fake.sent.single().method)
        assertEquals("$api/wave-answers/v1/page", fake.sent.single().url.toString())
        assertEquals("""{"offset":0}""", fake.bodies.single())
        fake.raw = """{"states":[],"next":null}""".encodeToByteArray()
        val last = requireNotNull(transport.page(session, 8))
        assertTrue(last.states.isEmpty())
        assertNull(last.next)
        assertEquals("""{"offset":8}""", fake.bodies.last())
        assertTrue(fake.sent.all { it.headers("AutPlay-Journal-Epoch").isEmpty() })
    }

    @Test
    fun undoCarriesExplicitNullsAndRemainsVisibleInTheNextPage(): Unit = runBlocking {
        val fake = Fixture()
        val transport = fake.transport()
        val undo = answer.copy(
            eventId = UUID(1, 10).toString(), baseRevision = 1, choice = null,
            shownAtMs = null, algorithmVersion = null, position = null,
        )
        val deleted = WaveAnswerState(2, undo)
        val raw = WaveAnswerWire.encodeState(deleted)
        fake.raw = raw.encodeToByteArray()
        fake.results = listOf("APPLIED")
        assertEquals(raw, transport.write(session, undo, epoch)?.raw)
        val body = requireNotNull(fake.bodies.single())
        assertEquals(listOf(epoch), fake.sent.single().headers("AutPlay-Journal-Epoch"))
        assertFalse(body.contains(epoch))
        for (field in listOf("choice", "shown_at_ms", "algorithm_version", "position")) {
            assertTrue(body.contains("\"$field\":null"))
        }
        fake.results = emptyList()
        fake.raw = """{"states":[$raw],"next":null}""".encodeToByteArray()
        val page = requireNotNull(transport.page(session, 0))
        assertEquals(listOf(deleted), page.states)
        assertNull(page.next)
    }

    @Test
    fun cursorCanAdvanceOverPartiallyOrCompletelyFilteredSourceRows(): Unit = runBlocking {
        val fake = Fixture()
        val transport = fake.transport()
        fake.raw = """{"states":[$state],"next":8}""".encodeToByteArray()
        val partial = requireNotNull(transport.page(session, 0))
        assertEquals(1, partial.states.size)
        assertEquals(8, partial.next)
        fake.raw = """{"states":[],"next":16}""".encodeToByteArray()
        val hidden = requireNotNull(transport.page(session, 8))
        assertTrue(hidden.states.isEmpty())
        assertEquals(16, hidden.next)
        fake.raw = """{"states":[],"next":null}""".encodeToByteArray()
        assertNull(requireNotNull(transport.page(session, 16)).next)
        assertEquals(listOf("""{"offset":0}""", """{"offset":8}""", """{"offset":16}"""), fake.bodies)
    }

    @Test
    fun rejectBadCursorsDuplicateTargetsMalformedAndUnboundedPages(): Unit = runBlocking {
        val fake = Fixture()
        val transport = fake.transport()
        assertNull(transport.page(session, -1))
        assertNull(transport.page(session, Int.MAX_VALUE))
        assertNull(transport.page(session.copy(supported = false), 0))
        assertTrue(fake.sent.isEmpty())
        val rows = (1L..8L).joinToString(",") { n ->
            WaveAnswerWire.encodeState(WaveAnswerState(1, answer.copy(recordingId = UUID(3, n).toString())))
        }
        for (invalid in listOf(
            """{"states":[$rows,$state],"next":null}""", """{"states":[$state,$state],"next":null}""",
            """{"states":[$rows],"next":8}""", """{"states":[$rows],"next":"16"}""",
            """{"states":[$rows],"next":16.0}""", """{"states":[],"next":9}""",
            """{"states":[null],"next":null}""", """{"states":[],"next":null,"next":null}""",
            """{"states":[],"next":null,"\u006eext":16}""",
            """{"states":null,"\u0073tates":[],"next":null}""",
            """{"states":[],"next":null,"extra":false}""", """{"states":[]}""",
            "[".repeat(4000) + "]".repeat(4000), """{"states":[],"next":null}""".padEnd(8193),
        )) {
            fake.raw = invalid.encodeToByteArray()
            assertNull("invalid page case of length " + invalid.length, transport.page(session, 8))
        }
        fake.raw = """{"states":[$rows],"next":-2147483641}""".encodeToByteArray()
        assertNull(transport.page(session, Int.MAX_VALUE))
        fake.code = 409
        fake.raw = """{"states":[],"next":null}""".encodeToByteArray()
        assertNull(transport.page(session, 0))
    }

    @Test
    fun exactVersionOnlyAndNoRedirectOrRefresh(): Unit = runBlocking {
        val fake = Fixture()
        val transport = fake.transport()
        val invalid = listOf(
            """{"version":1,"version":1}""", """{"version":1,"\u0076ersion":1}""",
            """{"version":2}""", """{"version":"1"}""", """{"version":1.0}""",
            """{"version":1,"other":true}""", "null", "",
        )
        for (body in invalid) {
            fake.raw = body.encodeToByteArray()
            assertFalse(transport.supported(binding))
        }
        fake.raw = capability.encodeToByteArray()
        val unexpected = listOf(201, 204, 301, 302, 307, 308, 401, 403, 404, 409, 429, 503)
        for (code in unexpected) {
            fake.code = code
            assertFalse(transport.supported(binding))
        }
        assertEquals(invalid.size + unexpected.size, fake.sent.size)
        assertEquals(fake.sent.size, fake.issued.size)
    }

    @Test
    fun rejectCacheableOrNonJsonRepliesAndEmptyAcknowledgements(): Unit = runBlocking {
        val fake = Fixture()
        val transport = fake.transport()
        fake.cacheControl = "private, no-cache"
        assertFalse(transport.supported(binding))
        fake.cacheControl = "no-store"
        for (invalid in listOf(
            "text/html", "application/json; charset=utf-16", "application/json; charset=unknown",
            "application/json; charset=utf-8; charset=utf-16",
        )) {
            fake.contentType = invalid
            assertFalse(transport.supported(binding))
        }
        fake.contentType = "application/json; charset=utf-8"
        assertTrue(transport.supported(binding))
        fake.raw = "null".encodeToByteArray()
        for (status in listOf("APPLIED", "REPLAY")) {
            fake.results = listOf(status)
            assertNull(transport.write(session, answer, epoch))
        }
    }

    @Test
    fun statusAndResultHeaderMustAgreeAndBeUnique(): Unit = runBlocking {
        val fake = Fixture()
        val transport = fake.transport()
        fake.raw = state.encodeToByteArray()
        fake.results = listOf("REPLAY")
        assertEquals(WaveAnswerStatus.REPLAY, transport.write(session, answer, epoch)?.status)
        fake.code = 409
        fake.results = listOf("CONFLICT")
        fake.raw = "null".encodeToByteArray()
        val lost = requireNotNull(transport.write(session, answer, epoch))
        assertEquals(WaveAnswerStatus.CONFLICT, lost.status)
        assertEquals("null", lost.raw)
        for ((code, headers) in listOf(
            409 to emptyList(), 409 to listOf("APPLIED"), 409 to listOf("CONFLICT", "CONFLICT"),
            200 to emptyList(), 200 to listOf("CONFLICT"), 200 to listOf("APPLIED", "REPLAY"),
            200 to listOf("applied"), 201 to listOf("APPLIED"), 307 to listOf("REPLAY"),
            401 to listOf("APPLIED"), 503 to listOf("REPLAY"),
        )) {
            fake.code = code
            fake.results = headers
            assertNull(transport.write(session, answer, epoch))
        }
        assertEquals(13, fake.sent.size)
    }

    @Test
    fun rejectWrongTargetDuplicatesDamagedUtf8AndOversizedStreams(): Unit = runBlocking {
        val fake = Fixture()
        val transport = fake.transport()
        for (text in listOf(
            state.replace(recording, UUID(1, 10).toString()),
            state.replace("running", "workout"),
            state.replace("\"revision\":1", "\"revision\":1,\"revision\":1"),
            state.replace("\"theme\":", "\"theme\":\"running\",\"theme\":"),
            state.dropLast(1), "null true", "{}",
        )) {
            fake.raw = text.encodeToByteArray()
            fake.results = emptyList()
            assertNull(transport.read(session, recording, "running"))
            fake.results = listOf("APPLIED")
            assertNull(transport.write(session, answer, epoch))
        }
        fake.results = emptyList()
        fake.raw = byteArrayOf(0xc0.toByte(), 0x80.toByte())
        assertNull(transport.read(session, recording, "running"))
        fake.raw = "null".padEnd(8192).encodeToByteArray()
        assertEquals(8192, transport.read(session, recording, "running")?.length)
        fake.raw += 32.toByte()
        assertNull(transport.read(session, recording, "running"))
        fake.length = -1
        assertNull(transport.read(session, recording, "running"))
        fake.raw = "null".encodeToByteArray()
        fake.length = 5
        assertNull(transport.read(session, recording, "running"))
    }

    @Test
    fun aChangedBindingBeforeAccessAfterAccessOrDuringSendDiscardsTheCall(): Unit = runBlocking {
        val fake = Fixture()
        val transport = fake.transport()
        fake.active = rotated
        assertFalse(transport.supported(binding))
        assertNull(transport.read(session, recording, "running"))
        assertNull(transport.write(session, answer, epoch))
        assertTrue(fake.issued.isEmpty())
        fake.active = binding
        fake.issue = {
            fake.active = rotated
            SessionAccess("test-only".encodeToByteArray(), 0)
        }
        assertNull(transport.write(session, answer, epoch))
        assertTrue(fake.sent.isEmpty())
        assertTrue(fake.issued.single().all { it.toInt() == 0 })
        fake.active = binding
        fake.issue = { SessionAccess("test-only".encodeToByteArray(), 0) }
        fake.raw = state.encodeToByteArray()
        fake.results = listOf("APPLIED")
        fake.intercept = { fake.active = rotated }
        assertNull(transport.write(session, answer, epoch))
        assertNull(transport.write(session, answer, epoch))
        assertEquals(1, fake.sent.size)
    }

    @Test
    fun unsupportedTargetOrUntrustedBaseNeverRequestsSecrets(): Unit = runBlocking {
        val fake = Fixture()
        for (base in listOf(
            "http://localhost/api/v1", "https://qa.invalid", "https://qa.invalid/other/api/v1",
            "https://other@qa.invalid/api/v1", "$api?query", "$api#fragment",
        )) assertFalse(fake.transport(base).supported(binding))
        val transport = fake.transport()
        assertNull(transport.read(session, "l:$recording", "running"))
        assertNull(transport.read(session, recording, "private playlist name"))
        assertNull(transport.read(session.copy(supported = false), recording, "running"))
        assertNull(transport.write(session.copy(supported = false), answer, epoch))
        assertNull(transport.write(session, answer.copy(answeredAtMs = 0), epoch))
        assertTrue(fake.issued.isEmpty())
        assertTrue(fake.sent.isEmpty())
    }

    @Test
    fun noAutomaticRetryNoLeakedFailureAndCancellationPropagates(): Unit = runBlocking {
        val fake = Fixture()
        val transport = fake.transport()
        fake.issue = { null }
        assertFalse(transport.supported(binding))
        fake.issue = { SessionAccess("bad\nvalue".encodeToByteArray(), 0) }
        assertFalse(transport.supported(binding))
        fake.issue = { SessionAccess("other-generation".encodeToByteArray(), 1) }
        assertFalse(transport.supported(binding))
        assertTrue(fake.sent.isEmpty())
        fake.issue = { SessionAccess("test-only".encodeToByteArray(), 0) }
        fake.intercept = { throw IOException("Synthetic private response") }
        assertNull(transport.write(session, answer, epoch))
        assertEquals(1, fake.sent.size)
        assertTrue(fake.issued.all { token -> token.all { it.toInt() == 0 } })
        fake.issue = { throw CancellationException() }
        var cancelled = false
        try {
            transport.supported(binding)
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }
}
