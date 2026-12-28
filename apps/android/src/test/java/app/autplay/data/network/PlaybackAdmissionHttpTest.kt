package app.autplay.data.network

import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class PlaybackAdmissionHttpTest {
    @Test fun variantLookupAndAdmissionReuseOnlyTransportState() {
        val api = ServerHttpClients.api
        val admission = ServerHttpClients.playbackAdmission
        assertSame(api.connectionPool, admission.connectionPool)
        assertNotSame(api.dispatcher, admission.dispatcher)
        assertNotSame(ServerHttpClients.rotation.dispatcher, admission.dispatcher)
        assertEquals(5_000, admission.callTimeoutMillis)
        assertFalse(admission.followRedirects)
        assertFalse(admission.followSslRedirects)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok"))
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/elsewhere"))
            api.newCall(Request.Builder().url(server.url("/variant"))
                .header("Authorization", "Bearer fixture").build()).execute().use { it.body.string() }
            admission.newCall(Request.Builder().url(server.url("/admission")).build())
                .execute().use { assertEquals(307, it.code) }
            assertEquals(0, server.takeRequest().sequenceNumber)
            val next = server.takeRequest()
            assertEquals(1, next.sequenceNumber)
            assertNull(next.getHeader("Authorization"))
        }
    }
}
