package app.autplay.playback

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.edit
import app.autplay.BuildConfig
import app.autplay.application.profilepairing.OriginNormalizer
import app.autplay.data.network.ServerHttpClients
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject

/** A seek notification and the interrupted loader's close may arrive in either order. */
internal object PlaybackRangeSeek {
    private class Seek(val uri: Uri) {
        @Volatile var at = SystemClock.elapsedRealtime()
    }
    @Volatile private var last: Seek? = null

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun mark(uri: Uri?) {
        val previous = last
        when {
            uri?.scheme != AndroidPlaybackSourceResolver.VAULT_SCHEME -> clear()
            previous?.uri == uri -> previous.at = SystemClock.elapsedRealtime()
            else -> last = Seek(uri)
        }
    }

    fun clear() { last = null }

    fun hold(uri: Uri, closedAt: Long): (() -> Boolean)? {
        val seek = last ?: return null
        if (seek.uri != uri || closedAt - seek.at !in -350L..1_000L) return null
        return { last === seek }
    }
}

/**
 * One non-sliding compatibility window, scoped to a verified playback identity.
 * A later probe or a real grant supersedes every outstanding confirmation. Never
 * retain the credential, recording, response or a reference to the player here.
 */
internal class LegacyPlaybackWindow(private val now: () -> Long = SystemClock::elapsedRealtime) {
    class Attempt(val reused: Boolean)
    private var scope: UUID? = null
    private var pending: Attempt? = null
    private var until = 0L
    private var confirmed = false

    @Synchronized fun begin(key: UUID?): Attempt {
        if (key != null && scope == key && confirmed && now() < until) return Attempt(true)
        clear()
        scope = key
        return Attempt(false).also { if (key != null) pending = it }
    }

    @Synchronized fun unsupported(attempt: Attempt) {
        if (pending === attempt) until = now() + 5_000L
    }

    @Synchronized fun confirm(attempt: Attempt, status: Int) {
        if (pending !== attempt) return
        pending = null
        confirmed = (status == 200 || status == 206) && now() < until
    }

    @Synchronized fun clear() {
        pending = null
        scope = null
        confirmed = false
        until = 0L
    }
}

/** Playback ranges share a player. Each transfer has its own durable intent and exact target. */
internal object VaultPlaybackAdmission {
    private const val RANGE_REOPEN_MS = 350L
    private const val SEEK_REOPEN_MS = 3_500L
    private const val TYPE = "PLAY_INSTANCE"
    private const val ROUTE = "/api/v1/account/resource-admissions"
    private val transferHttp by lazy { createClient() }
    private val legacy = LegacyPlaybackWindow()
    internal class Probe(
        val events: okhttp3.EventListener.Factory,
        val separatePool: Boolean,
        val reuseLegacy: Boolean = true,
    )
    @Volatile internal var qaProbe: Probe? = null
        set(value) {
            check(BuildConfig.DEBUG && BuildConfig.APPLICATION_ID == "app.autplay.qa")
            legacy.clear()
            field = value
        }

    // Let Android load the operation journal alongside player creation. Do not
    // read a binding, start a connection or claim a slot until the cache misses.
    fun prepareClient(context: Context) {
        operations(context)
        ServerHttpClients.playbackAdmission
    }

    private fun operations(context: Context) =
        context.getSharedPreferences("vault_playback_operations", Context.MODE_PRIVATE)

    private fun createClient() = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        // The control API may retire an idle connection between heartbeats.
        // Every replay keeps its original operation, activation and revision.
        .connectionPool(ConnectionPool(2, 3, TimeUnit.SECONDS))
        .retryOnConnectionFailure(true)
        .callTimeout(5, TimeUnit.SECONDS).build()
    private val control = ScheduledThreadPoolExecutor(2).apply { removeOnCancelPolicy = true }
    private val recordings = LinkedHashMap<Pair<String, String>, String>(128, .75f, true)
    private val active = ConcurrentHashMap<String, Session>()
    private val canonical = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    // Keep recording metadata out of the stable URI used by both Media3 caches.
    fun remember(profile: String, variant: String, recording: String?) = synchronized(recordings) {
        if (recording != null && recording.matches(canonical)) {
            recordings[profile to variant] = recording
            if (recordings.size > 256) recordings.remove(recordings.keys.first())
        }
    }

    class Rejected(val status: Int, val fromServer: Boolean = false) : IOException("VAULT_ADMISSION_HTTP_" + status)
    class Lease(val headers: Map<String, String>, private val release: (Uri?) -> Unit) : Closeable {
        private var closed = false
        override fun close() = finish(null)
        fun closeAfterPartialRead(uri: Uri) = finish(uri)

        @Synchronized private fun finish(partial: Uri?) {
            if (!closed) {
                closed = true
                release(partial)
            }
        }
    }

