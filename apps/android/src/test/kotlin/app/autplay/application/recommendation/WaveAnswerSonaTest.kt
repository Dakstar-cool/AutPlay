package app.autplay.application.recommendation

import app.autplay.BuildConfig
import app.autplay.data.local.entity.WaveFit
import app.autplay.data.network.OkHttpWaveAnswerTransport
import app.autplay.data.security.SessionAccess
import app.autplay.domain.DeviceId
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Explicit integration run only. Real Android serializer, state machine and OkHttp requests
 * against Sona's ASGI app, Bearer checks and disposable PostgreSQL. No API sockets or DNS.
 */
class WaveAnswerSonaTest {
    private val sona = UUID.randomUUID()
    private val theme = "running"

    private class Peer(server: File) : Closeable {
        private val python = listOf(".venv/Scripts/python.exe", ".venv/bin/python")
            .map { File(server, it) }.first { it.isFile }
        private val child = ProcessBuilder(
            python.absolutePath, "-u", "-m", "pytest", "-q", "-s", "--tb=short",
            "tests/postgresql/wave_answers_bridge.py",
        ).directory(server).redirectErrorStream(true).apply {
            environment().keys.removeAll { it.startsWith("AUTPLAY_") && it != "AUTPLAY_TEST_DATABASE_URL" }
        }.start()
        private val input = child.inputStream.bufferedReader(Charsets.UTF_8)
        private val output = child.outputStream.bufferedWriter(Charsets.UTF_8)
        private var loseReply = false
        var lastCode = 0
            private set

        @Synchronized fun exchange(command: JsonElement? = null): JsonObject {
            if (command != null) {
                output.write(command.toString())
                output.newLine()
                output.flush()
            }
            while (true) {
                // Keep pytest output and synthetic credentials out of Android test reports.
                val line = input.readLine() ?: throw IOException("Sona fixture closed before reply")
                if (line.startsWith("WAVE ")) return Json.parseToJsonElement(line.drop(5)).jsonObject
            }
        }

        fun loseNextReply() { loseReply = true }

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.host == "127.0.0.1" && request.url.query == null)
            val reply = exchange(buildJsonObject {
                put("path", request.url.encodedPath)
                put("method", request.method)
                putJsonObject("headers") {
                    for ((name, value) in request.headers) put(name, value)
                    request.body?.contentType()?.let { put("Content-Type", it.toString()) }
                }
                request.body?.let { body -> put("body", Buffer().also { body.writeTo(it) }.readUtf8()) }
            })
            lastCode = reply.getValue("code").jsonPrimitive.int
            if (loseReply) {
                loseReply = false
                throw IOException("Synthetic lost acknowledgement")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(lastCode).message("QA")
                .apply {
                    for ((key, value) in reply.getValue("headers").jsonObject) header(key, value.jsonPrimitive.content)
                }
                .body(reply.getValue("body").jsonPrimitive.content.toResponseBody()).build()
        }.build()

