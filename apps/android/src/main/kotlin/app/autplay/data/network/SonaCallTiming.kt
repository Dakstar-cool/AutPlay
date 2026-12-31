package app.autplay.data.network

import android.util.Log
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Request
import okhttp3.Response

/** Fixed vocabulary only. Never include a URL, exception message, headers, IDs or payload. */
internal fun Request.timingOperation(): String? = when (url.encodedPath) {
    "/api/v1/devices/bind" -> "bind"
    "/api/v1/sync/pull" -> "pull"
    "/api/v1/sync/push" -> "push"
    "/api/v1/sync/bootstrap" -> "bootstrap"
    "/api/v1/portable-accounts/current" -> "profile"
    "/api/v1/portable-accounts/records" -> if (method == "GET") "download" else "upload"
    "/api/v1/profile/capabilities" -> "capabilities"
    "/api/v1/account/sessions/rotate" -> "rotate"
    "/api/v1/public-access/accounts", "/api/v1/public-access/account-invitations" -> "owner"
    else -> null
}

/** QA only. The last phase distinguishes waiting for headers from a stalled TCP or TLS handshake. */
internal class SonaCallTiming(private val operation: String) : EventListener() {
    private val start = System.nanoTime()
    private var since = start
    private var phase = "dispatch"
    private val spans = StringBuilder()
    private var parallel = 0
    private var connects = 0
    private var code = 0

    @Synchronized private fun step(next: String) {
        val now = System.nanoTime()
        if (spans.length < 320) spans.append(' ').append(phase).append('=').append((now - since) / 1_000_000)
        phase = next
        since = now
    }

    override fun callStart(call: Call) { parallel = active.incrementAndGet() }
    override fun dnsStart(call: Call, domainName: String) = step("dns")
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connects++
        step("tcp")
    }
    override fun secureConnectStart(call: Call) = step("tls")
    override fun connectionAcquired(call: Call, connection: Connection) = step("acquired")
    override fun requestHeadersStart(call: Call) = step("send")
    override fun requestHeadersEnd(call: Call, request: Request) {
        if (request.body == null) step("headers")
    }
    override fun requestBodyEnd(call: Call, byteCount: Long) = step("headers")
    override fun responseHeadersEnd(call: Call, response: Response) {
        code = response.code
        step("body")
    }
    override fun callEnd(call: Call) = finish("http$code")
    override fun callFailed(call: Call, ioe: IOException) =
        finish(if (call.isCanceled()) "cancelled" else networkFailure(ioe, offline = false).name)

    @Synchronized private fun finish(result: String) {
        active.decrementAndGet()
        val last = phase
        step("end")
        val duration = (since - start) / 1_000_000
        Log.d("SonaTiming", "op=$operation result=$result ms=$duration last=$last parallel=$parallel connects=$connects$spans")
    }

    private companion object {
        val active = AtomicInteger()
    }
}
