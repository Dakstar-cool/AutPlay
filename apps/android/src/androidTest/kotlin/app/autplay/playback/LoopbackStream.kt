package app.autplay.playback

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.domain.ServerProfileId
import java.io.Closeable
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject

/** Separate disposable API and Stream endpoints. No reads from the user's profile. */
@UnstableApi
internal class LoopbackStream(private val delayMs: Long = 0) : Closeable {
    private fun id() = UUID.randomUUID().toString()
    private val journal = "qa-stream-" + id()
    private val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            super.getSharedPreferences(journal, mode)
    }
    private val profile = id()
    private val binding = id()
    private val activation = id()
    private val api = MockWebServer()
    val stream = MockWebServer()
    private val variants = List(2) { id().also { VaultPlaybackAdmission.remember(profile, it, id()) } }
    val uris = variants.map { Uri.parse("autplay-vault://$profile/audio-variants/$it") }
    val starts = AtomicInteger()
    val attachments = AtomicInteger()
    val releases = AtomicInteger()
    var beforeAttach: () -> Unit = {}
    @Volatile var status = 200
    @Volatile var firstGrantDelayMs = 0L
    @Volatile var replayedFirstGrant = false
    @Volatile var stallFirstTlsPort: Int? = null
    @Volatile var generation = 1L
    @Volatile private var operation = ""
    @Volatile private var player = ""

    init {
        val address = InetAddress.getByName("127.0.0.1")
        val pcm = ByteBuffer.allocate(44 + 16_000 * 120).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(capacity() - 8).put("WAVEfmt ".toByteArray()).putInt(16)
            putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(capacity() - 44)
            repeat(8_000 * 120) { putShort(if (it % 20 < 10) 120 else -120) }
        }.array()
        stream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = audioResponse(request, pcm)
        }
        api.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                val path = request.path.orEmpty()
                var responseDelay = delayMs
                when {
                    path.endsWith("resource-admissions") -> {
                        val attempt = starts.incrementAndGet()
                        if (status != 200) return MockResponse().setResponseCode(status)
                            .setHeadersDelay(delayMs, TimeUnit.MILLISECONDS)
                        if (attempt == 1 && firstGrantDelayMs > 0) responseDelay = firstGrantDelayMs
                        if (attempt == 2) {
                            replayedFirstGrant = operation == body.getString("operation_id") &&
                                player == body.getString("resource_id")
                        }
                        operation = body.getString("operation_id")
                        player = body.getString("resource_id")
                    }
                    path.endsWith("/attachments") -> {
                        beforeAttach()
                        attachments.incrementAndGet()
                    }
                    path.endsWith("/release") -> releases.incrementAndGet()
                }
                val result = JSONObject().put("contract_version", "v1").put("schema_version", 1)
                    .put("operation_id", operation).put("resource_id", player)
                    .put("resource_type", "PLAY_INSTANCE").put("kind", "PLAYBACK")
                    .put("activation_id", activation).put("generation", 7)
                    .put("state", if (path.endsWith("/release")) "RELEASED" else "ACTIVE")
                    .put("attachment_revision", attachments.get())
                return MockResponse().setBody(result.toString()).setHeadersDelay(responseDelay, TimeUnit.MILLISECONDS)
            }
        }
        api.start(address, 0)
        stream.start(address, 0)
    }

    fun client(base: OkHttpClient) = base.newBuilder().addInterceptor { chain ->
        // Only this fixture rewrites its own synthetic URL to loopback HTTP.
        val request = chain.request()
        check(request.url.host == "127.0.0.1" && request.url.port == stream.port)
        val stalled = stallFirstTlsPort
        if (stalled != null) {
            stallFirstTlsPort = null
            // TCP opens, but this test socket never responds to the ClientHello.
            return@addInterceptor chain.proceed(request.newBuilder().url(request.url.newBuilder().port(stalled).build()).build())
        }
        chain.proceed(request.newBuilder().url(request.url.newBuilder().scheme("http").build()).build())
    }.build()

    fun factory(client: OkHttpClient, early: Boolean, coldStart: Boolean = false): DataSource.Factory =
        VaultPlaybackDataSource.Factory(PlaybackMediaSourceFactory.streamHttp(early, client, coldStart),
            object : VaultAuthorizationProvider {
                override fun authorize(profileId: ServerProfileId, audioVariantId: String, rejectedGeneration: Long?): VaultAuthorization {
                    check(profileId.value == profile && audioVariantId in variants)
                    if (rejectedGeneration != null) generation++
                    return VaultAuthorization(
                        Uri.parse("https://127.0.0.1:${stream.port}/api/v1/stream/audio-variants/$audioVariantId"),
                        "test-$generation", generation, "http://127.0.0.1:${api.port}", binding,
                    )
                }
            }, context)

    override fun close() {
        try {
            try { stream.shutdown() } finally { api.shutdown() }
        } finally {
            context.deleteSharedPreferences(journal)
        }
    }
}