        override fun close() {
            output.close()
            try {
                check(child.waitFor(45, TimeUnit.SECONDS) && child.exitValue() == 0) { "Sona fixture failed" }
            } finally {
                input.close()
                if (child.isAlive) child.destroy()
            }
        }
    }

    private inner class Phone(peer: Peer, private val data: JsonObject, val recording: String) {
        private fun value(key: String) = data.getValue(key).jsonPrimitive.content
        val binding = WaveAnswerBinding(
            UUID.randomUUID(), UUID.fromString(value("owner")), sona, UUID.randomUUID(),
            DeviceId(value("device")), 1, value("session"), 0, value("session"),
        )
        val session = WaveAnswerSession(binding, true)
        val epoch = value("epoch")
        val transport = OkHttpWaveAnswerTransport(
            "https://127.0.0.1/api/v1", { binding },
            { SessionAccess(value("access").encodeToByteArray(), 0) }, peer.client,
        )
        var sync = WaveAnswerSync(binding, recording, theme)

        fun edit(choice: WaveFit?) {
            assertTrue(sync.edit(binding, UUID.randomUUID().toString(), choice, 5000,
                choice?.let { 1000L }, choice?.let { 8 }))
        }

        suspend fun post(): WaveAnswerStatus? {
            val request = requireNotNull(sync.begin(session))
            val reply = transport.write(session, request, epoch) ?: return null
            assertTrue(sync.finish(session, session, request, reply.status, reply.raw))
            return reply.status
        }

        suspend fun pull(): WaveAnswerState {
            val page = requireNotNull(transport.page(session, 0))
            assertNull(page.next)
            val state = page.states.single()
            assertTrue(sync.receive(session, session, WaveAnswerWire.encodeState(state)))
            return state
        }
    }

    @Test(timeout = 180_000)
    fun twoClientsAndAnUnrelatedProfile(): Unit = runBlocking {
        assumeTrue(System.getenv("AUTPLAY_WAVE_ANSWERS_TEST") == "1")
        if (BuildConfig.APPLICATION_ID == "app.autplay") assertFalse(WaveQuestions.pilot)
        check(System.getenv("AUTPLAY_TEST_DATABASE_URL")?.matches(
            Regex("""postgresql\+psycopg://autplay:[a-zA-Z0-9_-]+@127\.0\.0\.1:[0-9]+/autplay""")
        ) == true)
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "server/tests/postgresql/wave_answers_bridge.py").isFile }
        Peer(File(root, "server")).use { peer ->
            val fixture = peer.exchange()
            val recording = fixture.getValue("recording").jsonPrimitive.content
            fun phone(name: String) = Phone(peer, fixture.getValue(name).jsonObject, recording)
            val a = phone("one")
            val b = phone("two")
            val other = phone("other")
            for (p in listOf(a, b, other)) assertTrue(p.transport.supported(p.binding))
            assertEquals("null", b.transport.read(b.session, recording, theme))

            a.edit(WaveFit.STRONG)
            b.edit(WaveFit.NO)
            val first = requireNotNull(a.sync.current(a.binding))
            peer.loseNextReply()
            assertNull(a.post())
            assertEquals(200, peer.lastCode)
            val saved = requireNotNull(a.sync.snapshot(a.binding))
            assertNull(WaveAnswerSync.restore(other.binding, recording, theme, saved))
            assertNull(WaveAnswerSync.restore(b.binding, recording, theme, saved))
            a.sync = requireNotNull(WaveAnswerSync.restore(a.binding, recording, theme, saved))
            assertEquals(first, a.sync.begin(a.session))
            assertEquals(WaveAnswerStatus.REPLAY, a.post())
            assertEquals(WaveAnswerStatus.CONFLICT, b.post())
            assertEquals(first, b.sync.conflict(b.binding)?.mutation)
            assertNull(b.sync.begin(b.session))
            assertFalse(b.sync.acceptRemote(b.binding, 2))
            val pair = WaveAnswerConflict(
                requireNotNull(b.sync.current(b.binding)), requireNotNull(b.sync.conflict(b.binding)),
            )
            for (action in listOf(WaveConflictAction.SHOW, WaveConflictAction.KEEP_LOCAL)) {
                val read = requireNotNull(b.transport.read(b.session, recording, theme))
                assertTrue(b.sync.review(b.session, pair, action, read))
            }
            assertNotEquals(pair.local.eventId, b.sync.current(b.binding)?.eventId)
            assertEquals(WaveAnswerStatus.APPLIED, b.post())
            assertEquals(2L, a.pull().revision)
            assertEquals(WaveFit.NO, a.sync.current(a.binding)?.choice)
            assertTrue(requireNotNull(other.transport.page(other.session, 0)).states.isEmpty())
            assertNull(other.transport.read(other.session, recording, theme))
            assertEquals(403, peer.lastCode)

            a.edit(null)
            peer.loseNextReply()
            assertNull(a.post())
            assertNull(b.pull().mutation.choice)
            peer.exchange(JsonPrimitive("exclude"))
            assertNull(a.post())
            assertEquals(403, peer.lastCode)
            assertTrue(a.sync.hasPending(a.binding))
            assertTrue(requireNotNull(b.transport.page(b.session, 0)).states.isEmpty())
            assertNull(b.transport.read(b.session, recording, theme))
            assertEquals(403, peer.lastCode)
            peer.exchange(JsonPrimitive("logout"))
            assertFalse(b.transport.supported(b.binding))
            assertEquals(401, peer.lastCode)
            b.edit(WaveFit.UNSURE)
            assertEquals(WaveFit.UNSURE, b.sync.current(b.binding)?.choice)

            val epoch = peer.exchange(JsonPrimitive("reset")).getValue("epoch").jsonPrimitive.content
            assertNotEquals(a.epoch, epoch)
            assertNull(a.post())
            assertEquals(403, peer.lastCode)
            assertEquals("null", a.transport.read(a.session, recording, theme))
            assertTrue(requireNotNull(a.transport.page(a.session, 0)).states.isEmpty())
        }
    }
}