    enum class Purpose { DOWNLOAD_INTENT, UPLOAD_INTENT }

    private data class Transfer(val purpose: Purpose, val intent: String, val target: String)

    fun openTransfer(
        context: Context,
        profile: String,
        api: String,
        binding: String,
        token: String,
        purpose: Purpose,
        intent: String,
        target: String,
        onWait: () -> Unit = {},
    ): Lease? {
        if (!intent.matches(canonical) || !target.matches(canonical)) throw IOException("VAULT_TRANSFER_INVALID")
        return join(context, profile, api, binding, token, target, Transfer(purpose, intent, target), onWait)
    }

    fun open(context: Context, profile: String, variant: String, auth: VaultAuthorization): Lease? =
        prepareOpen(context, profile, variant, auth)?.invoke()

    internal class PreparedOpen(
        private val scope: UUID?,
        private val acquire: () -> Lease?,
    ) {
        private lateinit var attempt: LegacyPlaybackWindow.Attempt
        val reusedLegacy get() = ::attempt.isInitialized && attempt.reused

        operator fun invoke(): Lease? {
            attempt = legacy.begin(scope)
            if (attempt.reused) return null
            val lease = acquire()
            if (lease == null) legacy.unsupported(attempt) else legacy.clear()
            return lease
        }

        fun confirm(status: Int) = legacy.confirm(attempt, status)
        fun invalidate() = legacy.clear()
    }

    // Capture a known recording once. A missing recording or later LRU eviction
    // is never evidence of a legacy API.
    fun prepareOpen(
        context: Context, profile: String, variant: String, auth: VaultAuthorization, reuseLegacy: Boolean = false,
    ): PreparedOpen? {
        val recording = synchronized(recordings) { recordings[profile to variant] } ?: run {
            legacy.clear()
            return null
        }
        val api = auth.apiBaseUrl ?: throw VaultAuthorizationUnavailableException()
        val binding = auth.accountBinding ?: throw VaultAuthorizationUnavailableException()
        val scope = if (reuseLegacy && qaProbe?.reuseLegacy != false && binding.isNotBlank() &&
            !auth.streamUri.host.isNullOrBlank()
        ) {
            try {
                val origin = OriginNormalizer.normalize(api, allowUnsafeDevelopmentHttp = BuildConfig.DEBUG)
                val stream = OriginNormalizer.normalize("${auth.streamUri.scheme}://${auth.streamUri.encodedAuthority}",
                    allowUnsafeDevelopmentHttp = BuildConfig.DEBUG)
                UUID.nameUUIDFromBytes(listOf(profile, origin, stream, binding, auth.generation).joinToString("\n").toByteArray())
            } catch (_: IllegalArgumentException) {
                null
            }
        } else null
        return PreparedOpen(scope) { join(context, profile, api, binding, auth.accessToken, recording, null) {} }
    }

    fun hasRecording(profile: String, variant: String): Boolean =
        synchronized(recordings) { recordings.containsKey(profile to variant) }

    private class LegacyPlayback : IOException()

    private fun join(
        context: Context,
        profile: String,
        api: String,
        binding: String,
        token: String,
        recording: String,
        transfer: Transfer?,
        onWait: () -> Unit,
    ): Lease? {
        val origin = try {
            OriginNormalizer.normalize(api, allowUnsafeDevelopmentHttp = BuildConfig.DEBUG)
        } catch (_: IllegalArgumentException) {
            throw VaultAuthorizationUnavailableException()
        }
        val identity = listOfNotNull(profile, origin, binding, transfer?.purpose?.name, transfer?.intent, transfer?.target)
        val key = UUID.nameUUIDFromBytes(identity.joinToString("\n").toByteArray()).toString()
        val prefs = operations(context)
        while (true) {
            val current = active.getOrPut(key) { Session(key, origin + ROUTE, prefs, token, transfer) }
            // Never make another profile wait for this account's capacity or network.
            synchronized(current) {
                if (active[key] === current) {
                    try {
                        val headers = current.join(recording, token, onWait)
                        return Lease(headers) { partial ->
                            synchronized(current) { current.leave(recording, partial) }
                        }
                    } catch (error: Exception) {
                        if (current.empty) current.releaseWhenIdle(cancel = true)
                        when (error) {
                            is LegacyPlayback -> return null
                            is Rejected -> if (transfer != null && error.status == 404 && !current.acquired) return null else throw error
                            is java.util.concurrent.CancellationException -> throw error
                            is InterruptedIOException -> throw error
                            is VaultAuthorizationTransportException -> throw error
                            is IOException -> throw VaultAuthorizationTransportException(error)
                            else -> throw IOException("VAULT_ADMISSION_INVALID")
                        }
                    }
                }
            }
        }
    }

