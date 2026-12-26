package app.autplay.data.network

import app.autplay.application.profilepairing.OriginNormalizer
import app.autplay.application.recommendation.WaveAnswerBinding
import app.autplay.application.recommendation.WaveAnswerMutation
import app.autplay.application.recommendation.WaveAnswerSession
import app.autplay.application.recommendation.WaveAnswerState
import app.autplay.application.recommendation.WaveAnswerStatus
import app.autplay.application.recommendation.WaveAnswerWire
import app.autplay.application.recommendation.canonicalWaveId
import app.autplay.application.recommendation.validWaveTarget
import app.autplay.application.selfpairing.SelfPairingJson
import app.autplay.data.security.SessionAccess
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.erdtman.jcs.JsonCanonicalizer

internal data class WaveAnswerPage(val states: List<WaveAnswerState>, val next: Int?) {
    override fun toString() = "WaveAnswerPage(<redacted>)"
}

internal data class WaveAnswerReply(val status: WaveAnswerStatus, val raw: String) {
    override fun toString() = "WaveAnswerReply(<redacted>)"
}

internal interface WaveAnswerTransport {
    suspend fun supported(binding: WaveAnswerBinding): Boolean

    suspend fun page(session: WaveAnswerSession, offset: Int): WaveAnswerPage?

    /** A valid absent remote value is the JSON string "null". A failed exchange returns Kotlin null. */
    suspend fun read(session: WaveAnswerSession, serverRecordingId: String, theme: String): String?

    suspend fun write(
        session: WaveAnswerSession, mutation: WaveAnswerMutation, journalEpoch: String,
    ): WaveAnswerReply?
}

/**
 * The caller resolves the verified HTTPS origin, binding and short-lived bearer from the same
 * M5 profile. No refresh or replay here. The owner of the durable outbox decides when to retry.
 */
