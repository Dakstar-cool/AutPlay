package app.autplay.application.profilepairing

import app.autplay.data.security.CredentialStore
import app.autplay.data.security.M5DeviceKeyStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.security.SessionRotationUnavailable
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OkHttpProfilePairingPortTest {
    @Test fun onlyNetworkOutagesAllowLeavingWithoutAReceipt() {
        fun failed(kind: PairingConnectionFailure, status: Int?) = PairingNetworkResult.Failure(
            "server_unavailable", connectionIssue = PairingConnectionIssue(kind, UUID.randomUUID().toString(), status),
        ).isServerUnavailable()
        assertTrue(failed(PairingConnectionFailure.TIMEOUT, 200))
        assertTrue(failed(PairingConnectionFailure.TRANSPORT, null))
        assertTrue(failed(PairingConnectionFailure.DNS, null))
        assertFalse(failed(PairingConnectionFailure.TLS, null))
        assertFalse(failed(PairingConnectionFailure.RESPONSE, 200))
        assertFalse(failed(PairingConnectionFailure.TRANSPORT, 401))
        assertTrue(java.io.IOException(java.io.EOFException()).isServerUnreachable())
        assertFalse(javax.net.ssl.SSLException(java.io.EOFException()).isServerUnreachable())
        for (status in listOf(408, 429, 500, 502, 503, 504)) {
            val unavailable = status in listOf(408, 502, 503, 504)
            assertEquals(unavailable, failed(PairingConnectionFailure.HTTP, status))
            assertEquals(unavailable, SessionRotationUnavailable(status).isServerUnreachable())
        }
    }

    @Test fun discoveryRejectsResponseAboveContractBoundBeforeParsing() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("x".repeat(16 * 1024 + 1)))
            val port = port()
            val result = port.discovery(server.url("/").toString().trimEnd('/'))
            val failure = result as PairingNetworkResult.Failure
            val request = server.takeRequest()
            assertEquals("server_unavailable", failure.code)
            assertEquals(PairingConnectionIssue(PairingConnectionFailure.RESPONSE,
                requireNotNull(request.getHeader("X-Request-ID")), 200), failure.connectionIssue)
            assertEquals("/api/v1/pairing/discovery", request.path)
        } finally { server.close() }
    }

    @Test fun lifecycleCarriesBoundedIdempotencyAndExplicitRevokeTarget() {
        val operation = UUID.randomUUID().toString()
        val logout = LifecycleCommand(LifecycleAction.LOGOUT_CURRENT, operation)
        assertEquals(operation, logout.operationId)
        assertFails { LifecycleCommand(LifecycleAction.REVOKE_DEVICE, operation) }
        assertFails { LifecycleCommand(LifecycleAction.LOGOUT_ALL, operation, app.autplay.domain.DeviceId(UUID.randomUUID().toString())) }
        assertTrue(LifecycleCommand(LifecycleAction.REVOKE_DEVICE, operation, app.autplay.domain.DeviceId(UUID.randomUUID().toString())).targetDeviceId != null)
    }

    @Test fun currentLogoutAcceptsBothTerminalOutcomesForItsOwnOperation() = withLifecyclePort { server, port, profile ->
        val command = LifecycleCommand(LifecycleAction.LOGOUT_CURRENT, UUID.randomUUID().toString())
        for (outcome in listOf("APPLIED", "ALREADY_TERMINAL")) {
            server.enqueue(MockResponse().setBody(logoutReceipt(command.operationId, outcome)))
            assertTrue(port.lifecycle(profile, command) is PairingNetworkResult.Success)
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/v1/account/sessions/current/logout", request.path)
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals(command.operationId, body.getValue("operation_id").jsonPrimitive.content)
        }
    }

    @Test fun currentLogoutRejectsUnconfirmedOrUnrelatedSuccessResponses() = withLifecyclePort { server, port, profile ->
        val command = LifecycleCommand(LifecycleAction.LOGOUT_CURRENT, UUID.randomUUID().toString())
        val applied = logoutReceipt(command.operationId, "APPLIED")
        val invalid = listOf(
            "{}",
            logoutReceipt(UUID.randomUUID().toString(), "APPLIED"),
            logoutReceipt(command.operationId, "PENDING"),
            applied.replace("\"v1\"", "\"v2\""),
            applied.replace("\"schema_version\":1", "\"schema_version\":\"1\""),
            applied.replace("2026-12-29T12:00:00Z", "invalid"),
            applied.dropLast(1) + ",\"unexpected\":true}",
        )
        for (receipt in invalid) {
            server.enqueue(MockResponse().setBody(receipt))
            val result = port.lifecycle(profile, command) as PairingNetworkResult.Failure
            val requestId = requireNotNull(server.takeRequest().getHeader("X-Request-ID"))
            assertEquals("server_unavailable", result.code)
            assertEquals(PairingConnectionIssue(PairingConnectionFailure.RESPONSE, requestId, 200), result.connectionIssue)
        }
    }

    @Test fun otherLifecycleCommandsKeepTheirExistingResponseHandling() = withLifecyclePort { server, port, profile ->
        val commands = listOf(
            LifecycleCommand(LifecycleAction.LOGOUT_ALL, UUID.randomUUID().toString()),
            LifecycleCommand(LifecycleAction.REVOKE_DEVICE, UUID.randomUUID().toString(), DeviceId(UUID.randomUUID().toString())),
        )
        for (command in commands) {
            server.enqueue(MockResponse().setBody("{}"))
            assertTrue(port.lifecycle(profile, command) is PairingNetworkResult.Success)
        }
    }

    private fun logoutReceipt(operationId: String, outcome: String) =
        """{"contract_version":"v1","schema_version":1,"operation_id":"$operationId","outcome":"$outcome","terminal_at":"2026-12-29T12:00:00Z"}"""

    private fun withLifecyclePort(
        test: suspend (MockWebServer, OkHttpProfilePairingPort, ServerProfileId) -> Unit,
    ) = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val profile = ServerProfileId(UUID.randomUUID().toString())
            val credentials = StoredCredentials(SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope(accessToken = "a".repeat(32), refreshToken = null, generation = 0),
            ))
            val port = OkHttpProfilePairingPort(
                { server.url("/").toString().trimEnd('/') }, credentials, EmptyKeys, allowUnsafeDevelopmentHttp = true,
            )
            try { test(server, port, profile) } finally { credentials.clear(profile) }
        }
    }

    @Test fun standardApiErrorEnvelopePreservesMachineReadableCode() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(422).setBody(
                    """{"error":{"code":"request_validation_failed","message":"safe","retryable":false,"request_id":"00000000-0000-4000-8000-000000000000"}}""",
                ),
            )
            val result = port().discovery(server.url("/").toString().trimEnd('/'))
            val failure = result as PairingNetworkResult.Failure
            val requestId = requireNotNull(server.takeRequest().getHeader("X-Request-ID"))
            assertEquals(requestId, UUID.fromString(requestId).toString())
            assertEquals("request_validation_failed", failure.code)
            assertEquals(PairingConnectionIssue(PairingConnectionFailure.HTTP, requestId, 422), failure.connectionIssue)
        } finally {
            server.close()
        }
    }

    @Test fun rotationSendsCanonicalRefreshTokenWithoutDoubleEncoding() = runBlocking {
        val server = MockWebServer()
        server.start()
        val profile = ServerProfileId("11111111-1111-4111-8111-111111111111")
        val refresh = "r".repeat(43)
        val next = "n".repeat(43).toByteArray(StandardCharsets.US_ASCII)
        val credentials = StoredCredentials(
            SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope(
                    accessToken = "a".repeat(32),
                    refreshToken = refresh,
                    generation = 0,
                    bindingCommitId = "22222222-2222-4222-8222-222222222222",
                    sessionId = "33333333-3333-4333-8333-333333333333",
                    sessionFamilyId = "44444444-4444-4444-8444-444444444444",
                    sessionGeneration = 0,
                ),
            ),
        )
        try {
            server.enqueue(
                MockResponse()
                    .setHeader("Cache-Control", "no-store")
                    .setHeader("Pragma", "no-cache")
                    .setBody(
                        """{"contract_version":"v1","schema_version":1,"access_token":"${"b".repeat(32)}","parent_session_id":"33333333-3333-4333-8333-333333333333","session_id":"55555555-5555-4555-8555-555555555555","family_id":"44444444-4444-4444-8444-444444444444","generation":1}""",
                    ),
            )
            val keyAlias = "autplay.self.pairing.66666666-6666-4666-8666-666666666666"
            val port = OkHttpProfilePairingPort(
                { if (it == profile) server.url("/").toString().trimEnd('/') else null },
                credentials,
                object : M5DeviceKeyStore by SigningKeys {
                    override fun publicKeyThumbprintSha256(alias: String): String {
                        assertEquals(keyAlias, alias)
                        return SigningKeys.publicKeyThumbprintSha256(alias)
                    }
                    override fun signP1363(alias: String, domainSeparator: String, payloadSha256: ByteArray): ByteArray {
                        assertEquals(keyAlias, alias)
                        return SigningKeys.signP1363(alias, domainSeparator, payloadSha256)
                    }
                    override fun ensure(alias: String) = error("Rotation must not create a replacement key")
                },
                allowUnsafeDevelopmentHttp = true,
            )
            val snapshot = PairingFlowSnapshot(
                generationId = "66666666-6666-4666-8666-666666666666",
                apiOrigin = server.url("/").toString().trimEnd('/'),
                streamOrigin = server.url("/").toString().trimEnd('/'),
                serverProfileId = profile,
                expectedServerInstanceId = "77777777-7777-4777-8777-777777777777",
                expectedIdentityEpoch = 1,
                expectedIdentityThumbprintSha256 = "a".repeat(64),
                expectedUserId = UserId("88888888-8888-4888-8888-888888888888"),
                expectedDeviceId = DeviceId("99999999-9999-4999-8999-999999999999"),
                deviceKeyThumbprintSha256 = "b".repeat(64),
                operationId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                bindingCommitId = "22222222-2222-4222-8222-222222222222",
            )

            val result = port.rotate(
                SessionRotationCommand(
                    snapshot,
                    "33333333-3333-4333-8333-333333333333",
                    0,
                    next.copyOf(),
                    MessageDigest.getInstance("SHA-256").digest(next).joinToString("") { "%02x".format(it.toInt() and 0xff) },
                    deviceKeyAlias = keyAlias,
                ),
            )

            assertTrue(result is PairingNetworkResult.Success)
            val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            assertEquals(refresh, body.getValue("current_refresh_token").jsonPrimitive.content)
        } finally {
            next.fill(0)
            credentials.clear(profile)
            server.close()
        }
    }

    @Test fun profileListsOnlyActiveAndroidDevicesAndActiveSessions() = runBlocking {
        val server = MockWebServer()
        server.start()
        val profile = ServerProfileId("11111111-1111-4111-8111-111111111111")
        val activeDevice = "22222222-2222-4222-8222-222222222222"
        val revokedDevice = "33333333-3333-4333-8333-333333333333"
        val serviceDevice = "44444444-4444-4444-8444-444444444444"
        val credentials = StoredCredentials(
            SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope(
                    accessToken = "a".repeat(32),
                    refreshToken = null,
                    generation = 0,
                ),
            ),
        )
        val port = OkHttpProfilePairingPort(
            { server.url("/").toString().trimEnd('/') },
            credentials,
            EmptyKeys,
            allowUnsafeDevelopmentHttp = true,
        )
        try {
            server.enqueue(
                MockResponse().setBody(
                    """{"devices":[{"device_id":"$activeDevice","device_name":"listener · SM-A556E","platform":"ANDROID","revoked_at":null,"last_seen_at":"2026-09-10T07:12:34Z"},{"device_id":"$revokedDevice","device_name":"listener · old","platform":"ANDROID","revoked_at":"2026-09-01T00:00:00Z"},{"device_id":"$serviceDevice","device_name":"listener · importer","platform":"OTHER","revoked_at":null}]}""",
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    """{"sessions":[{"session_id":"55555555-5555-4555-8555-555555555555","device_id":"$activeDevice","generation":0,"current":true,"absolute_expires_at":"2099-01-01T00:00:00Z","revoked_at":null},{"session_id":"66666666-6666-4666-8666-666666666666","device_id":"$revokedDevice","generation":0,"current":false,"absolute_expires_at":"2099-01-01T00:00:00Z","revoked_at":"2026-09-01T00:00:00Z"},{"session_id":"77777777-7777-4777-8777-777777777777","device_id":"$activeDevice","generation":0,"current":false,"absolute_expires_at":"2020-01-01T00:00:00Z","revoked_at":null}]}""",
                ),
            )

            val devices = port.devices(profile) as PairingNetworkResult.Success<List<DeviceSummary>>
            val sessions = port.sessions(profile) as PairingNetworkResult.Success<List<SessionSummary>>

            assertEquals(listOf("listener · SM-A556E"), devices.value.map { it.label })
            assertEquals(java.time.Instant.parse("2026-09-10T07:12:34Z").toEpochMilli(), devices.value.single().lastSeenAtMs)
            assertEquals(1, sessions.value.size)
            assertTrue(sessions.value.single().current)
        } finally {
            credentials.clear(profile)
            server.close()
        }
    }

    private fun port() = OkHttpProfilePairingPort({ _: ServerProfileId -> null }, EmptyCredentials, EmptyKeys, allowUnsafeDevelopmentHttp = true)
    private fun assertFails(block: () -> Unit) { try { block(); throw AssertionError("expected failure") } catch (_: IllegalArgumentException) {} }
    private object EmptyCredentials : CredentialStore { override suspend fun read(profileId: ServerProfileId): ByteArray? = null; override suspend fun write(profileId: ServerProfileId, material: ByteArray) = Unit; override suspend fun clear(profileId: ServerProfileId) = Unit }
    private object EmptyKeys : M5DeviceKeyStore { override fun publicKeySpki(alias: String) = error("unused"); override fun publicKeyThumbprintSha256(alias: String) = error("unused"); override fun signP1363(alias: String, domainSeparator: String, payloadSha256: ByteArray) = error("unused"); override fun ensure(alias: String) = Unit; override fun delete(alias: String) = Unit }
    private class StoredCredentials(material: ByteArray) : CredentialStore {
        private var value: ByteArray? = material.copyOf()
        override suspend fun read(profileId: ServerProfileId) = if (profileId in app.autplay.data.security.CredentialJournalSlots.all) null else value?.copyOf()
        override suspend fun write(profileId: ServerProfileId, material: ByteArray) { value?.fill(0); value = material.copyOf() }
        override suspend fun clear(profileId: ServerProfileId) { value?.fill(0); value = null }
    }
    private object SigningKeys : M5DeviceKeyStore {
        override fun publicKeySpki(alias: String) = ByteArray(64)
        override fun publicKeyThumbprintSha256(alias: String) = "b".repeat(64)
        override fun signP1363(alias: String, domainSeparator: String, payloadSha256: ByteArray) = ByteArray(64)
        override fun ensure(alias: String) = Unit
        override fun delete(alias: String) = Unit
    }
}
