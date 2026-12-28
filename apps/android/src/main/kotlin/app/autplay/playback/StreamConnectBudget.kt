package app.autplay.playback

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Bound a stalled first connection, including TLS, without shortening an audio read.
 * The network interceptor is the last gate before either the admission gate or HTTP.
 * A deadline that wins the race must prevent the request even if cancel is still pending.
 */
internal class StreamConnectBudget(private val limitMs: Long = 3_000) {
    // Only the pre-send watchdog can report this timeout. An ordinary call
    // cancellation or a slow response must never be treated as safe to resend.
    internal class Expired : SocketTimeoutException("VAULT_STREAM_CONNECT")

    private val resumeAt = AtomicLong(System.nanoTime())

    fun install(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder
        .addInterceptor(::open)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val watch = request.tag(Watch::class.java)
            if (watch != null && !watch.disarm()) throw Expired()
            chain.proceed(request)
        }

    private fun open(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.url.isHttps || request.method != "GET" || request.header("Range") != null ||
            request.header("AutPlay-Start-Ms") != null ||
            System.nanoTime() - resumeAt.get() < 0
        ) return chain.proceed(request)

        val watch = Watch()
        val call = chain.call()
        val alarm = timer.schedule({
            if (!call.isCanceled() && watch.expire()) {
                // Allow the ordinary loader retry its full budget on a slow link.
                resumeAt.set(System.nanoTime() + TimeUnit.SECONDS.toNanos(30))
                call.cancel()
            }
        }, limitMs, TimeUnit.MILLISECONDS)
        try {
            return chain.proceed(request.newBuilder().tag(Watch::class.java, watch).build())
        } catch (failure: IOException) {
            if (!watch.disarm() && !Thread.currentThread().isInterrupted) {
                throw Expired().apply { initCause(failure) }
            }
            throw failure
        } finally {
            watch.disarm()
            alarm.cancel(false)
        }
    }

    private class Watch {
        private enum class State { CONNECTING, DISARMED, EXPIRED }
        private val state = AtomicReference(State.CONNECTING)
        fun expire() = state.compareAndSet(State.CONNECTING, State.EXPIRED)
        fun disarm() = state.compareAndSet(State.CONNECTING, State.DISARMED) || state.get() == State.DISARMED
    }

    private companion object {
        val timer = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "AutPlay-Stream-connect").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
