package app.autplay.application.portableaccount

import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeferredLogoutTransportTest {
    private val transport = DeferredLogoutTransport(allowUnsafeDevelopmentHttp = true)
    private val operation = UUID.randomUUID().toString()
    private val payload = buildJsonObject {
        putJsonObject("request") {
            put("action", "LOGOUT_DEFERRED")
            put("operation_id", operation)
        }
        put("proof", "fixture-proof")
        put("device_signature_b64url", "fixture-device-signature")
    }

    private fun receipt(outcome: String = "APPLIED") =
        """{"contract_version":"v1","schema_version":1,"operation_id":"$operation","outcome":"$outcome","terminal_at":"2026-12-29T12:00:00Z"}"""

    @Test fun onlySendsTheSignedCommandAndAcceptsAnIdempotentReplay() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (outcome in listOf("APPLIED", "ALREADY_TERMINAL")) {
                server.enqueue(MockResponse().setHeader("Set-Cookie", "session=fixture; Path=/").setBody(receipt(outcome)))
                assertTrue(transport.deliver(server.url("/").toString(), payload))
                val sent = server.takeRequest()
                assertEquals("POST", sent.method)
                assertEquals("/api/v1/account/sessions/deferred-logout", sent.path)
                assertEquals(payload.toString(), sent.body.readUtf8())
                assertEquals("no-store", sent.getHeader("Cache-Control"))
                assertNull(sent.getHeader("Authorization"))
                assertNull(sent.getHeader("Cookie"))
            }
        }
    }

    @Test fun doesNotForwardSignaturesOrTreatErrorsAsReceipts() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val origin = server.url("/").toString()
            for (status in listOf(307, 401, 404, 503)) {
                server.enqueue(MockResponse().setResponseCode(status).setHeader("Location", "/other").setBody(receipt()))
                assertFalse(transport.deliver(origin, payload))
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun rejectsAmbiguousMalformedMismatchedAndUnboundedReplies() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val origin = server.url("/").toString()
            for (body in listOf(
                "{}", "bad json", receipt("PENDING"), receipt().replace(operation, UUID.randomUUID().toString()),
                receipt().replace("\"v1\"", "\"v2\""), receipt().replace(":1,", ":\"1\","),
                receipt().replace("2026-12-29T12:00:00Z", "invalid"),
                receipt().dropLast(1) + ",\"extra\":1}",
                "{\"outcome\":null," + receipt().drop(1),
                receipt() + " ".repeat(4096),
            )) {
                server.enqueue(MockResponse().setChunkedBody(body, 257))
                assertFalse(transport.deliver(origin, payload))
            }
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            assertFalse(transport.deliver(origin, payload))
        }
    }

    @Test fun rejectsAnUnsafeOriginOrInvalidCommandBeforeSending() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val origin = server.url("/").toString()
            assertFalse(DeferredLogoutTransport().deliver(origin, payload))
            assertFalse(transport.deliver(origin + "other", payload))
            assertFalse(transport.deliver(origin + "?query", payload))
            assertFalse(transport.deliver(origin, JsonObject(payload - "request")))
            assertFalse(transport.deliver(origin, JsonObject(payload + ("proof" to JsonPrimitive("a".repeat(4096))))))
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun cancellationAbortsTheInFlightCallAndPropagates() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.start()
            var returned = false
            val delivery = launch(Dispatchers.IO) {
                transport.deliver(server.url("/").toString(), payload)
                returned = true
            }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(2_000) { delivery.cancelAndJoin() }
            assertFalse(returned)
        }
    }
}
