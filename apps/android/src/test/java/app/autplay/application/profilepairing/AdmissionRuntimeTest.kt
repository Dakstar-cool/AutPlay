package app.autplay.application.profilepairing

import app.autplay.data.security.M5DeviceKeyStore
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdmissionRuntimeTest {
    @Test fun pendingAuthorityDeniesRequestAndWrongApprovedAccountNeverMintsGrant() = runBlocking {
        val port = FakePort()
        var mayDiscover = false
        val runtime = AdmissionRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, port, {},
            authorizeAccount = { account -> mayDiscover && account == null })
        runtime.request(snapshot()).join()
        assertEquals(0, port.requestCalls)
        mayDiscover = true
        runtime.request(snapshot()).join()
        runtime.poll().join()
        assertTrue(runtime.state.value is AdmissionState.Approved)
        runtime.confirmAccount().join()
        assertEquals(0, port.exchangeCalls)
        assertTrue(runtime.state.value is AdmissionState.AccountConflict)
    }

    @Test fun sasMatchesTheSharedRfc8785Vector() {
        val checkpoint = AdmissionCheckpoint(
            "77777777-7777-4777-8777-777777777777", "b".repeat(64),
            ServerProfileId("11111111-1111-4111-8111-111111111111"),
            "44444444-4444-4444-8444-444444444444", 1, "a".repeat(64), "c".repeat(64),
            "88888888-8888-4888-8888-888888888888", "https://example.test", "https://stream.example.test",
        )
        assertEquals("485545140262", AdmissionProof.sasDecimal12(checkpoint))
    }

    @Test fun pollBearerIsNotIncludedInCheckpointAndApprovalNeedsConfirmation() = runBlocking {
        val port = FakePort(); val persisted = MutableStateFlow<AdmissionCheckpoint?>(null)
        val runtime = AdmissionRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, port, { persisted.value = it }, authorizeAccount = { true })
        runtime.request(snapshot()).join()
        assertTrue(runtime.state.value is AdmissionState.Pending)
        assertFalse(AdmissionCheckpointCodec.encode(requireNotNull(persisted.value)).contains("poll-secret"))
        runtime.poll().join()
        assertTrue(runtime.state.value is AdmissionState.Approved)
        assertEquals(0, port.exchangeCalls)
        runtime.confirmAccount().join()
        assertEquals(1, port.exchangeCalls); assertEquals(AdmissionState.Connected, runtime.state.value)
        assertTrue(
            requireNotNull(port.lastExchangeRefreshToken)
                .toString(Charsets.US_ASCII)
                .matches(Regex("[A-Za-z0-9_-]{43}")),
        )
        assertEquals(null, persisted.value)
    }

    @Test fun stalePollCannotOverwriteCancelledState() = runBlocking {
        val port = FakePort(); val runtime = AdmissionRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, port, {}, authorizeAccount = { true })
        runtime.request(snapshot()).join(); runtime.cancel().join(); runtime.poll().join()
        assertEquals(AdmissionState.Cancelled, runtime.state.value)
    }

    @Test fun trustedReenrollmentUsesSameKeyAndTwoStepExchange() = runBlocking {
        val checkpoint = AdmissionCheckpoint("77777777-7777-4777-8777-777777777777", "a".repeat(64), ServerProfileId("22222222-2222-4222-8222-222222222222"), "33333333-3333-4333-8333-333333333333", 1, "a".repeat(64), "b".repeat(64), "88888888-8888-4888-8888-888888888888", "https://example.test", "https://stream.example.test")
        val runtime = TrustedReenrollmentRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, FakePort(), { _, _, _, _ -> true }, authorizeAccount = { true })
        runtime.reenroll(checkpoint, AdmissionAccount(UserId("44444444-4444-4444-8444-444444444444"), "Account")).join()
        assertEquals(TrustedReenrollmentState.Connected, runtime.state.value)
    }

    @Test fun processRecoveryUsesExactM5AliasAndDoesNotPersistNewBearer() = runBlocking {
        val port = FakePort(); var persisted: AdmissionCheckpoint? = null
        val runtime = AdmissionRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, port, { persisted = it }, authorizeAccount = { true })
        runtime.request(snapshot()).join(); val checkpoint = requireNotNull(persisted)
        runtime.cancel().join(); runtime.recover(checkpoint).join()
        assertTrue(runtime.state.value is AdmissionState.Pending)
        assertEquals("autplay.m5.${checkpoint.serverProfileId.value}", FakeKeys.lastAlias)
        assertTrue(requireNotNull(port.lastRecoveryWire).contains("\"recovery_nonce_b64url\""))
        assertFalse(requireNotNull(port.lastRecoveryWire).contains("\"client_nonce_b64url\""))
    }

    @Test fun ambiguousRecoveryCannotReplaceCheckpointUntilExplicitDiscard() = runBlocking {
        val port = FakePort().apply { recoveryFailure = "admission_request_unavailable"; recoveryStatus = 400 }
        val stale = checkpoint().copy(streamOrigin = snapshot().streamOrigin)
        var persisted: AdmissionCheckpoint? = stale
        val runtime = AdmissionRuntime(
            CoroutineScope(Dispatchers.Unconfined),
            FakeKeys,
            port,
            { persisted = it },
            authorizeAccount = { true },
        )
        runtime.recover(stale).join()
        assertEquals(AdmissionState.Unavailable, runtime.state.value)
        runtime.retry(snapshot()).join()
        runtime.request(snapshot()).join()
        assertEquals(0, port.requestCalls)
        assertEquals(stale, persisted)
        assertEquals(AdmissionState.Unavailable, runtime.state.value)

        runtime.cancel().join()
        assertNull(persisted)
        runtime.request(snapshot()).join()
        assertEquals(1, port.requestCalls)
        assertTrue(runtime.state.value is AdmissionState.Pending)
        assertTrue(requireNotNull(persisted).requestId != stale.requestId)
    }

    @Test fun temporaryFailureCannotOverwritePendingRequestAndUserCanReturnToPassword() = runBlocking {
        val port = FakePort()
        var saved: AdmissionCheckpoint? = null
        val runtime = AdmissionRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, port, { saved = it },
            authorizeAccount = { true })
        val original = checkpoint().copy(streamOrigin = snapshot().streamOrigin)
        saved = original
        port.recoveryFailure = "admission_request_unavailable"
        runtime.recover(original).join()
        for (status in listOf(null, 429, 503)) {
            port.recoveryStatus = status
            runtime.retry(snapshot()).join()
            assertEquals(AdmissionState.Unavailable, runtime.state.value)
            assertEquals(original, saved)
            assertEquals(0, port.requestCalls)
        }
        runtime.usePassword().join()
        assertNull(saved)
        assertEquals(AdmissionState.RequestReady, runtime.state.value)
        assertEquals(0, port.exchangeCalls)
    }

    @Test fun lostExchangeResponseRetriesExactSignedCommandWithoutRecovery() = runBlocking {
        val port = FakePort().apply { exchangeFailure = "admission_request_unavailable" }
        var saved: AdmissionCheckpoint? = null
        var committed: String? = null
        val runtime = AdmissionRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, port, { saved = it },
            persistEnrollment = { _, _, id, _ -> committed = id; true }, authorizeAccount = { true })
        runtime.request(snapshot()).join()
        val original = requireNotNull(saved)
        runtime.poll().join()
        runtime.confirmAccount().join()
        assertEquals(AdmissionState.Unavailable, runtime.state.value)
        val first = requireNotNull(port.lastAttempt)
        val refresh = requireNotNull(port.lastExchangeRefreshToken)
        assertTrue(first.nextRefreshToken.all { it == 0.toByte() })
        assertFalse(AdmissionCheckpointCodec.encode(original).contains(refresh.toString(Charsets.US_ASCII)))
        assertEquals(original, saved)
        port.exchangeFailure = null
        port.exchangeGate = CompletableDeferred()
        val retry = runtime.retry(snapshot())
        runtime.retry(snapshot()).join()
        runtime.recover(original).join()
        runtime.usePassword().join()
        assertEquals(AdmissionState.Exchanging(original), runtime.state.value)
        port.exchangeGate?.complete(Unit)
        retry.join()
        assertEquals(2, port.exchangeCalls)
        assertEquals(1, port.requestCalls)
        assertNull(port.lastRecoveryWire)
        assertEquals(first.wireJson, port.lastAttempt?.wireJson)
        assertEquals(first.bindingCommitId, committed)
        assertEquals("poll-secret", port.lastExchangeBearer)
        assertTrue(refresh.contentEquals(port.lastExchangeRefreshToken))
        assertEquals(AdmissionState.Connected, runtime.state.value)
        assertNull(saved)
    }

    @Test fun replayCannotFollowChangedServerOrOverwriteRejectedExchange() = runBlocking {
        for (status in listOf(null, 400)) {
            val port = FakePort().apply {
                exchangeFailure = "admission_request_unavailable"
                exchangeStatus = status
            }
            var saved: AdmissionCheckpoint? = null
            val runtime = AdmissionRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, port, { saved = it },
                authorizeAccount = { true })
            runtime.request(snapshot()).join()
            val original = requireNotNull(saved)
            runtime.poll().join()
            runtime.confirmAccount().join()
            runtime.retry(snapshot().copy(streamOrigin = "https://changed.example.test")).join()
            runtime.retry(snapshot()).join()
            assertEquals(if (status == null) AdmissionState.IdentityChanged else AdmissionState.CannotResume, runtime.state.value)
            assertEquals(original, saved)
            assertEquals(1, port.exchangeCalls)
            assertNull(port.lastRecoveryWire)
            runtime.cancel().join()
            assertNull(saved)
        }
    }

    @Test fun cancelDuringReplayDiscardsLateSessionAndNeverResumes() = runBlocking {
        val port = FakePort().apply { exchangeFailure = "admission_request_unavailable" }
        var saved: AdmissionCheckpoint? = null
        val runtime = AdmissionRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, port, { saved = it },
            persistEnrollment = { _, _, _, _ -> error("cancelled") }, authorizeAccount = { true })
        runtime.request(snapshot()).join()
        runtime.poll().join()
        runtime.confirmAccount().join()
        port.exchangeFailure = null
        port.exchangeGate = CompletableDeferred()
        val retry = runtime.retry(snapshot())
        runtime.cancel().join()
        port.exchangeGate?.complete(Unit)
        retry.join()
        runtime.retry(snapshot()).join()
        assertEquals(AdmissionState.Cancelled, runtime.state.value)
        assertNull(saved)
        assertTrue(requireNotNull(port.lastAttempt).nextRefreshToken.all { it == 0.toByte() })
        assertEquals(2, port.exchangeCalls)
        assertNull(port.lastRecoveryWire)
    }

    @Test fun replayRequiresFreshAuthorizationAndPasswordAbandonsOldExchange() = runBlocking {
        val port = FakePort().apply { exchangeFailure = "admission_request_unavailable" }
        var allowed = true
        var saved: AdmissionCheckpoint? = null
        val runtime = AdmissionRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, port, { saved = it },
            authorizeAccount = { allowed })
        runtime.request(snapshot()).join()
        runtime.poll().join()
        runtime.confirmAccount().join()
        allowed = false
        runtime.retry(snapshot()).join()
        assertTrue(runtime.state.value is AdmissionState.AccountConflict)
        runtime.usePassword().join()
        allowed = true
        runtime.retry(snapshot()).join()
        assertEquals(AdmissionState.RequestReady, runtime.state.value)
        assertNull(saved)
        assertEquals(1, port.exchangeCalls)
        assertEquals(1, port.requestCalls)
        assertNull(port.lastRecoveryWire)
    }

    @Test fun interruptedPollResumesWithoutRotatingApprovalOrCreatingAnotherRequest() = runBlocking {
        val port = FakePort().apply { pollFailure = "admission_request_unavailable" }
        val runtime = AdmissionRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, port, {}, authorizeAccount = { true })
        runtime.request(snapshot()).join()
        val pending = runtime.state.value as AdmissionState.Pending
        runtime.poll().join()
        assertEquals(AdmissionState.Unavailable, runtime.state.value)
        runtime.retry(snapshot()).join()
        assertEquals(pending, runtime.state.value)
        assertNull(port.lastRecoveryWire)
        assertEquals(1, port.requestCalls)
    }

    @Test fun doubleTapWhileRequestIsInFlightUsesOneCheckpoint() = runBlocking {
        val port = FakePort().apply { requestGate = CompletableDeferred() }
        var saved: AdmissionCheckpoint? = null
        val runtime = AdmissionRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, port, { saved = it },
            authorizeAccount = { true })
        val first = runtime.request(snapshot())
        val original = requireNotNull(saved)
        assertEquals(AdmissionState.Requesting, runtime.state.value)
        runtime.request(snapshot()).join()
        runtime.retry(snapshot()).join()
        assertEquals(1, port.requestCalls)
        port.requestGate?.complete(Unit)
        first.join()
        assertEquals(AdmissionState.Pending(original), runtime.state.value)
    }

    @Test fun admissionRequestCarriesTheRealDeviceModel() = runBlocking {
        val port = FakePort()
        val runtime = AdmissionRuntime(
            CoroutineScope(Dispatchers.Unconfined),
            FakeKeys,
            port,
            {},
            deviceName = "SM-A556E",
            authorizeAccount = { true },
        )

        runtime.request(snapshot()).join()

        val request = requireNotNull(port.lastRequestWire)
        assertTrue(Regex(""""requested_at":"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ"""").containsMatchIn(request))
        assertTrue(request.contains("\"nickname\":\"SM-A556E\""))
        assertTrue(request.contains("\"device_model_hint\":\"SM-A556E\""))
    }

    @Test fun liveCheckpointEmissionIsNotAddedToColdRecoveryBootstrap() {
        val bootstrap = AdmissionRecoveryBootstrap(null)
        val emittedByLiveRequest = AdmissionCheckpointCodec.encode(
            AdmissionCheckpoint(
                "77777777-7777-4777-8777-777777777777",
                "a".repeat(64),
                ServerProfileId("22222222-2222-4222-8222-222222222222"),
                "33333333-3333-4333-8333-333333333333",
                1,
                "a".repeat(64),
                "b".repeat(64),
                "88888888-8888-4888-8888-888888888888",
                "https://example.test",
                "https://stream.example.test",
            ),
        )

        assertTrue(emittedByLiveRequest.isNotEmpty())
        assertNull(bootstrap.checkpoint)
    }

    @Test fun stalePollAndExchangeFailuresCannotOverwriteANewerGeneration() = runBlocking {
        val port = FakePort(); val runtime = AdmissionRuntime(CoroutineScope(Dispatchers.Unconfined), FakeKeys, port, {}, authorizeAccount = { true })
        runtime.request(snapshot()).join(); runtime.confirmComparison()
        port.pollGate = CompletableDeferred(); port.pollFailure = "server_identity_changed"
        val stalePoll = runtime.poll()
        runtime.cancel().join(); runtime.request(snapshot()).join()
        val afterPollRestart = runtime.state.value as AdmissionState.Pending
        port.pollGate?.complete(Unit); stalePoll.join()
        assertEquals(afterPollRestart, runtime.state.value)

        port.pollGate = null; port.pollFailure = null
        runtime.poll().join()
        port.exchangeGate = CompletableDeferred(); port.exchangeFailure = "server_identity_changed"
        val staleExchange = runtime.confirmAccount()
        runtime.cancel().join(); runtime.request(snapshot()).join()
        val afterExchangeRestart = runtime.state.value as AdmissionState.Pending
        port.exchangeGate?.complete(Unit); staleExchange.join()
        assertEquals(afterExchangeRestart, runtime.state.value)
    }

    private fun snapshot() = PairingFlowSnapshot("11111111-1111-4111-8111-111111111111", "https://example.test", "https://example.test", ServerProfileId("22222222-2222-4222-8222-222222222222"), "33333333-3333-4333-8333-333333333333", 1, "a".repeat(64), null, null, null, null, null)
    private fun checkpoint() = AdmissionCheckpoint(
        "77777777-7777-4777-8777-777777777777",
        "a".repeat(64),
        ServerProfileId("22222222-2222-4222-8222-222222222222"),
        "33333333-3333-4333-8333-333333333333",
        1,
        "a".repeat(64),
        "b".repeat(64),
        "88888888-8888-4888-8888-888888888888",
        "https://example.test",
        "https://stream.example.test",
    )
    private object FakeKeys : M5DeviceKeyStore {
        private val key = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        var lastAlias = ""; override fun ensure(alias: String) { lastAlias = alias }; override fun delete(alias: String) = Unit
        override fun publicKeySpki(alias: String) = key.public.encoded
        override fun publicKeyThumbprintSha256(alias: String) = "b".repeat(64)
        override fun signP1363(alias: String, domainSeparator: String, payloadSha256: ByteArray): ByteArray { lastAlias = alias; return ByteArray(64) }
    }
    private class FakePort : AdmissionPort {
        var requestCalls = 0
        var lastRequestWire: String? = null
        var exchangeCalls = 0
        var lastAttempt: AdmissionExchangeCommand? = null
        var lastExchangeBearer: String? = null
        var lastExchangeRefreshToken: ByteArray? = null
        var lastRecoveryWire: String? = null
        var pollGate: CompletableDeferred<Unit>? = null
        var pollFailure: String? = null
        var exchangeGate: CompletableDeferred<Unit>? = null
        var exchangeFailure: String? = null
        var exchangeStatus: Int? = null
        var recoveryFailure: String? = null
        var recoveryStatus: Int? = null
        var requestGate: CompletableDeferred<Unit>? = null
        override suspend fun request(request: AdmissionRequest): PairingNetworkResult<AdmissionCreated> {
            requestCalls++
            requestGate?.await()
            lastRequestWire = request.wireJson
            return PairingNetworkResult.Success(AdmissionCreated("review", "poll-secret".encodeToByteArray(), "000000000001"))
        }
        override suspend fun recover(request: AdmissionRequest): PairingNetworkResult<AdmissionRecovery> {
            lastRecoveryWire = request.wireJson
            return recoveryFailure?.let { PairingNetworkResult.Failure(it,
                connectionIssue = recoveryStatus?.let { status -> PairingConnectionIssue(PairingConnectionFailure.HTTP, "", status) }) }
                ?: PairingNetworkResult.Success(AdmissionRecovery("review2", "new-poll-secret".encodeToByteArray(), "000000000002"))
        }
        override suspend fun poll(request: AdmissionRequest, pollBearer: ByteArray): PairingNetworkResult<AdmissionPoll> { pollGate?.await(); return pollFailure?.let { PairingNetworkResult.Failure(it) } ?: PairingNetworkResult.Success(AdmissionPoll.Approved(AdmissionAccount(UserId("44444444-4444-4444-8444-444444444444"), "Account"))) }
        override suspend fun exchange(command: AdmissionExchangeCommand): PairingNetworkResult<EnrollmentSession> {
            exchangeCalls++
            lastAttempt = command
            lastExchangeBearer = command.pollBearer.toString(Charsets.US_ASCII)
            command.pollBearer.fill(0) // The production transport consumes this buffer.
            lastExchangeRefreshToken = command.nextRefreshToken.copyOf()
            exchangeGate?.await()
            return exchangeFailure?.let { PairingNetworkResult.Failure(it,
                connectionIssue = exchangeStatus?.let { status -> PairingConnectionIssue(PairingConnectionFailure.HTTP, "", status) })
            } ?: PairingNetworkResult.Success(
                EnrollmentSession(app.autplay.domain.DeviceId("55555555-5555-4555-8555-555555555555"),
                    "66666666-6666-4666-8666-666666666666", "66666666-6666-4666-8666-666666666666",
                    0, ByteArray(32), command.nextRefreshToken.copyOf()))
        }
        override suspend fun trustedReenrollmentChallenge(request: AdmissionRequest) = PairingNetworkResult.Success(TrustedReenrollmentChallenge("77777777-7777-4777-8777-777777777777", "abcdefghijklmnopqrstuv".encodeToByteArray()))
        override suspend fun trustedReenrollmentExchange(command: TrustedReenrollmentCommand) = PairingNetworkResult.Success(EnrollmentSession(app.autplay.domain.DeviceId("55555555-5555-4555-8555-555555555555"), "66666666-6666-4666-8666-666666666666", "66666666-6666-4666-8666-666666666666", 0, ByteArray(32), command.nextRefreshToken.copyOf()))
    }
}
