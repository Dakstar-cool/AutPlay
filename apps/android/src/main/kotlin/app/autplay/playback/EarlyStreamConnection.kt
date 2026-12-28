package app.autplay.playback

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** One player, one connection pool for the initial GET and all subsequent ranges. */
@UnstableApi
internal class EarlyStreamHttp(
    private val client: OkHttpClient,
    val coldStart: Boolean = false,
) : HttpDataSource.Factory by OkHttpDataSource.Factory(client) {
    private val firstOpen = AtomicBoolean(true)

    // Reserve before checking the request shape. If playback starts on a range
    // or an existing connection, a later track must not take its place.
    fun claimOpen(): Boolean = !coldStart ||
        (firstOpen.compareAndSet(true, false) && client.connectionPool.connectionCount() == 0)

    fun connect(acquire: () -> Map<String, String>, validate: () -> Unit) =
        EarlyStreamConnection(client, acquire, validate)

    fun eligible(spec: DataSpec, auth: VaultAuthorization, variant: String): Boolean =
        spec.httpMethod == DataSpec.HTTP_METHOD_GET && spec.httpBody == null && spec.position == 0L &&
            spec.length == C.LENGTH_UNSET.toLong() && spec.uri.query == null &&
            spec.httpRequestHeaders.keys.all { it.equals("Icy-MetaData", true) } &&
            auth.accountBinding != null && auth.apiBaseUrl != null &&
            auth.streamUri.run {
                scheme == "https" && !host.isNullOrBlank() && userInfo == null && query == null &&
                    fragment == null && encodedPath == "/api/v1/stream/audio-variants/$variant"
            }
}

/**
 * OkHttp connects on its dispatcher while the Media3 loader acquires the lease.
 * The network interceptor runs after TLS and before any HTTP request bytes.
 * Neither the shared client nor the pool stores the per-open gate.
 */
internal class EarlyStreamConnection(
    private val client: OkHttpClient,
    private val acquire: () -> Map<String, String>,
    private val validate: () -> Unit,
) : Call.Factory {
    private val ready = CountDownLatch(1)
    private var headers: Map<String, String>? = null
    @Volatile private var sending = false
    @Volatile var failedBeforeSend = false
        private set
    @Volatile var rejection: IOException? = null
        private set

    override fun newCall(request: Request): Call {
        // Share the dispatcher and pool, never put the gate or callbacks in request tags.
        val call = client.newBuilder().addNetworkInterceptor(::send).build().newCall(request)
        return object : Call by call {
            @Volatile private var canceledByLoader = false

            override fun cancel() {
                canceledByLoader = true
                call.cancel()
            }

            override fun execute(): Response = error("Media3 must use an interruptible open")

            override fun enqueue(responseCallback: Callback) {
                call.enqueue(object : Callback by responseCallback {
                    override fun onFailure(call: Call, e: IOException) {
                        // Only the terminal callback can prove there will be no late send.
                        // The connect watchdog cancels its own socket before HTTP.
                        // Keep the valid admission for the single ordinary fallback.
                        failedBeforeSend = !sending && !canceledByLoader &&
                            (!call.isCanceled() || e is StreamConnectBudget.Expired)
                        responseCallback.onFailure(call, e)
                    }
                })
                try {
                    // Keep admission on the loader so an interrupted WAITING can be cancelled.
                    val granted = acquire()
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                    headers = granted
                } catch (error: IOException) {
                    rejection = error
                    throw error
                } finally {
                    if (headers == null) call.cancel()
                    ready.countDown()
                }
            }
        }
    }

    private fun send(chain: Interceptor.Chain): Response {
        if (sending) throw IOException("VAULT_STREAM_REPLAY")
        // A queued permit can take much longer than connecting. Give the connection
        // back and use the ordinary client once the same permit becomes available.
        val available = try {
            ready.await(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        }
        if (!available) throw InterruptedIOException("VAULT_STREAM_CONNECT_EXPIRED")
        val granted = headers ?: throw InterruptedIOException()
        try {
            validate()
        } catch (error: Exception) {
            // OkHttp's asynchronous interceptor contract only propagates IOExceptions.
            val failure = error as? IOException ?: VaultAuthorizationUnavailableException()
            rejection = failure
            throw failure
        }
        if (chain.call().isCanceled()) throw InterruptedIOException()
        val authorized = chain.request().newBuilder()
        for ((key, value) in granted) authorized.header(key, value)
        sending = true
        val response = chain.proceed(authorized.build())
        // OkHttp can follow a 503 with Retry-After: 0 even when connection retries
        // are disabled. Let Media3 apply the existing policy to the original 503.
        return if (response.code == 503 && response.header("Retry-After")?.toIntOrNull() == 0) {
            response.newBuilder().removeHeader("Retry-After").build()
        } else response
    }
}
