package app.autplay.data.security

import app.autplay.application.server.ServerFeatureRepository
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.Dispatcher as MockWebServerDispatcher
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M5SessionRotationTest {
    @Test
    fun expiredAccessRotatesThenSearchReusesConnectionWithoutSharingHeaders() = runBlocking {
        assertSearchTransport(expired = true)
    }

    @Test
    fun currentAccessSearchesDirectlyWithoutRotation() = runBlocking {
        assertSearchTransport(expired = false)
    }

    private suspend fun assertSearchTransport(expired: Boolean) {
        val operation = "10000000-0000-4000-8000-000000000008"
        val rotatePath = "/api/v1/account/sessions/rotate"
        val searchPath = "/api/v1/music/internet/search"
        val expiresAt = if (expired) 1L else 4_102_444_800L
        val payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"exp":$expiresAt}""".toByteArray(StandardCharsets.UTF_8))
        val initial = currentEnvelope().copy(accessToken = "fixture.$payload.test")
        val store = MutableStore(SessionCredentialEnvelopeCodec.encode(initial))
        val server = MockWebServer()
        server.dispatcher = object : MockWebServerDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                rotatePath -> {
                    val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    successResponse(body.getValue("rotation_id").jsonPrimitive.content)
                        .setHeader("Set-Cookie", "rotation_fixture=1; Path=/")
                }
                searchPath -> MockResponse()
                    .setHeader("Content-Type", "application/x-ndjson")
                    .setBody(
                        """{"contract_version":"internet-music-v1","search_id":"$operation","complete":true,"candidates":[]}""" + "\n",
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val origin = server.url("/").toString()
            // Use both production defaults. Injecting a shared test client would mask a split pool.
            val rotation = M5SessionRotationClient(
                contexts = object : M5RotationContextResolver {
                    override suspend fun resolve(profileId: ServerProfileId) =
                        M5RotationContext(origin, SERVER_INSTANCE_ID, 1, DEVICE_ID, "test-key")
                    override suspend fun persistSuccessor(
                        profileId: ServerProfileId,
                        successor: SessionCredentialEnvelope,
                    ) = Unit
                },
                keys = FakeKeys(),
            )
            val repository = ServerFeatureRepository(origin, origin, PROFILE, store, m5Rotation = rotation)
            val result = repository.internetSearchPages("local test", operation).single()
            assertTrue(result.complete)
            assertEquals(operation, result.id)
            assertEquals(if (expired) 2 else 1, server.requestCount)

            fun take() = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            if (expired) {
                val rotate = take()
                assertEquals(0, rotate.sequenceNumber)
                assertEquals("POST", rotate.method)
                assertEquals(rotatePath, rotate.path)
                assertNull(rotate.getHeader("Authorization"))
                assertEquals("no-store", rotate.getHeader("Cache-Control"))
                assertEquals("no-cache", rotate.getHeader("Pragma"))
                assertEquals(SUCCESSOR_SESSION_ID, store.decoded().sessionId)
            } else {
                assertEquals(initial, store.decoded())
            }
            val search = take()
            assertEquals(if (expired) 1 else 0, search.sequenceNumber)
            assertEquals("POST", search.method)
            assertEquals(searchPath, search.requestUrl?.encodedPath)
            assertEquals("true", search.requestUrl?.queryParameter("progressive"))
            val expectedAccess = if (expired) ACCESS_TOKEN else initial.accessToken
            assertEquals(listOf("Bearer $expectedAccess"), search.headers.values("Authorization"))
            assertEquals("no-store", search.getHeader("Cache-Control"))
            assertNull(search.getHeader("Pragma"))
            assertNull(search.getHeader("Cookie"))
            val body = Json.parseToJsonElement(search.body.readUtf8()).jsonObject
            assertEquals(setOf("query", "operation_id"), body.keys)
            assertEquals(operation, body.getValue("operation_id").jsonPrimitive.content)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun ambiguousResponseReplaysExactRequestThenPersistsSuccessorAndCheckpoint() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Cache-Control", "no-store")
                .setHeader("Pragma", "no-cache")
                .setBody("{")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        server.start()
        val store = MutableStore(SessionCredentialEnvelopeCodec.encode(currentEnvelope()))
        var persistedSuccessor: SessionCredentialEnvelope? = null
        val rotation = M5SessionRotationClient(
            contexts = object : M5RotationContextResolver {
                override suspend fun resolve(profileId: ServerProfileId) = M5RotationContext(
                    apiOrigin = server.url("/").toString(),
                    serverInstanceId = SERVER_INSTANCE_ID,
                    identityEpoch = 1,
                    deviceId = DEVICE_ID,
                    deviceKeyAlias = "test-key",
                )

                override suspend fun persistSuccessor(
                    profileId: ServerProfileId,
                    successor: SessionCredentialEnvelope,
                ) {
                    persistedSuccessor = successor
                }
            },
            keys = FakeKeys(),
        )
        val provider = RefreshingSessionCredentials(
            server.url("/api/v1").toString(),
            store,
            m5Rotation = rotation,
        )
        try {
            assertTrue(
                runCatching { provider.refreshAfterRejection(PROFILE, 0).close() }
                    .exceptionOrNull() is IOException,
            )
            val first = server.takeRequest().body.readUtf8()
            val pending = store.decoded()
            assertTrue(pending.refreshPending)
            assertNull(pending.m5PreviousSessionId)
            assertEquals(first, pending.m5PendingRotationRequest)
            val rotationId = Json.parseToJsonElement(first).jsonObject
                .getValue("rotation_id").jsonPrimitive.content
            val requestObject = Json.parseToJsonElement(first).jsonObject
            val unsigned = kotlinx.serialization.json.JsonObject(
                requestObject.filterKeys {
                    it != "request_sha256" && it != "device_signature_b64url"
                },
            )
            val canonical = org.erdtman.jcs.JsonCanonicalizer(unsigned.toString()).encodedString
            val expectedHash = MessageDigest.getInstance("SHA-256")
                .digest(canonical.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(expectedHash, requestObject.getValue("request_sha256").jsonPrimitive.content)
            server.enqueue(successResponse(rotationId))

            provider.refreshAfterRejection(PROFILE, 0).use { access ->
                assertEquals(1, access.generation)
                assertEquals(ACCESS_TOKEN, access.token.toString(StandardCharsets.UTF_8))
            }

            val second = server.takeRequest().body.readUtf8()
            assertEquals(first, second)
            val successor = store.decoded()
            assertFalse(successor.refreshPending)
            assertEquals(SUCCESSOR_SESSION_ID, successor.sessionId)
            assertEquals(PARENT_SESSION_ID, successor.m5PreviousSessionId)
            assertEquals(1L, successor.sessionGeneration)
            assertEquals(43, successor.refreshToken?.length)
            assertNotEquals(CURRENT_REFRESH, successor.refreshToken)
            assertEquals(successor, persistedSuccessor)
            // No foreground queue observer between the two completed rotations.
            val secondId = "10000000-0000-4000-8000-000000000008"
            val next = rotation.prepare(PROFILE, successor)
            server.enqueue(successResponse(requireNotNull(next.m5PendingRotationId), SUCCESSOR_SESSION_ID, secondId, 2))
            val renewed = rotation.execute(PROFILE, next)
            val restored = SessionCredentialEnvelopeCodec.decode(SessionCredentialEnvelopeCodec.encode(renewed))
            assertEquals(secondId, restored.sessionId)
            assertEquals(SUCCESSOR_SESSION_ID, restored.m5PreviousSessionId)
            val expected = if (app.autplay.application.recommendation.WaveQuestions.pilot) {
                listOf(PARENT_SESSION_ID)
            } else emptyList()
            assertEquals(expected, restored.m5EarlierParents)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun unbindingClearWaitsForRotationAndRemovesItsSuccessorCredential() = runBlocking {
        val server = MockWebServer()
        val requestStarted = CountDownLatch(1)
        server.dispatcher = object : MockWebServerDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestStarted.countDown()
                val rotationId = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    .getValue("rotation_id").jsonPrimitive.content
                return successResponse(rotationId).setBodyDelay(500, TimeUnit.MILLISECONDS)
            }
        }
        server.start()
        val store = MutableStore(SessionCredentialEnvelopeCodec.encode(currentEnvelope()))
        val rotation = M5SessionRotationClient(
            contexts = object : M5RotationContextResolver {
                override suspend fun resolve(profileId: ServerProfileId) = M5RotationContext(
                    apiOrigin = server.url("/").toString(),
                    serverInstanceId = SERVER_INSTANCE_ID,
                    identityEpoch = 1,
                    deviceId = DEVICE_ID,
                    deviceKeyAlias = "test-key",
                )

                override suspend fun persistSuccessor(
                    profileId: ServerProfileId,
                    successor: SessionCredentialEnvelope,
                ) = Unit
            },
            keys = FakeKeys(),
        )
        val provider = RefreshingSessionCredentials(
            server.url("/api/v1").toString(),
            store,
            m5Rotation = rotation,
        )
        try {
            val rotating = async(Dispatchers.IO) {
                provider.refreshAfterRejection(PROFILE, 0).close()
            }
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
            val clearing = async {
                BindingAuthorityWriteGate.serialized { store.clear(PROFILE) }
            }
            delay(100)
            assertFalse(clearing.isCompleted)

            rotating.await()
            clearing.await()

            assertNull(store.read(PROFILE))
        } finally {
            server.shutdown()
        }
    }

    private fun currentEnvelope() = SessionCredentialEnvelope(
        accessToken = "old-access",
        refreshToken = CURRENT_REFRESH,
        generation = 0,
        bindingCommitId = BINDING_COMMIT_ID,
        sessionId = PARENT_SESSION_ID,
        sessionFamilyId = SESSION_FAMILY_ID,
        sessionGeneration = 0,
    )

    private fun successResponse(
        rotationId: String, parent: String = PARENT_SESSION_ID,
        child: String = SUCCESSOR_SESSION_ID, generation: Int = 1,
    ) = MockResponse()
        .setHeader("Cache-Control", "no-store")
        .setHeader("Pragma", "no-cache")
        .setBody(
            """{"contract_version":"v1","schema_version":1,"rotation_id":"$rotationId","parent_session_id":"$parent","session_id":"$child","family_id":"$SESSION_FAMILY_ID","generation":$generation,"access_token":"$ACCESS_TOKEN","expires_at":"2099-01-01T00:00:00Z"}""",
        )

    private class MutableStore(initial: ByteArray) : CredentialStore {
        private var material: ByteArray? = initial.copyOf()
        override suspend fun read(profileId: ServerProfileId) = synchronized(this) { if (profileId.isReservedCredentialProfile()) null else material?.copyOf() }
        override suspend fun write(profileId: ServerProfileId, material: ByteArray) = synchronized(this) {
            this.material?.fill(0)
            this.material = material.copyOf()
        }
        override suspend fun clear(profileId: ServerProfileId) = synchronized(this) {
            material?.fill(0)
            material = null
        }
        fun decoded() = synchronized(this) {
            SessionCredentialEnvelopeCodec.decode(requireNotNull(material).copyOf())
        }
    }

    private class FakeKeys : M5DeviceKeyStore {
        override fun ensure(alias: String) = Unit
        override fun delete(alias: String) = Unit
        override fun publicKeySpki(alias: String) = ByteArray(91) { 1 }
        override fun publicKeyThumbprintSha256(alias: String) = "a".repeat(64)
        override fun signP1363(alias: String, domainSeparator: String, payloadSha256: ByteArray) =
            ByteArray(64) { 2 }
    }

    private companion object {
        const val SERVER_INSTANCE_ID = "10000000-0000-4000-8000-000000000001"
        const val BINDING_COMMIT_ID = "10000000-0000-4000-8000-000000000002"
        const val PARENT_SESSION_ID = "10000000-0000-4000-8000-000000000003"
        const val SESSION_FAMILY_ID = "10000000-0000-4000-8000-000000000004"
        const val SUCCESSOR_SESSION_ID = "10000000-0000-4000-8000-000000000005"
        const val CURRENT_REFRESH = "c2Vzc2lvbi1yZWZyZXNoLXRva2VuLXdpdGgtNDMtY2hhcnM"
        const val ACCESS_TOKEN = "new-access-token-with-at-least-thirty-two-characters"
        val PROFILE = ServerProfileId("10000000-0000-4000-8000-000000000006")
        val DEVICE_ID = DeviceId("10000000-0000-4000-8000-000000000007")
    }
}