internal class OkHttpWaveAnswerTransport(
    apiBaseUrl: String,
    private val current: suspend () -> WaveAnswerBinding?,
    private val access: suspend (WaveAnswerBinding) -> SessionAccess?,
    client: OkHttpClient = OkHttpClient(),
) : WaveAnswerTransport {
    private val endpoint = try {
        val origin = apiBaseUrl.removeSuffix("/api/v1")
        if (origin != apiBaseUrl && OriginNormalizer.normalize(origin) == origin) {
            "$apiBaseUrl/wave-answers/v1"
        } else null
    } catch (_: IllegalArgumentException) {
        null
    }

    private val http = client.newBuilder()
        .followRedirects(false).followSslRedirects(false)
        .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .retryOnConnectionFailure(false).cookieJar(CookieJar.NO_COOKIES).cache(null)
        .callTimeout(20, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            // OkHttp can follow a 503 with Retry-After: 0 even when connection retries are off.
            val request = chain.request()
            val first = request.tag(AtomicBoolean::class.java)?.compareAndSet(false, true) == true
            if (!first) throw IOException("WAVE_ANSWER_RETRY_DENIED")
            chain.proceed(request)
        }.build()

    override suspend fun supported(binding: WaveAnswerBinding): Boolean =
        exchange(binding, "", null) { response, bytes ->
            response.code == 200 && response.headers(RESULT).isEmpty() &&
                SelfPairingJson.parse(bytes) == buildJsonObject { put("version", 1) }
        } == true

    override suspend fun page(session: WaveAnswerSession, offset: Int): WaveAnswerPage? {
        if (!session.supported || offset !in 0..(Int.MAX_VALUE - 8)) return null
        val body = buildJsonObject { put("offset", offset) }.toString().encodeToByteArray()
        return exchange(session.binding, "/page", body) { response, bytes ->
            require(response.code == 200 && response.headers(RESULT).isEmpty())
            val raw = bytes.decodeToString(throwOnInvalidSequence = true)
            // Bound the page, states array, individual state and mutation before recursive parsing.
            var depth = 0
            var quoted = false
            var escaped = false
            for (c in raw) {
                if (escaped) escaped = false
                else if (quoted && c == '\\') escaped = true
                else if (c == '"') quoted = !quoted
                else if (!quoted) when (c) {
                    '{', '[' -> require(++depth <= 4)
                    '}', ']' -> require(--depth >= 0)
                }
            }
            require(!quoted && depth == 0)
            JsonCanonicalizer(raw) // Reject duplicate keys. Parse the original lexical integers below.
            val root = Json.parseToJsonElement(raw).jsonObject
            require(root.keys == setOf("states", "next"))
            val items = root.getValue("states").jsonArray
            require(items.size <= 8)
            val states = items.map { requireNotNull(WaveAnswerWire.decodeState(it.toString())) }
            require(states.map { it.mutation.recordingId to it.mutation.theme }.toSet().size == states.size)
            val cursor = root.getValue("next")
            val next = if (cursor === JsonNull) null else {
                // Offset advances over source rows, including rows hidden by the current taste policy.
                require(cursor == JsonPrimitive(offset + 8))
                offset + 8
            }
            WaveAnswerPage(states, next)
        }
    }

    override suspend fun read(session: WaveAnswerSession, serverRecordingId: String, theme: String): String? {
        if (!session.supported || !validWaveTarget(serverRecordingId, theme)) return null
        val body = buildJsonObject {
            put("recording_id", serverRecordingId)
            put("theme", theme)
        }
        return exchange(session.binding, "/read", body.toString().encodeToByteArray()) { response, bytes ->
            require(response.code == 200 && response.headers(RESULT).isEmpty())
            state(bytes, serverRecordingId, theme)
        }
    }

    override suspend fun write(
        session: WaveAnswerSession, mutation: WaveAnswerMutation, journalEpoch: String,
    ): WaveAnswerReply? {
        if (!session.supported || !mutation.validClock || !canonicalWaveId(journalEpoch)) return null
        val body = WaveAnswerWire.encodeMutation(mutation).encodeToByteArray()
        return exchange(session.binding, "/write", body, journalEpoch) { response, bytes ->
            val status = when (response.code to response.headers(RESULT).singleOrNull()) {
                200 to "APPLIED" -> WaveAnswerStatus.APPLIED
                200 to "REPLAY" -> WaveAnswerStatus.REPLAY
                409 to "CONFLICT" -> WaveAnswerStatus.CONFLICT
                else -> throw IOException("WAVE_ANSWER_UNAVAILABLE")
            }
            WaveAnswerReply(status, state(bytes, mutation.recordingId, mutation.theme))
        }
    }

    private suspend fun <T> exchange(
        binding: WaveAnswerBinding, path: String, body: ByteArray?, journalEpoch: String? = null,
        parse: (Response, ByteArray) -> T,
    ): T? {
        try {
            val base = endpoint ?: return null
            require((path == "/write") == (journalEpoch != null))
            if (body != null && body.size !in 1..LIMIT) return null
            if (current() != binding) return null
            val request = (access(binding) ?: return null).use { bearer ->
                if (bearer.generation != binding.sessionGeneration) return null
                if (bearer.token.size !in 1..4096 || bearer.token.any { it.toInt() !in 33..126 }) return null
                Request.Builder().url(base + path)
                    .tag(AtomicBoolean::class.java, AtomicBoolean(false))
                    .header("Authorization", "Bearer " + bearer.token.toString(Charsets.US_ASCII))
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-store")
                    .header("Pragma", "no-cache")
                    .apply {
                        if (journalEpoch != null) header("AutPlay-Journal-Epoch", journalEpoch)
                        if (body != null) post(body.toRequestBody(JSON))
                    }
                    .build()
            }
            if (current() != binding) return null
            currentCoroutineContext().ensureActive()
            // readCancellable consumes the body on OkHttp's asynchronous callback thread.
            val result = http.newCall(request).readCancellable { response ->
                require(response.priorResponse == null && response.request.url == request.url)
                val size = response.body.contentLength()
                require(size == -1L || size in 1L..LIMIT.toLong())
                val source = response.body.source()
                require(!source.request(LIMIT.toLong() + 1))
                val bytes = source.readByteArray()
                try {
                    require(bytes.isNotEmpty() && (size == -1L || size == bytes.size.toLong()))
                    parse(response, bytes)
                } finally {
                    bytes.fill(0)
                }
            }
            return if (current() == binding) result else null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // HTTP and JSON errors can contain private payload fragments or credentials.
            currentCoroutineContext().ensureActive()
            return null
        } finally {
            body?.fill(0)
        }
    }

    private fun state(bytes: ByteArray, recordingId: String, theme: String): String {
        val raw = bytes.decodeToString(throwOnInvalidSequence = true)
        WaveAnswerWire.decodeState(raw)?.let {
            require(it.mutation.recordingId == recordingId && it.mutation.theme == theme)
        }
        return raw
    }

    private companion object {
        const val LIMIT = 8192
        const val RESULT = "AutPlay-Wave-Result"
        val JSON = "application/json".toMediaType()
    }
}