    private fun envelope() = JSONObject().put("contract_version", "v1").put("schema_version", 1)

    private class Session(
        private val key: String,
        private val url: String,
        private val prefs: SharedPreferences,
        private var token: String,
        private val transfer: Transfer?,
    ) {
        private val kind = if (transfer == null) "PLAYBACK" else "TRANSFER"
        private val type = transfer?.purpose?.name ?: TYPE
        private val resource = transfer?.intent ?: prefs.getString("player-" + key, null) ?: UUID.randomUUID().toString()
        private var operation = prefs.getString(key, null) ?: UUID.randomUUID().toString()
        private var activation: String? = null
        private var generation = 0L
        private var revision = 0L
        private var waiting: String? = null
        private var attached = emptyList<String>()
        private val readers = linkedMapOf<String, Int>()
        private var renewal: ScheduledFuture<*>? = null
        private var idleRelease: ScheduledFuture<*>? = null
        private var idleRevision = 0L
        val empty get() = readers.isEmpty()
        val acquired get() = activation != null || waiting != null

        private fun request(suffix: String, body: JSONObject?): JSONObject {
            val builder = Request.Builder().url(url + suffix)
                .header("Authorization", "Bearer " + token)
                .header("Cache-Control", "no-store")
            if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
            val probe = qaProbe
            val http = if (transfer != null || probe?.separatePool == true) transferHttp
                else ServerHttpClients.playbackAdmission
            val client = probe?.let { http.newBuilder().eventListenerFactory(it.events).build() } ?: http
            val call = client.newCall(builder.build())
            val started = System.nanoTime()
            val deadline = call.timeout().timeoutNanos()
            try {
                return call.execute().use { response ->
                    if (response.code != 200) throw Rejected(response.code, fromServer = true)
                    // A supported endpoint always takes precedence over an old 404.
                    legacy.clear()
                    parseResponse(response)
                }
            } catch (error: InterruptedIOException) {
                // This synchronous call is private. OkHttp cancels it at its total
                // deadline. A loader cancellation or WAITING poll is not a timeout.
                if (transfer == null && waiting == null && (suffix.isEmpty() || suffix.endsWith("/attachments")) &&
                    !Thread.currentThread().isInterrupted && error.cause !is InterruptedException &&
                    call.isCanceled() && deadline > 0 && System.nanoTime() - started >= deadline
                ) throw VaultAuthorizationTransportException(error)
                throw error
            }
        }

        private fun parseResponse(response: okhttp3.Response): JSONObject {
            val source = response.body.source()
            if (source.request(16385)) throw IOException("VAULT_ADMISSION_OVERSIZE")
            val reply = try { JSONObject(source.readUtf8()) } catch (_: JSONException) {
                throw IOException("VAULT_ADMISSION_INVALID")
            }
            if (reply.optString("contract_version") != "v1" || reply.optInt("schema_version") != 1 ||
                reply.optString("operation_id") != operation || reply.optString("resource_id") != resource ||
                reply.optString("kind") != kind || reply.optString("resource_type") != type ||
                (transfer != null && reply.optString("target_id") != transfer.target)
            ) throw IOException("VAULT_ADMISSION_MISMATCH")
            return reply
        }

        private fun acquire(): JSONObject {
            // Retain only replay identities. A lost response must not enqueue a second operation.
            val edit = prefs.edit().putString(key, operation)
            if (transfer == null) edit.putString("player-" + key, resource)
            if (!edit.commit()) throw IOException("VAULT_ADMISSION_NOT_SAVED")
            val body = envelope().put("operation_id", operation).put("kind", kind)
                .put("resource_type", type).put("resource_id", resource)
            if (transfer != null) body.put("target_id", transfer.target)
            return request("", body)
        }

        private fun accept(reply: JSONObject) {
            val id = reply.optString("activation_id")
            val number = reply.optLong("generation")
            if (reply.optString("state") != "ACTIVE" || !id.matches(canonical) || number <= 0 ||
                (activation != null && (activation != id || generation != number))
            ) throw IOException("VAULT_ADMISSION_STALE")
            waiting = null
            activation = id
            generation = number
            revision = reply.optLong("attachment_revision")
        }

        private fun start(onWait: () -> Unit) {
            var reply = try {
                acquire()
            } catch (error: Rejected) {
                // A missing attachment, poll or replacement after RELEASED is never legacy.
                if (transfer == null && !acquired && error.fromServer && error.status == 404) throw LegacyPlayback()
                throw error
            }
            if (reply.optString("state") == "RELEASED") {
                operation = UUID.randomUUID().toString()
                reply = acquire()
            }
            while (reply.optString("state") == "WAITING") {
                waiting = reply.getString("operation_sha256")
                try {
                    Thread.sleep(reply.optLong("retry_after_seconds", 1).coerceIn(1, 5) * 1000)
                } catch (_: InterruptedException) {
                    throw InterruptedIOException("VAULT_ADMISSION_CANCELLED")
                }
                onWait()
                reply = request("/" + operation, null)
            }
            accept(reply)
        }

        private fun fence() = envelope().put("activation_id", activation).put("generation", generation)

        fun join(recording: String, access: String, onWait: () -> Unit): Map<String, String> {
            idleRevision++
            idleRelease?.cancel(false)
            token = access
            if (activation == null) start(onWait)
            if (transfer == null && recording !in readers) {
                if (readers.size >= 2) throw Rejected(503)
                val need = readers.keys.toList() + recording
                if (attached != need) {
                    val reply = request("/" + operation + "/attachments",
                        fence().put("expected_attachment_revision", revision)
                            .put("current_recording_id", need.first())
                            .put("next_recording_id", need.getOrNull(1) ?: JSONObject.NULL))
                    accept(reply)
                    attached = need
                }
            }
            if (renewal == null) {
                renewal = control.scheduleWithFixedDelay({
                    synchronized(this) {
                        if (active[key] === this && !empty) {
                            try {
                                accept(request("/" + operation + "/renew", fence()))
                            } catch (_: IOException) {
                                // Stream enforces its own deadline. Never invent a successor fence.
                            }
                        }
                    }
                }, 10, 10, TimeUnit.SECONDS)
            }
            readers[recording] = (readers[recording] ?: 0) + 1
            return mapOf(
                "AutPlay-Operation-ID" to operation,
                "AutPlay-Resource-Type" to type,
                "AutPlay-Activation-ID" to requireNotNull(activation),
                "AutPlay-Generation" to generation.toString(),
            )
        }

        fun leave(recording: String, partial: Uri?) {
            val count = readers.getValue(recording)
            if (count > 1) readers[recording] = count - 1 else readers.remove(recording)
            if (empty) releaseWhenIdle(cancel = false, partial = partial)
        }

        // Media3 may close a source from an already interrupted loader thread.
        // Complete the network release independently, or reuse the same grant if
        // another range has opened in the meantime. Never release a successor.
        fun releaseWhenIdle(cancel: Boolean, partial: Uri? = null) {
            // A seek closes the old byte range before opening the next one.
            // Avoid queuing behind our own draining permit during this short gap.
            val captured = ++idleRevision
            val closedAt = SystemClock.elapsedRealtime()
            var holding: (() -> Boolean)? = null
            fun checkIdle() {
                synchronized(this) {
                    if (active[key] === this && empty && captured == idleRevision) {
                        // Only a seek interrupting this range gets extra time. Neither another
                        // seek nor a cached read can move the deadline or renew an idle lease.
                        val remaining = SEEK_REOPEN_MS - (SystemClock.elapsedRealtime() - closedAt)
                        if (partial != null && transfer == null && remaining > 0) {
                            if (holding == null) holding = PlaybackRangeSeek.hold(partial, closedAt)
                            if (holding?.invoke() == true) {
                                idleRelease = control.schedule(
                                    ::checkIdle, minOf(remaining, RANGE_REOPEN_MS), TimeUnit.MILLISECONDS,
                                )
                                return
                            }
                        }
                        try {
                            finish(cancel)
                        } finally {
                            active.remove(key, this)
                        }
                    }
                }
            }
            val delay = if (cancel || transfer != null) 0L else RANGE_REOPEN_MS
            idleRelease = control.schedule(::checkIdle, delay, TimeUnit.MILLISECONDS)
        }

        private fun release(body: JSONObject): JSONObject {
            val path = "/" + operation + "/release"
            return try {
                request(path, body)
            } catch (error: IOException) {
                if (error is Rejected && error.status !in listOf(408, 502, 503, 504)) throw error
                // The response may be lost after commit. Repeat only this exact release.
                request(path, body)
            }
        }

        private fun finish(cancel: Boolean) {
            renewal?.cancel(false)
            if (!acquired) return
            try {
                val result = try {
                    val body = if (activation == null) envelope().put("operation_sha256", waiting) else fence()
                    release(body.put("reason", if (cancel) "CANCEL" else "COMPLETE"))
                } catch (error: Rejected) {
                    if (error.status != 409 || activation != null) throw error
                    // A queued request may have been promoted concurrently with cancellation.
                    accept(request("/" + operation, null))
                    release(fence().put("reason", "CANCEL"))
                }
                // start() can replace a released operation if the process exits before the disk write.
                if (result.optString("state") == "RELEASED") prefs.edit { remove(key) }
            } catch (_: IOException) {
                // Keep the replay identity until the next acquire resolves the uncertain release.
            }
        }
    }
}
