package app.autplay.data.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import app.autplay.BuildConfig
import app.autplay.application.accountrecovery.accountDeletionVetoes
import app.autplay.application.profilepairing.OriginNormalizer
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private fun anonymousOwner(origin: String, account: String?) = failureOwner("before", origin, account.orEmpty())

internal fun NonSecretSettings.networkOwner(): String? {
    val profile = activeServerProfileId ?: return null
    val binding = m5Binding ?: return null
    val account = activeUserId ?: return null
    val origin = serverBaseUrl ?: return null
    if (accountSignedOut || m5TrustEvidence == null || deviceId == null ||
        (portableAccountId != null && portableAccountId != account.value)) return null
    return failureOwner("active", origin, binding.serverInstanceId, binding.identityThumbprintSha256,
        binding.identityEpoch.toString(), profile.value, account.value, binding.bindingCommitId)
}

private data class Routing(val origin: String?, val owner: String?, val localAccount: String?, val unbound: Boolean)

private fun tokenDigest(token: String): ByteArray {
    val material = token.toByteArray()
    return try { MessageDigest.getInstance("SHA-256").digest(material) } finally { material.fill(0) }
}

/** Only the existing, successful session is used. Diagnostics never start an authentication or rotation. */
internal class SonaFailureSender(
    private val settings: NonSecretSettingsStore,
    private val credentials: CredentialStore,
    private val post: suspend (String, String, String) -> Int = ::postFailures,
) {
    suspend fun flush(queue: SonaFailureQueue, owner: String, proof: ByteArray) {
        if (queue.isEmpty) return
        val current = settings.settings.first()
        if (current.networkOwner() != owner) return
        val origin = current.serverBaseUrl ?: return
        if (OriginNormalizer.normalize(origin) != origin) return
        val profile = current.activeServerProfileId ?: return
        val binding = current.m5Binding ?: return
        val material = credentials.read(profile) ?: return
        val envelope = try { SessionCredentialEnvelopeCodec.decode(material) } finally { material.fill(0) }
        if (envelope.refreshPending || envelope.bindingCommitId != binding.bindingCommitId ||
            envelope.sessionFamilyId != binding.sessionFamilyId || envelope.sessionId != binding.sessionId ||
            envelope.sessionGeneration != binding.sessionGeneration ||
            !MessageDigest.isEqual(tokenDigest(envelope.accessToken), proof) ||
            credentials.accountDeletionVetoes(profile, binding.bindingCommitId)) return
        val batch = queue.batch(owner, setOf(anonymousOwner(origin, null), anonymousOwner(origin, current.activeUserId?.value))) ?: return
        val latest = settings.settings.first()
        if (latest.networkOwner() != owner || latest.m5Binding != binding) return
        queue.finish(batch, post(origin, envelope.accessToken, batch.json))
    }
}

// This private client has no application API interceptor, cookies, redirect, or bearer refresh path.
private val uploadClient by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(6, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val first = chain.request().tag(AtomicBoolean::class.java)?.compareAndSet(false, true) == true
            if (!first) throw IOException("DIAGNOSTICS_RETRY_DENIED")
            chain.proceed(chain.request())
        }.build()
}

internal suspend fun postFailures(origin: String, token: String, json: String): Int {
    val request = Request.Builder().url(origin + DIAGNOSTICS_PATH)
        .tag(AtomicBoolean::class.java, AtomicBoolean())
        .header("Authorization", "Bearer $token")
        .header(ANDROID_VERSION_HEADER, requireNotNull(androidVersion))
        .header("Cache-Control", "no-store")
        .post(json.toRequestBody("application/json".toMediaType()))
        .build()
    return uploadClient.newCall(request).readCancellable { it.code }
}

/** Fixed-size mailbox keeps disk, Keystore, and reporting I/O off OkHttp and UI threads. */
@SuppressLint("UseKtx") // An upload requires a confirmed durable batch before dispatch.
internal class SonaNetworkRelay private constructor(
    context: Context,
    settings: NonSecretSettingsStore,
) {
    private val connectivity by lazy { context.getSystemService(ConnectivityManager::class.java) }
    // Failure to open the optional queue must not terminate the playback/application process.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> })
    private val routing = settings.settings.map {
        Routing(it.serverBaseUrl, it.networkOwner(), it.portableAccountId,
            it.activeServerProfileId == null && it.m5Binding == null)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private sealed interface Observation {
        data class Failed(val owner: String, val minute: Long, val stage: SonaStage, val reason: SonaFailure) : Observation
        data class Connected(val owner: String, val proof: ByteArray) : Observation
    }

    private val events = Channel<Observation>(64)

    init {
        scope.launch {
            val preferences = context.getSharedPreferences("sona_network_failures", Context.MODE_PRIVATE)
            val queue = SonaFailureQueue({ preferences.getString("queue", null) }, { encoded ->
                check(preferences.edit().putString("queue", encoded).commit())
            })
            val sender = SonaFailureSender(settings, AndroidKeystoreCredentialStore(context))
            var lastAttempt: Long? = null
            for (event in events) {
                try {
                    when (event) {
                        is Observation.Failed -> queue.record(event.owner, event.minute, requireNotNull(androidVersion), event.stage, event.reason)
                        is Observation.Connected -> {
                            if (queue.isEmpty) continue
                            val now = System.nanoTime()
                            if (lastAttempt != null && now - lastAttempt < TimeUnit.MINUTES.toNanos(1)) continue
                            lastAttempt = now
                            sender.flush(queue, event.owner, event.proof)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A later successful API call can retry the same immutable batch.
                }
            }
        }
    }

    fun listener(call: Call): EventListener {
        val request = call.request()
        if (!request.url.isHttps) return EventListener.NONE
        val stage = request.sonaStage() ?: return EventListener.NONE
        val route = routing.value ?: return EventListener.NONE
        val origin = request.url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().dropLast(1)
        val owner = when {
            route.owner != null && route.origin == origin -> route.owner
            route.unbound && request.header("Authorization") == null -> anonymousOwner(origin, route.localAccount)
            else -> return EventListener.NONE
        }
        return SonaCallListener(stage, owner, this)
    }

    fun failed(owner: String, stage: SonaStage, error: IOException) {
        val offline = runCatching { connectivity?.activeNetwork == null }.getOrDefault(false)
        events.trySend(Observation.Failed(owner, System.currentTimeMillis() / 60_000L, stage, networkFailure(error, offline)))
    }

    fun connected(owner: String, authorization: String?) {
        if (authorization == null || !authorization.startsWith("Bearer ")) return
        events.trySend(Observation.Connected(owner, tokenDigest(authorization.removePrefix("Bearer "))))
    }

    companion object {
        @Volatile private var instance: SonaNetworkRelay? = null

        fun install(context: Context, settings: NonSecretSettingsStore) {
            if (androidVersion != null && instance == null) synchronized(this) {
                if (instance == null) instance = SonaNetworkRelay(context.applicationContext, settings)
            }
        }

        fun forCall(call: Call): EventListener {
            val listener = instance?.listener(call) ?: return EventListener.NONE
            if (BuildConfig.DEBUG && BuildConfig.APPLICATION_ID.startsWith("app.autplay.qa")) {
                call.request().timingOperation()?.let { return listener + SonaCallTiming(it) }
            }
            return listener
        }
    }
}
