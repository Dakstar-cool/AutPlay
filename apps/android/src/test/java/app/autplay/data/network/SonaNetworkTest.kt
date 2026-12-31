package app.autplay.data.network

import app.autplay.BuildConfig
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.M5BindingCheckpoint
import app.autplay.data.settings.M5TrustEvidence
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.UUID
import javax.net.ssl.SSLException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class SonaNetworkTest {
    @Test fun timingUsesAFixedVocabularyAndNeverLogsTheRequestOrQuery() {
        fun operation(path: String) = okhttp3.Request.Builder().url("https://example.test/api/v1/$path")
            .header("Authorization", "Bearer fixture").build().timingOperation()
        assertEquals("profile", operation("portable-accounts/current?test=ignored"))
        assertEquals("download", operation("portable-accounts/records?scope=ignored"))
        assertEquals("pull", operation("sync/pull?current=ignored"))
        assertEquals(null, operation("account/sessions/ignored"))
    }

    @Test fun separateSyncAndProfileQueuesReuseTheSameSocketWithoutCarryingCredentials() {
        val clients = listOf(ServerHttpClients.profile, ServerHttpClients.capabilities,
            ServerHttpClients.sync, ServerHttpClients.accountData)
        assertEquals(4, clients.map { it.dispatcher }.distinct().size)
        assertEquals(listOf(30_000, 20_000, 30_000, 20_000), clients.map { it.callTimeoutMillis })
        MockWebServer().use { server ->
            clients.forEachIndexed { index, client ->
                assertEquals(10_000, client.connectTimeoutMillis)
                assertEquals(10_000, client.readTimeoutMillis)
                assertEquals(10_000, client.writeTimeoutMillis)
                server.enqueue(MockResponse().setBody("ok"))
                val request = okhttp3.Request.Builder().url(server.url("/api/v1/sync/pull"))
                if (index == 0) request.header("Authorization", "Bearer fixture")
                client.withAutPlayRedirectPolicy().newCall(request.build()).execute().use { it.body.string() }
                val recorded = server.takeRequest()
                assertEquals(index, recorded.sequenceNumber)
                if (index > 0) assertEquals(null, recorded.getHeader("Authorization"))
            }
        }
    }

    private var persisted: String? = null
    private var minute = 31_000_000L
    private fun queue() = SonaFailureQueue({ persisted }, { persisted = it }, { minute })
    private val owner = failureOwner("profile-a")

    @Test fun versionIsOnlyAttachedToSonaAndIsNotForwarded() {
        assertTrue(sonaVersion.matches("0.12.999"))
        listOf("1.2", "1.01.2", "1.2.3-beta", "1.2.1000", "1.2.3\n").forEach { assertFalse(sonaVersion.matches(it)) }
        MockWebServer().use { server ->
            MockWebServer().use { other ->
                server.start()
                other.start()
                server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", other.url("/redirected")))
                other.enqueue(MockResponse())
                val client = OkHttpClient().withAutPlayRedirectPolicy().withAutPlayRedirectPolicy()
                val request = Request.Builder().url(server.url("/api/v1/pairing/discovery")).build()
                client.newCall(request).execute().use { assertEquals(307, it.code) }
                assertEquals(listOf(BuildConfig.VERSION_NAME), server.takeRequest().headers.values(ANDROID_VERSION_HEADER))
                assertEquals(0, other.requestCount)
                for (path in listOf("/api/v1/playlist-shares/secret/file",
                    "/api/v1/pairing/extra/api/v1/playlist-shares/secret/file",
                    "/.well-known/assetlinks.json", DIAGNOSTICS_PATH)) {
                    server.enqueue(MockResponse())
                    client.newCall(Request.Builder().url(server.url(path)).build()).execute().close()
                    assertNull(server.takeRequest().getHeader(ANDROID_VERSION_HEADER))
                }
            }
        }
    }

    @Test fun stageAndFailureMappingsUseOnlyFixedValues() {
        val routes = mapOf(
            "portable-accounts/records" to SonaStage.sync,
            "portable-accounts/login-challenge" to SonaStage.login,
            "portable-accounts/claim-challenge" to SonaStage.register,
            "portable-accounts/complete" to SonaStage.complete,
            "account/sessions/rotate" to SonaStage.refresh,
            "account/sessions/current/logout" to SonaStage.devices,
            "account/resource-admissions" to SonaStage.stream,
            "music/discovery/search?query=private" to SonaStage.search,
            "sync/push" to SonaStage.sync,
        )
        routes.forEach { (route, stage) ->
            val request = Request.Builder().url("https://sona.test/api/v1/$route").header("Authorization", "Bearer fixture").build()
            assertEquals(stage, request.sonaStage())
        }
        assertEquals(SonaFailure.dns, networkFailure(UnknownHostException(), false))
        assertEquals(SonaFailure.offline, networkFailure(UnknownHostException(), true))
        assertEquals(SonaFailure.tls, networkFailure(SSLException("private"), false))
        assertEquals(SonaFailure.timeout, networkFailure(SocketTimeoutException(), false))
        assertEquals(SonaFailure.disconnect, networkFailure(SocketException(), false))
        assertEquals(SonaFailure.unreachable, networkFailure(ConnectException(), false))
    }

    @Test fun batchesStayImmutableAcrossRetriesRestartsAndNewObservations() {
        val first = queue()
        repeat(3) { first.record(owner, minute, "1.1.10", SonaStage.login, SonaFailure.timeout) }
        val batch = requireNotNull(first.batch(owner, emptySet()))
        val root = Json.parseToJsonElement(batch.json).jsonObject
        assertEquals(setOf("batch_id", "events"), root.keys)
        assertEquals(4, UUID.fromString(root.getValue("batch_id").jsonPrimitive.content).version())
        val row = root.getValue("events").jsonArray.single().jsonObject
        assertEquals(setOf("minute", "version", "stage", "reason", "count"), row.keys)
        assertEquals("3", row.getValue("count").jsonPrimitive.content)
        assertFalse(owner in batch.json)
        first.record(owner, minute, "1.1.10", SonaStage.login, SonaFailure.timeout)
        for (code in listOf(429, 503, 401)) {
            queue().finish(batch, code)
            assertEquals(batch, queue().batch(owner, emptySet()))
        }
        queue().finish(batch, 204)
        val next = requireNotNull(queue().batch(owner, emptySet()))
        assertNotEquals(batch.id, next.id)
        assertTrue("\"count\":1" in next.json)
        queue().finish(next, 400)
        assertTrue(queue().isEmpty)
    }

    @Test fun expiryAndOwnershipAreEnforcedAcrossBatches() {
        val queue = queue()
        val provisional = failureOwner("prelogin")
        repeat(150) { queue.record(provisional, minute++, "999.999.999", SonaStage.capabilities, SonaFailure.unreachable) }
        assertTrue(requireNotNull(persisted).lines().size <= 128)
        assertNull(queue.batch(owner, emptySet()))
        val batch = requireNotNull(queue.batch(owner, setOf(provisional)))
        assertTrue(batch.json.toByteArray().size <= 8192)
        assertEquals(32, Json.parseToJsonElement(batch.json).jsonObject.getValue("events").jsonArray.size)
        assertNull(queue.batch(failureOwner("profile-b"), setOf(provisional)))
        minute += 10_081
        assertTrue(this.queue().isEmpty)
    }

    @Test fun uploadRequiresMatchingActiveSessionAndDoesNotIncludeAuthority() = runBlocking {
        fun id() = UUID.randomUUID().toString()
        val profile = ServerProfileId(id())
        val binding = M5BindingCheckpoint(id(), id(), 1, "a".repeat(64), "alias", id(), id(), 0)
        val account = UserId(id())
        val current = NonSecretSettings(activeServerProfileId = profile, activeUserId = account,
            deviceId = DeviceId(id()), serverBaseUrl = "https://sona.test", m5Binding = binding,
            m5TrustEvidence = M5TrustEvidence("a".repeat(32)))
        val settings = object : NonSecretSettingsStore {
            override val settings = MutableStateFlow(current)
            override suspend fun update(settings: NonSecretSettings) { this.settings.value = settings }
        }
        val token = "fixture_bearer"
        val proof = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
        val credentials = object : CredentialStore {
            override suspend fun read(profileId: ServerProfileId): ByteArray? {
                if (profileId != profile) return null
                return SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope(token, "refresh", 0,
                    bindingCommitId = binding.bindingCommitId, sessionId = binding.sessionId,
                    sessionFamilyId = binding.sessionFamilyId, sessionGeneration = 0))
            }
            override suspend fun write(profileId: ServerProfileId, material: ByteArray): Unit = error("unexpected write")
            override suspend fun clear(profileId: ServerProfileId): Unit = error("unexpected clear")
        }
        val authority = requireNotNull(current.networkOwner())
        val queue = queue()
        queue.record(authority, minute, "1.1.10", SonaStage.refresh, SonaFailure.tls)
        var calls = 0
        val sender = SonaFailureSender(settings, credentials) { origin, bearer, body ->
            calls++
            assertEquals(current.serverBaseUrl, origin)
            assertEquals(token, bearer)
            for (secret in listOf(origin, bearer, account.value, binding.bindingCommitId, profile.value)) {
                assertFalse(secret in body || secret in requireNotNull(persisted))
            }
            204
        }
        for (other in listOf(current.copy(accountSignedOut = true), current.copy(activeServerProfileId = ServerProfileId(id())),
            current.copy(serverBaseUrl = "https://other.test"), current.copy(activeUserId = UserId(id())),
            current.copy(m5Binding = binding.copy(identityThumbprintSha256 = "b".repeat(64))))) {
            settings.update(other)
            sender.flush(queue, authority, proof)
        }
        settings.update(current)
        sender.flush(queue, authority, ByteArray(32))
        assertEquals(0, calls)
        sender.flush(queue, authority, proof)
        sender.flush(queue, authority, proof)
        assertEquals(1, calls)
        assertTrue(queue.isEmpty)
    }

    @Test fun uploadUsesTheDedicatedEndpointWithoutRedirectOrRetry() = runBlocking {
        MockWebServer().use { server ->
            MockWebServer().use { other ->
                server.start()
                other.start()
                server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", other.url("/private")))
                other.enqueue(MockResponse())
                val origin = server.url("/").toString().dropLast(1)
                assertEquals(307, postFailures(origin, "fixture", "{}"))
                val sent = server.takeRequest()
                assertEquals("POST", sent.method)
                assertEquals(DIAGNOSTICS_PATH, sent.path)
                assertEquals("Bearer fixture", sent.getHeader("Authorization"))
                assertEquals(BuildConfig.VERSION_NAME, sent.getHeader(ANDROID_VERSION_HEADER))
                assertEquals(0, other.requestCount)
                assertEquals(1, server.requestCount)
            }
        }
    }
}
