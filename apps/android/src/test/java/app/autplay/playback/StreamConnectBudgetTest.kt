package app.autplay.playback

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamConnectBudgetTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test fun onlyTheBudgetTimeoutGivesTheNextTlsHandshakeItsOrdinaryTimeout() {
        ServerSocket(0, 3, loopback).use { server ->
            server.soTimeout = 5_000
            val request = request(server.localPort).build()
            val client = clientBuilder(limitMs = 1_500).readTimeout(3_500, TimeUnit.MILLISECONDS).build()

            val interrupted = client.newCall(request)
            val cancellation = stalledHandshake(server, interrupted, cancel = true)
            assertTrue(interrupted.isCanceled())
            assertFalse(cancellation is StreamConnectBudget.Expired)
            assertNotEquals("VAULT_STREAM_CONNECT", cancellation.message)

            val first = client.newCall(request)
            val expired = stalledHandshake(server, first)
            assertTrue(first.isCanceled())
            assertTrue(expired is StreamConnectBudget.Expired)
            assertEquals("VAULT_STREAM_CONNECT", expired.message)

            // Same client, same endpoint, still inside the 30 s cooldown.
            val retry = client.newCall(request)
            val ordinary = stalledHandshake(server, retry)
            assertFalse(retry.isCanceled())
            assertTrue(ordinary is SocketTimeoutException)
            assertFalse(ordinary is StreamConnectBudget.Expired)
            assertNotEquals("VAULT_STREAM_CONNECT", ordinary.message)
        }
    }

    private fun stalledHandshake(server: ServerSocket, call: Call, cancel: Boolean = false): IOException {
        val result = FutureTask<IOException> {
            assertThrows(IOException::class.java) { call.execute().close() }
        }
        thread(isDaemon = true, name = "StreamConnectBudgetTest") { result.run() }
        try {
            server.accept().use { peer ->
                peer.soTimeout = 5_000
                // Wait for a real TLS handshake record (ClientHello), then never answer.
                assertEquals(22, peer.getInputStream().read())
                if (cancel) call.cancel()
                return result.get(7, TimeUnit.SECONDS)
            }
        } finally {
            if (!result.isDone) call.cancel()
        }
    }

    @Test fun slowHeadersAndSlowBodyAfterConnectDoNotCancelOrReplayTheGet() {
        MockWebServer().use { server ->
            server.start(loopback, 0)
            server.enqueue(MockResponse().setBody("audio")
                .setHeadersDelay(1_000, TimeUnit.MILLISECONDS)
                .setBodyDelay(1_000, TimeUnit.MILLISECONDS))
            val client = server.client(limitMs = 500)
            val call = client.newCall(request(server.port).build())
            call.execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("audio", response.body.string())
            }
            assertFalse(call.isCanceled())
            assertEquals(1, server.requestCount)
            assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)?.method)
        }
    }

    @Test fun rangeAndHeadMayWaitLongerThanTheBudgetBeforeConnecting() {
        MockWebServer().use { server ->
            server.start(loopback, 0)
            server.enqueue(MockResponse().setResponseCode(206).setBody("tail"))
            server.enqueue(MockResponse())
            val client = server.client(limitMs = 150, beforeConnectMs = 500)
            val range = request(server.port).header("Range", "bytes=4096-").build()
            client.newCall(range).execute().use { response ->
                assertEquals(206, response.code)
                assertEquals("tail", response.body.string())
            }
            client.newCall(request(server.port).head().build()).execute().use { response ->
                assertEquals(200, response.code)
            }
            assertEquals(2, server.requestCount)
            val first = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("GET", first.method)
            assertEquals("bytes=4096-", first.getHeader("Range"))
            assertEquals("HEAD", server.takeRequest(1, TimeUnit.SECONDS)?.method)
        }
    }

    private fun request(port: Int) = Request.Builder().url("https://127.0.0.1:$port/audio")

    private fun clientBuilder(limitMs: Long) = StreamConnectBudget(limitMs).install(
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false),
    )

    // Let the budget see HTTPS, then rewrite only this fixture's own endpoint.
    private fun MockWebServer.client(limitMs: Long, beforeConnectMs: Long = 0) =
        clientBuilder(limitMs).addInterceptor { chain ->
            val request = chain.request()
            check(request.url.host == "127.0.0.1" && request.url.port == port)
            if (beforeConnectMs > 0) Thread.sleep(beforeConnectMs)
            chain.proceed(request.newBuilder().url(request.url.newBuilder().scheme("http").build()).build())
        }.build()
}
