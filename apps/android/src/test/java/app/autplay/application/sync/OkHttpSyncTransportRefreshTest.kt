package app.autplay.application.sync

import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

class OkHttpSyncTransportRefreshTest {
    @Test fun deviceEpochMismatchIsNotAnExpiredPullCursor() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(409).setBody(
                """{"error":{"code":"DEVICE_RESET_REQUIRED","details":{"bootstrap_required":true}}}""",
            ))
            server.enqueue(MockResponse().setResponseCode(410).setBody("""{"error":{"code":"CURSOR_INVALID"}}"""))
            server.start()
            val store = MutableCredentialStore(SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope("valid-access", "valid-refresh", 0),
            ))
            val transport = OkHttpSyncTransport(server.url("/api/v1").toString(), store)
            assertEquals("DEVICE_RESET_REQUIRED", runCatching { transport.bind(BINDING) }.exceptionOrNull()?.message)
            assertEquals("/api/v1/devices/bind", server.takeRequest().path)
            val expired = runCatching { transport.pull(BINDING, "old") }.exceptionOrNull()
            assertEquals(InvalidCursorException::class.java, expired?.javaClass)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun bindingValidatesExactIdentityBeforeSync() = runBlocking {
        MockWebServer().use { server ->
            val document = "{\"protocol_version\":1,\"user_id\":\"${BINDING.userId.value}\",\"device_id\":\"${BINDING.deviceId.value}\",\"server_profile_id\":\"${BINDING.serverProfileId.value}\",\"journal_epoch\":\"${BINDING.journalEpoch!!.value}\"}"
            server.enqueue(MockResponse().setBody(document))
            server.enqueue(MockResponse().setBody(document.replace(BINDING.deviceId.value, "other-device")))
            server.start()
            val store = MutableCredentialStore(SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope("valid-access", "valid-refresh", 0),
            ))
            val transport = OkHttpSyncTransport(server.url("/api/v1").toString(), store)
            transport.bind(BINDING)
            assertEquals("/api/v1/devices/bind", server.takeRequest().path)
            assertEquals("SYNC_BINDING_MISMATCH", runCatching { transport.bind(BINDING) }.exceptionOrNull()?.message)
        }
    }
    @Test fun repeatedUnauthorizedIsTerminalAfterExactlyOneRefresh() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setBody("{\"access_token\":\"fresh-access\",\"refresh_token\":\"fresh-refresh\"}"))
            server.enqueue(MockResponse().setResponseCode(401))
            server.start()
            val store = MutableCredentialStore(SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope("stale-access", "valid-refresh", 0),
            ))
            val error = runCatching {
                OkHttpSyncTransport(server.url("/api/v1").toString(), store).pull(BINDING, "before")
            }.exceptionOrNull()
            org.junit.Assert.assertTrue(error is app.autplay.data.security.SessionRequiredException)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun forbiddenSyncDoesNotRefreshOrInvalidateTheSession() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(403))
            server.start()
            val store = MutableCredentialStore(SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope("valid-access", "valid-refresh", 0),
            ))
            val transport = OkHttpSyncTransport(server.url("/api/v1").toString(), store)
            assertEquals("SYNC_HTTP_403", runCatching { transport.pull(BINDING, "before") }.exceptionOrNull()?.message)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun bindingRetiredWhileWaitingCannotPublishItsPage() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"next_cursor":"late","has_more":false,"events":[]}"""))
            server.start()
            val store = MutableCredentialStore(SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope("valid-access", "valid-refresh", 0),
            ))
            val transport = OkHttpSyncTransport(server.url("/api/v1").toString(), store,
                beforeRequest = { check(server.requestCount == 0) { "SYNC_PROFILE_NOT_ACTIVE" } },
            )
            assertEquals("SYNC_PROFILE_NOT_ACTIVE", runCatching { transport.pull(BINDING, "before") }.exceptionOrNull()?.message)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun bindingChangeDuringRefreshBlocksTheRejectedRequestReplay() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setBody("""{"access_token":"fresh-access","refresh_token":"fresh-refresh"}"""))
            server.enqueue(MockResponse().setBody("""{"next_cursor":"late","has_more":false,"events":[]}"""))
            server.start()
            val store = MutableCredentialStore(SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope("stale-access", "valid-refresh", 0),
            ))
            val transport = OkHttpSyncTransport(server.url("/api/v1").toString(), store,
                beforeRequest = { check(server.requestCount < 2) { "SYNC_PROFILE_NOT_ACTIVE" } },
            )
            assertEquals("SYNC_PROFILE_NOT_ACTIVE", runCatching { transport.pull(BINDING, "before") }.exceptionOrNull()?.message)
            assertEquals(2, server.requestCount)
            server.takeRequest()
            assertEquals("/api/v1/auth/refresh", server.takeRequest().path)
        }
    }

    @Test fun bindingChangeBlocksNextRequestWithoutReadingCredentialsOrSendingHttp() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("{\"next_cursor\":\"next\",\"has_more\":false,\"events\":[]}"))
            server.start()
            var active = true
            val store = MutableCredentialStore(SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope("valid-access", "valid-refresh", 0),
            ))
            val transport = OkHttpSyncTransport(server.url("/api/v1").toString(), store,
                beforeRequest = { check(active) { "SYNC_PROFILE_NOT_ACTIVE" } },
            )
            transport.pull(BINDING, "before")
            active = false
            assertEquals("SYNC_PROFILE_NOT_ACTIVE", runCatching { transport.pull(BINDING, "next") }.exceptionOrNull()?.message)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun pullRefreshesRejectedAccessAndRetriesSameRequestOnce() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody("{\"access_token\":\"fresh-access\",\"refresh_token\":\"fresh-refresh\"}"))
        server.enqueue(MockResponse().setBody("{\"next_cursor\":\"next\",\"has_more\":false,\"events\":[]}"))
        server.start()
        val credentials = MutableCredentialStore(
            SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope("stale-access", "valid-refresh", 0),
            ),
        )
        try {
            val page = OkHttpSyncTransport(server.url("/api/v1").toString(), credentials)
                .pull(BINDING, "before")
            assertEquals("next", page.nextCursor)
            val rejected = server.takeRequest()
            val refresh = server.takeRequest()
            val retried = server.takeRequest()
            assertEquals("Bearer stale-access", rejected.getHeader("Authorization"))
            assertEquals("/api/v1/auth/refresh", refresh.path)
            assertEquals("Bearer fresh-access", retried.getHeader("Authorization"))
            assertEquals(rejected.path, retried.path)
        } finally {
            server.shutdown()
        }
    }

    @Test fun bootstrapUsesItsBoundedLongRunningTimeout() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setBodyDelay(200, TimeUnit.MILLISECONDS)
                    .setBody(
                        """{"snapshot_id":"60000000-0000-4000-8000-000000000001","next_page_token":null,"snapshot_cursor":"cursor","has_more":false,"aggregates":[],"tombstones":[],"redirects":[]}""",
                    ),
            )
            server.start()
            val credentials = MutableCredentialStore(
                SessionCredentialEnvelopeCodec.encode(
                    SessionCredentialEnvelope("valid-access", "valid-refresh", 0),
                ),
            )
            val shortClient = OkHttpClient.Builder()
                .readTimeout(Duration.ofMillis(50))
                .callTimeout(Duration.ofMillis(50))
                .build()

            val page = OkHttpSyncTransport(
                server.url("/api/v1").toString(),
                credentials,
                client = shortClient,
                bootstrapTimeout = Duration.ofSeconds(2),
            ).bootstrap(BINDING, null, null, 0)

            assertEquals("60000000-0000-4000-8000-000000000001", page.snapshotId)
            assertEquals("/api/v1/sync/bootstrap", server.takeRequest().path)
        }
    }

    @Test fun expiredBootstrapSnapshotIsDistinguishedFromOtherValidationErrors() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(422)
                .setBody("""{"error":{"code":"bootstrap_snapshot_invalid","retryable":false}}"""))
            server.enqueue(MockResponse().setResponseCode(422)
                .setBody("""{"error":{"code":"request_validation_failed","retryable":false}}"""))
            server.start()
            val credentials = MutableCredentialStore(SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope("valid-access", "valid-refresh", 0),
            ))
            val transport = OkHttpSyncTransport(server.url("/api/v1").toString(), credentials)
            val stale = runCatching { transport.bootstrap(BINDING, "old-snapshot", "next-page", 0) }.exceptionOrNull()
            assertEquals(InvalidBootstrapSnapshotException::class.java, stale?.javaClass)
            val unrelated = runCatching { transport.bootstrap(BINDING, null, null, 0) }.exceptionOrNull()
            assertEquals("SYNC_HTTP_422", unrelated?.message)
        }
    }

    private class MutableCredentialStore(initial: ByteArray) : CredentialStore {
        private var value = initial.copyOf()
        override suspend fun read(profileId: ServerProfileId): ByteArray? = if (profileId in app.autplay.data.security.CredentialJournalSlots.all) null else value.copyOf()
        override suspend fun write(profileId: ServerProfileId, material: ByteArray) { value = material.copyOf() }
        override suspend fun clear(profileId: ServerProfileId) { value.fill(0) }
    }

    private companion object {
        val BINDING = ClientEventBinding(
            UserId("20000000-0000-4000-8000-000000000001"),
            DeviceId("30000000-0000-4000-8000-000000000001"),
            ServerProfileId("40000000-0000-4000-8000-000000000001"),
            LocalId("50000000-0000-4000-8000-000000000001"),
        )
    }
}
