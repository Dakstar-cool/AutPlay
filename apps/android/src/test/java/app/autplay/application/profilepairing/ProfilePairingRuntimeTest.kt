package app.autplay.application.profilepairing

import app.autplay.application.profilebinding.M5BindingMaterializationCoordinator
import app.autplay.application.profilebinding.M5LocalIntentMaterializer
import app.autplay.application.profilebinding.PendingLocalIntentSummary
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.CredentialJournalSlots
import app.autplay.data.security.M5DeviceKeyStore
import app.autplay.data.security.M5SessionRotationClient
import app.autplay.data.security.SettingsM5RotationContextResolver
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.M5TrustEvidence
import app.autplay.data.settings.AccountRecoverySetupCheckpoint
import app.autplay.data.settings.M5BindingCheckpoint
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfilePairingRuntimeTest {
    private suspend fun connectedDeviceRuntime(port: FakePort): ProfilePairingRuntime {
        val runtime = Fixture(port).runtime
        runtime.startDiscovery(API_ORIGIN).join()
        runtime.confirmTrust()
        runtime.exchangeInvitation(invitation()).join()
        runtime.chooseLocalData(review = false).join()
        kotlinx.coroutines.withTimeout(2_000) { runtime.state.first { it.devices.isNotEmpty() } }
        return runtime
    }

    @Test fun authorizationsBelongToRegistrationsEvenWhenAllFourPhonesHaveTheSameLabel() = runBlocking {
        val ids = listOf(DEVICE) + (2..5).map { DeviceId("00000000-0000-4000-8000-00000000000$it") }
        val port = FakePort(
            registrations = ids.take(4).map { DeviceSummary(it, "Galaxy", false) },
            authorizations = ids.mapIndexed { i, id -> SessionSummary("session-$i", id, 0, i == 0) } +
                SessionSummary("session-0", DEVICE, 0, true),
        )
        val installations = connectedDeviceRuntime(port).state.value.devices
        assertEquals(ids.take(4), installations.map { it.deviceId })
        assertEquals(listOf(1, 1, 1, 1), installations.map { it.authorizationCount })
        assertEquals(DEVICE, installations.single { it.current }.deviceId)
    }

    @Test fun registrationsCanHaveSeveralOrNoActiveSessions() = runBlocking {
        val other = DeviceId("00000000-0000-4000-8000-000000000002")
        val port = FakePort(
            registrations = listOf(DeviceSummary(DEVICE, "A", false), DeviceSummary(other, "B", false)),
            authorizations = listOf(SessionSummary("a", DEVICE, 0, true), SessionSummary("b", DEVICE, 0, false)),
        )
        val devices = connectedDeviceRuntime(port).state.value.devices
        assertEquals(mapOf(DEVICE to 2, other to 0), devices.associate { it.deviceId to it.authorizationCount })
    }

    @Test fun unavailableSessionsKeepDevicesAndDoNotImplySignOut() = runBlocking {
        val port = FakePort(
            registrations = listOf(DeviceSummary(DEVICE, "A", false)),
            sessionsResult = { PairingNetworkResult.Failure("server_unavailable") },
        )
        val device = connectedDeviceRuntime(port).state.value.devices.single()
        assertTrue(device.current)
        assertNull(device.authorizationCount)
    }

    @Test fun delayedSessionResponseCannotRestoreALaterRevokedDevice() = runBlocking {
        val first = DeviceId("00000000-0000-4000-8000-000000000002")
        val second = DeviceId("00000000-0000-4000-8000-000000000003")
        val devices = listOf(DEVICE, first, second).map { DeviceSummary(it, "A", false) }.toMutableList()
        val delayedRefresh = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()
        val port = FakePort(
            registrations = devices,
            sessionsResult = {
                if (devices.size == 2) {
                    delayedRefresh.complete(currentCoroutineContext().job)
                    release.await()
                    PairingNetworkResult.Failure("server_unavailable")
                } else {
                    PairingNetworkResult.Success(listOf(SessionSummary("a", DEVICE, 0, true)))
                }
            },
            lifecycleResult = { command ->
                devices.removeAll { it.deviceId == command.targetDeviceId }
                PairingNetworkResult.Success(Unit)
            },
        )
        val runtime = connectedDeviceRuntime(port)
        try {
            assertTrue(runtime.performConfirmedLifecycle(RuntimeLifecycleAction.REVOKE_CURRENT_DEVICE, null, null, first))
            kotlinx.coroutines.withTimeout(2_000) { delayedRefresh.await() }
            assertTrue(runtime.performConfirmedLifecycle(RuntimeLifecycleAction.REVOKE_CURRENT_DEVICE, null, null, second))
        } finally {
            release.complete(Unit)
        }
        kotlinx.coroutines.withTimeout(2_000) { delayedRefresh.await().join() }
        val remaining = runtime.state.value.devices.single()
        assertEquals(DEVICE, remaining.deviceId)
        assertEquals(1, remaining.authorizationCount)
    }

    @Test fun revokingAnotherInstallationReloadsRegistrationsAndSessionsWithoutReconnecting() = runBlocking {
        val old = DeviceId("00000000-0000-4000-8000-000000000002")
        val added = DeviceId("00000000-0000-4000-8000-000000000003")
        val registrations = mutableListOf(DeviceSummary(DEVICE, "A", false), DeviceSummary(old, "B", false))
        val authorizations = mutableListOf(SessionSummary("a", DEVICE, 0, true), SessionSummary("b", old, 0, false))
        val port = FakePort(
            registrations = registrations,
            authorizations = authorizations,
            lifecycleResult = { command ->
                assertEquals(LifecycleAction.REVOKE_DEVICE, command.action)
                assertEquals(old, command.targetDeviceId)
                registrations.removeAll { it.deviceId == old }
                authorizations.removeAll { it.deviceId == old }
                PairingNetworkResult.Success(Unit)
            },
        )
        val fixture = Fixture(port)
        val runtime = fixture.runtime
        runtime.startDiscovery(API_ORIGIN).join()
        runtime.confirmTrust()
        runtime.exchangeInvitation(invitation()).join()
        runtime.chooseLocalData(review = false).join()
        val before = kotlinx.coroutines.withTimeout(2_000) { runtime.state.first { it.devices.size == 2 } }
        assertEquals(listOf(DEVICE, old), before.devices.map { it.deviceId })
        val binding = requireNotNull(fixture.settings.value.m5Binding)
        registrations += DeviceSummary(added, "C", false)
        authorizations += SessionSummary("c", added, 0, false)

        assertTrue(runtime.performConfirmedLifecycle(RuntimeLifecycleAction.REVOKE_CURRENT_DEVICE, null, null, old))
        val after = kotlinx.coroutines.withTimeout(2_000) {
            runtime.state.first { state -> state.devices.any { it.deviceId == added } }
        }
        assertEquals(listOf(DEVICE, added), after.devices.map { it.deviceId })
        assertEquals(listOf(1, 1), after.devices.map { it.authorizationCount })
        assertEquals(DEVICE, after.devices.single { it.current }.deviceId)
        assertEquals(before.pairing, after.pairing)
        assertEquals(binding, fixture.settings.value.m5Binding)
        assertNull(after.pendingLifecycle)
        assertNull(after.lastUnknownLifecycle)
    }

    @Test fun connectionFinishesWhileDeviceListIsStillLoading() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val fixture = Fixture(FakePort(devicesGate = gate))
        try {
            fixture.runtime.startDiscovery(API_ORIGIN).join()
            fixture.runtime.confirmTrust()
            fixture.runtime.exchangeInvitation(invitation()).join()
            kotlinx.coroutines.withTimeout(2_000) { fixture.runtime.chooseLocalData(review = false).join() }
            assertTrue(fixture.runtime.state.value.pairing is PairingState.Connected)
        } finally { gate.complete(Unit) }
    }

    @Test fun capabilityFailureKeepsTheRequestCodeForRetry() = runBlocking {
        val issue = PairingConnectionIssue(PairingConnectionFailure.HTTP, GENERATION_ID, 503)
        val fixture = Fixture(FakePort(initialCapabilitiesFailure = "server_unavailable", capabilityIssue = issue))
        fixture.runtime.startDiscovery(API_ORIGIN).join()
        fixture.runtime.confirmTrust()
        fixture.runtime.exchangeInvitation(invitation()).join()
        fixture.runtime.chooseLocalData(review = false).join()
        assertEquals(issue, fixture.runtime.state.value.connectionIssue)
        fixture.runtime.retry().join()
        assertTrue(fixture.runtime.state.value.pairing is PairingState.Connected)
        assertNull(fixture.runtime.state.value.connectionIssue)
    }

    @Test fun encryptedRootWithoutMarkersGuardsQrAndEveryLocalExitUntilScopedRotationDetach() = runBlocking {
        val fixture = Fixture()
        val password = "portable guard fixture phrase!".toCharArray()
        val created = try {
            app.autplay.application.portableaccount.PortableAccountCrypto.create("guard_user", password, USER.value)
        } finally { password.fill('\u0000') }
        created.use {
            val document = it.document.encode()
            val savedRoot = try { SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope(
                "portable-account", null, 0, portableAccountDocument = document.toString(Charsets.UTF_8),
            )) } finally { document.fill(0) }
            try {
                fixture.credentials.write(CredentialJournalSlots.portableAccount, savedRoot)
                assertNull(fixture.settings.value.portableAccountId)
                fixture.runtime.startDiscovery(API_ORIGIN).join()
                fixture.runtime.confirmTrust()
                assertEquals(1, fixture.port.discoveryCalls)
                fixture.runtime.exchangeInvitation(invitation().replace(USER.value, "c87746b0-2d32-420b-b20e-ec8052a6579f")).join()
                assertEquals(0, fixture.port.exchangeCalls)
                fixture.runtime.startDiscovery(API_ORIGIN).join()
                fixture.runtime.confirmTrust()
                fixture.runtime.exchangeInvitation(invitation()).join()
                fixture.runtime.chooseLocalData(review = false).join()
                val connected = fixture.runtime.state.value.pairing as PairingState.Connected
                assertEquals(1, fixture.port.exchangeCalls)
                val binding = requireNotNull(fixture.settings.value.m5Binding)
                for (action in RuntimeLifecycleAction.entries) {
                    assertFalse(fixture.runtime.performConfirmedLifecycle(action, null, null))
                    assertEquals(binding, fixture.settings.value.m5Binding)
                }
                fixture.runtime.cancelFirstBinding().join()
                assertEquals(binding, fixture.settings.value.m5Binding)
                assertFalse(fixture.runtime.detachAfterPortableRootRotation(USER.value, connected.snapshot.serverProfileId, "stale-commit"))
                assertEquals(binding, fixture.settings.value.m5Binding)
                assertTrue(fixture.runtime.detachAfterPortableRootRotation(USER.value, connected.snapshot.serverProfileId, binding.bindingCommitId))
                assertTrue(fixture.runtime.detachAfterPortableRootRotation(USER.value, connected.snapshot.serverProfileId, binding.bindingCommitId))
                assertNull(fixture.settings.value.m5Binding)
                val retained = requireNotNull(fixture.credentials.read(CredentialJournalSlots.portableAccount))
                try {
                    val envelope = SessionCredentialEnvelopeCodec.decode(retained)
                    val retainedDocument = app.autplay.application.portableaccount.PortableAccountDocument.parse(
                        requireNotNull(envelope.portableAccountDocument).toByteArray(Charsets.UTF_8))
                    assertEquals(created.document.keyThumbprint, retainedDocument.keyThumbprint)
                    assertEquals(created.document.accountId, retainedDocument.accountId)
                    assertNotNull(envelope.portableAccountLineage)
                } finally { retained.fill(0) }
            } finally { savedRoot.fill(0) }
        }
    }

    @Test fun connectingToEnteredHttpsOriginSkipsComparisonAndAliasNeedsConfirmation() = runBlocking {
        val direct = Fixture()
        assertTrue(direct.runtime.connectToServer(API_ORIGIN.removePrefix("https://")))
        assertTrue(direct.runtime.state.value.trustConfirmed)
        val alias = Fixture()
        assertFalse(alias.runtime.connectToServer("https://alias.example"))
        assertFalse(alias.runtime.state.value.trustConfirmed)
        assertTrue(alias.runtime.connectToServer("https://alias.example") { it.apiOrigin == API_ORIGIN })
    }

    @Test fun encryptedPortablePendingBlocksDiscoveryAndCannotReleaseUntilJournalRemoved() = runBlocking {
        val fixture = Fixture()
        val pending = "opaque-pending-even-if-corrupted".toByteArray()
        fixture.credentials.write(CredentialJournalSlots.portableEnrollment, pending)
        fixture.runtime.startDiscovery(API_ORIGIN).join()
        assertEquals(0, fixture.port.discoveryCalls)
        assertArrayEquals(pending, fixture.credentials.read(CredentialJournalSlots.portableEnrollment))
        assertTrue(fixture.firstBindGate.reserve(FirstBindCeremonyOwner.PORTABLE_ACCOUNT))
        assertTrue(runCatching { fixture.runtime.releaseExpiredPortableEnrollment(publicSnapshot()) }.isFailure)
        assertTrue(fixture.firstBindGate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT))
        fixture.credentials.clear(CredentialJournalSlots.portableEnrollment)
        assertTrue(fixture.runtime.releaseExpiredPortableEnrollment(publicSnapshot()))
        fixture.runtime.startDiscovery(API_ORIGIN).join()
        assertEquals(1, fixture.port.discoveryCalls)
    }

    @Test fun signingOutRetainsLegacyDeviceKeyForTheSameAccountAndServer() = runBlocking {
        val binding = M5BindingCheckpoint(
            BINDING_COMMIT_ID, PROFILE.value, 1, IDENTITY_THUMBPRINT,
            KEY_ALIAS, SESSION_ID, SESSION_FAMILY_ID, 0,
        )
        val fixture = Fixture(initialSettings = NonSecretSettings(
            activeServerProfileId = PROFILE, activeUserId = USER, deviceId = DEVICE, m5Binding = binding,
        ))

        assertTrue(fixture.runtime.signOutOnDevice(PROFILE, BINDING_COMMIT_ID))

        val signedOut = fixture.settings.value
        assertNull(signedOut.m5Binding)
        val scope = app.autplay.data.settings.signedInDeviceKeyScope(PROFILE.value, IDENTITY_THUMBPRINT, USER)
        assertEquals(mapOf(scope to KEY_ALIAS), signedOut.signedInDeviceKeys)
    }

    @Test fun staleActiveBindingDeactivatesWithoutErasingReservedJournal() = runBlocking {
        for (slot in CredentialJournalSlots.all + listOf(CredentialJournalSlots.trainingConsentProfile(PROFILE, USER.value, API_ORIGIN), ServerProfileId("ad5c0e5e-0000-8000-8000-000000000001"))) {
            val fixture = Fixture(initialSettings = NonSecretSettings(
                activeServerProfileId = slot, activeUserId = USER, deviceId = DEVICE,
                m5Binding = M5BindingCheckpoint(BINDING_COMMIT_ID, slot.value, 1, IDENTITY_THUMBPRINT,
                    KEY_ALIAS, SESSION_ID, SESSION_FAMILY_ID, 0),
            ))
            val journal = SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope(
                accessToken = "journal-fixture!", refreshToken = null, generation = 0, refreshPending = true,
                accountRecoveryRole = "SOURCE", accountRecoveryPending = "{}",
            ))
            fixture.credentials.write(slot, journal)
            fixture.runtime.recoverAndRefresh()
            assertNull(fixture.settings.value.activeServerProfileId)
            assertNull(fixture.settings.value.m5Binding)
            assertArrayEquals(journal, fixture.credentials.read(slot))
            assertEquals(0, fixture.port.exchangeCalls)
        }
    }

    @Test fun sharedBindingRejectsAllReservedProfilesWithoutOverwriteOrExceptionCleanup() = runBlocking {
        for (slot in CredentialJournalSlots.all + listOf(CredentialJournalSlots.trainingConsentProfile(PROFILE, USER.value, API_ORIGIN), ServerProfileId("ad5c0e5e-0000-8000-8000-000000000001"))) {
            for (owner in listOf(FirstBindCeremonyOwner.PUBLIC_ACCESS, FirstBindCeremonyOwner.SELF_DEVICE_PAIRING, FirstBindCeremonyOwner.ACCOUNT_RECOVERY)) {
                val fixture = Fixture()
                val original = "saved-journal-fixture!".toByteArray()
                fixture.credentials.write(slot, original)
                assertTrue(fixture.firstBindGate.reserve(owner))
                val snapshot = publicSnapshot().copy(serverProfileId = slot, expectedServerInstanceId = slot.value)
                val session = publicSession()
                val result = when (owner) {
                    FirstBindCeremonyOwner.PUBLIC_ACCESS -> fixture.runtime.completePublicAccountRegistration(snapshot, KEY_ALIAS, session, IDENTITY_SPKI.copyOf())
                    FirstBindCeremonyOwner.SELF_DEVICE_PAIRING -> fixture.runtime.completeSelfDevicePairing(snapshot, KEY_ALIAS, session, IDENTITY_SPKI.copyOf())
                    else -> fixture.runtime.completeAccountRecovery(snapshot, KEY_ALIAS, session, IDENTITY_SPKI.copyOf())
                }
                assertFalse(result)
                assertArrayEquals(original, fixture.credentials.read(slot))
                assertNull(fixture.settings.value.m5Binding)
                assertTrue(session.accessToken.all { it == 0.toByte() })
                assertTrue(session.refreshToken.all { it == 0.toByte() })
            }
        }
    }

    @Test fun staleM5CheckpointCannotReplayOrEraseAnyReservedJournal() = runBlocking {
        for (slot in CredentialJournalSlots.all + listOf(CredentialJournalSlots.trainingConsentProfile(PROFILE, USER.value, API_ORIGIN), ServerProfileId("ad5c0e5e-0000-8000-8000-000000000001"))) {
            val pending = pendingFixture()
            val checkpoint = requireNotNull(pending.settings.m5PendingExchangeCheckpoint).replace(PROFILE.value, slot.value)
            for (cancel in listOf(false, true)) {
                val fixture = Fixture(initialSettings = pending.settings.copy(m5PendingExchangeCheckpoint = checkpoint))
                val original = "saved-journal-fixture!".toByteArray()
                fixture.credentials.write(slot, original)
                if (cancel) fixture.runtime.cancel() else fixture.runtime.recoverAndRefresh()
                assertArrayEquals(original, fixture.credentials.read(slot))
                assertEquals(0, fixture.port.exchangeCalls)
                assertNull(fixture.settings.value.m5Binding)
            }
        }
    }

    @Test
    fun publicReservationPreventsOrdinaryM5DiscoveryFromStarting() = runBlocking {
        val fixture = Fixture()
        assertTrue(fixture.firstBindGate.reserve(FirstBindCeremonyOwner.PUBLIC_ACCESS))

        fixture.runtime.startDiscovery(API_ORIGIN).join()

        assertEquals(0, fixture.port.discoveryCalls)
        assertTrue(fixture.runtime.state.value.pairing is PairingState.NotConnected)
    }

    @Test
    fun processDeathPublicPendingPreventsOrdinaryM5AndPreservesExactReplayEnvelope() = runBlocking {
        val credentials = FakeCredentials()
        credentials.write(PROFILE, publicPendingEnvelope())
        val before = requireNotNull(credentials.read(PROFILE))
        val restarted = Fixture(credentials = credentials)

        restarted.runtime.startDiscovery(API_ORIGIN).join()

        assertEquals(0, restarted.port.discoveryCalls)
        assertTrue(restarted.runtime.state.value.pairing is PairingState.Blocked)
        val after = requireNotNull(credentials.read(PROFILE))
        try {
            assertArrayEquals(before, after)
        } finally {
            before.fill(0)
            after.fill(0)
        }
    }
    @Test
    fun explicitTrustRegistersDiscoveryOriginForAdmission() = runBlocking {
        val fixture = Fixture()

        fixture.runtime.startDiscovery(API_ORIGIN).join()

        assertTrue(fixture.registeredOrigins.isEmpty())
        fixture.runtime.confirmTrust()
        val snapshot = fixture.runtime.state.value.pairing as PairingState.AwaitingTrust
        assertEquals(
            listOf(snapshot.snapshot.serverProfileId to API_ORIGIN),
            fixture.registeredOrigins,
        )
    }

    @Test
    fun exchangeIsDeniedBeforeExplicitTrust() = runBlocking {
        val fixture = Fixture()
        fixture.runtime.startDiscovery(API_ORIGIN).join()
        fixture.runtime.exchangeInvitation(invitation()).join()
        assertEquals(0, fixture.port.exchangeCalls)
        assertTrue(fixture.runtime.state.value.pairing is PairingState.AwaitingTrust)
    }

    @Test
    fun delayedDiscoveryCannotOverwriteCancelledState() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val fixture = Fixture(FakePort(discoveryGate = gate))
        val discovery = fixture.runtime.startDiscovery(API_ORIGIN)
        fixture.runtime.cancel()
        gate.complete(Unit)
        discovery.join()
        assertEquals(PairingState.Cancelled, fixture.runtime.state.value.pairing)
    }

    @Test
    fun expiredInvitationNeverReachesTransport() = runBlocking {
        val fixture = Fixture()
        fixture.runtime.startDiscovery(API_ORIGIN).join()
        fixture.runtime.confirmTrust()
        fixture.runtime.exchangeInvitation(invitation(expiresAt = "2000-01-01T00:00:00Z")).join()
        assertEquals(0, fixture.port.exchangeCalls)
        assertEquals(
            PairingState.Blocked(PairingFailure.AUTH_ATTENTION_REQUIRED),
            fixture.runtime.state.value.pairing,
        )
    }

    @Test
    fun accountDeviceAndLocalChoiceAreConfirmedBeforeExchange() = runBlocking {
        val fixture = Fixture()
        fixture.runtime.startDiscovery(API_ORIGIN).join()
        fixture.runtime.confirmTrust()

        fixture.runtime.exchangeInvitation(invitation()).join()

        assertEquals(0, fixture.port.exchangeCalls)
        assertTrue(fixture.runtime.state.value.pairing is PairingState.AwaitingConfirmation)
        assertEquals("Owner", fixture.runtime.state.value.accountLabel)
        assertEquals("Test device", fixture.runtime.state.value.deviceLabel)

        fixture.runtime.chooseLocalData(review = false).join()

        assertEquals(1, fixture.port.exchangeCalls)
        assertTrue(fixture.runtime.state.value.pairing is PairingState.Connected)
        assertEquals("KEEP_LOCAL", fixture.settings.value.m5LocalDataDecision)
        assertNull(fixture.settings.value.accountRecoverySetup)
    }

    @Test
    fun coldAdmissionRecoveryReestablishesTrustAndPersistsOrdinaryM5Binding() = runBlocking {
        val fixture = Fixture(FakePort(wipeSeedInput = true))
        val checkpoint = AdmissionCheckpoint(
            requestId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
            requestSha256 = "c".repeat(64),
            serverProfileId = PROFILE,
            serverInstanceId = SERVER_INSTANCE_ID,
            identityEpoch = 1,
            identityThumbprintSha256 = IDENTITY_THUMBPRINT,
            deviceKeyThumbprintSha256 = DEVICE_THUMBPRINT,
            generationId = GENERATION_ID,
            apiOrigin = API_ORIGIN,
            streamOrigin = STREAM_ORIGIN,
        )

        assertTrue(fixture.runtime.recoverAdmissionTrust(checkpoint))
        assertTrue(fixture.port.identitySeeded)
        assertTrue(fixture.runtime.state.value.trustConfirmed)
        assertTrue(fixture.runtime.state.value.pairing is PairingState.AwaitingTrust)

        val stored = fixture.runtime.completeAdmissionEnrollment(
            checkpoint,
            AdmissionAccount(USER, "Owner"),
            BINDING_COMMIT_ID,
            EnrollmentSession(
                DEVICE,
                SESSION_ID,
                SESSION_FAMILY_ID,
                0,
                "access".toByteArray(StandardCharsets.US_ASCII),
                REFRESH_TOKEN.copyOf(),
            ),
        )

        assertTrue(stored)
        assertEquals(PROFILE, fixture.settings.value.activeServerProfileId)
        assertEquals(USER, fixture.settings.value.activeUserId)
        assertEquals(DEVICE, fixture.settings.value.deviceId)
        assertEquals(BINDING_COMMIT_ID, fixture.settings.value.m5Binding?.bindingCommitId)
        assertTrue(fixture.runtime.state.value.pairing is PairingState.Connected)
        assertEquals(
            Base64.getEncoder().encodeToString(IDENTITY_SPKI),
            fixture.settings.value.m5TrustEvidence?.identityPublicKeySpkiB64,
        )
    }

    @Test
    fun cancellingDelayedColdAdmissionTrustRecoveryCannotRestorePairing() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val fixture = Fixture(FakePort(discoveryGate = gate))
        val checkpoint = admissionCheckpoint()

        val recovery = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.runtime.recoverAdmissionTrust(checkpoint)
        }
        fixture.runtime.cancel()
        gate.complete(Unit)

        assertFalse(recovery.await())
        assertEquals(PairingState.Cancelled, fixture.runtime.state.value.pairing)
    }

    @Test
    fun profileCancellationClearsAdmissionCheckpointAndDeletesItsExactKey() = runBlocking {
        val checkpoint = admissionCheckpoint()
        val fixture = Fixture(
            initialSettings = NonSecretSettings(
                m5AdmissionCheckpoint = AdmissionCheckpointCodec.encode(checkpoint),
            ),
        )

        fixture.runtime.cancel()

        assertNull(fixture.settings.value.m5AdmissionCheckpoint)
        assertTrue(KEY_ALIAS in fixture.keys.deletedAliases)
    }

    @Test
    fun committedBindingWinsOverCrashStaleAdmissionCheckpointOnRestart() = runBlocking {
        val checkpoint = admissionCheckpoint()
        val encoded = AdmissionCheckpointCodec.encode(checkpoint)
        val binding = M5BindingCheckpoint(
            BINDING_COMMIT_ID,
            SERVER_INSTANCE_ID,
            1,
            IDENTITY_THUMBPRINT,
            KEY_ALIAS,
            SESSION_ID,
            SESSION_FAMILY_ID,
            0,
        )
        val fixture = Fixture(
            initialSettings = NonSecretSettings(
                activeServerProfileId = PROFILE,
                activeUserId = USER,
                deviceId = DEVICE,
                serverBaseUrl = API_ORIGIN,
                streamBaseUrl = STREAM_ORIGIN,
                m5Binding = binding,
                m5TrustEvidence = M5TrustEvidence(
                    identityPublicKeySpkiB64 = Base64.getEncoder().encodeToString(IDENTITY_SPKI),
                    serverLabelHint = "Test server",
                ),
                m5LocalDataDecision = "KEEP_LOCAL",
                m5AdmissionCheckpoint = encoded,
            ),
        )
        fixture.credentials.write(
            PROFILE,
            SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope(
                    accessToken = "access",
                    refreshToken = REFRESH_TOKEN.toString(StandardCharsets.US_ASCII),
                    generation = 0,
                    bindingCommitId = BINDING_COMMIT_ID,
                    sessionId = SESSION_ID,
                    sessionFamilyId = SESSION_FAMILY_ID,
                    sessionGeneration = 0,
                ),
            ),
        )
        val bootstrap = AdmissionRecoveryBootstrap(encoded, preferExistingBinding = true)

        assertTrue(
            bootstrap.restoreExistingBindingIfPresent(fixture.runtime) {
                fixture.settings.update(fixture.settings.value.copy(m5AdmissionCheckpoint = null))
            },
        )

        assertNull(fixture.settings.value.m5AdmissionCheckpoint)
        assertTrue(fixture.runtime.state.value.pairing is PairingState.Connected)
        assertEquals(BINDING_COMMIT_ID, fixture.settings.value.m5Binding?.bindingCommitId)
    }

    @Test
    fun cancelWhilePendingSecretWriteCannotPublishOrReplayBinding() = runBlocking {
        val gatedCredentials = GatedCredentials()
        val fixture = Fixture(credentials = gatedCredentials)
        fixture.runtime.startDiscovery(API_ORIGIN).join()
        fixture.runtime.confirmTrust()
        fixture.runtime.exchangeInvitation(invitation()).join()

        val enrollment = async { fixture.runtime.chooseLocalData(review = false).join() }
        gatedCredentials.writeStarted.await()
        fixture.runtime.cancel()
        gatedCredentials.releaseWrite.complete(Unit)
        enrollment.await()

        assertEquals(PairingState.Cancelled, fixture.runtime.state.value.pairing)
        assertEquals(0, fixture.port.exchangeCalls)
        assertNull(fixture.settings.value.m5PendingExchangeCheckpoint)
        assertTrue(fixture.settings.value.m5CancelledPairingGenerationId != null)
        assertNull(gatedCredentials.read(fixture.settings.value.activeServerProfileId ?: PROFILE))

        fixture.runtime.recoverAndRefresh()
        assertEquals(0, fixture.port.exchangeCalls)
        assertNull(fixture.settings.value.m5Binding)
    }

    @Test
    fun cancelAfterBindingCommitRollsBackMatchingActiveBinding() = runBlocking {
        val releaseCapabilities = CompletableDeferred<Unit>()
        val port = FakePort(capabilitiesGate = releaseCapabilities)
        val fixture = Fixture(port)
        fixture.runtime.startDiscovery(API_ORIGIN).join()
        fixture.runtime.confirmTrust()
        fixture.runtime.exchangeInvitation(invitation()).join()

        val enrollment = async { fixture.runtime.chooseLocalData(review = false).join() }
        port.capabilitiesStarted.await()
        val activeProfile = requireNotNull(fixture.settings.value.activeServerProfileId)
        val activeAlias = requireNotNull(fixture.settings.value.m5Binding).deviceKeyAlias

        fixture.runtime.cancel()
        releaseCapabilities.complete(Unit)
        enrollment.await()

        assertEquals(PairingState.Cancelled, fixture.runtime.state.value.pairing)
        assertNull(fixture.settings.value.activeServerProfileId)
        assertNull(fixture.settings.value.activeUserId)
        assertNull(fixture.settings.value.deviceId)
        assertNull(fixture.settings.value.m5Binding)
        assertNull(fixture.settings.value.m5TrustEvidence)
        assertNull(fixture.settings.value.m5LocalDataDecision)
        assertNull(fixture.credentials.read(activeProfile))
        assertTrue(activeAlias in fixture.keys.deletedAliases)
        assertEquals(listOf(activeProfile), fixture.purgedProfiles)
    }

    @Test
    fun partialBindingRecoveryPurgesRecommendationContextBeforeClearingAuthority() = runBlocking {
        val checkpoint = M5BindingCheckpoint(
            BINDING_COMMIT_ID,
            SERVER_INSTANCE_ID,
            1,
            IDENTITY_THUMBPRINT,
            KEY_ALIAS,
            SESSION_ID,
            SESSION_FAMILY_ID,
            0,
        )
        val fixture = Fixture(
            initialSettings = NonSecretSettings(
                activeServerProfileId = PROFILE,
                activeUserId = USER,
                deviceId = DEVICE,
                serverBaseUrl = API_ORIGIN,
                streamBaseUrl = STREAM_ORIGIN,
                m5Binding = checkpoint,
            ),
        )

        fixture.runtime.recoverAndRefresh()

        assertEquals(listOf(PROFILE), fixture.purgedProfiles)
        assertNull(fixture.settings.value.activeServerProfileId)
        assertNull(fixture.settings.value.activeUserId)
        assertNull(fixture.settings.value.deviceId)
        assertNull(fixture.settings.value.m5Binding)
    }

    @Test
    fun corruptedBindingCredentialPurgesRecommendationContextFailClosed() = runBlocking {
        val checkpoint = M5BindingCheckpoint(
            BINDING_COMMIT_ID,
            SERVER_INSTANCE_ID,
            1,
            IDENTITY_THUMBPRINT,
            KEY_ALIAS,
            SESSION_ID,
            SESSION_FAMILY_ID,
            0,
        )
        val fixture = Fixture(
            initialSettings = NonSecretSettings(
                activeServerProfileId = PROFILE,
                activeUserId = USER,
                deviceId = DEVICE,
                serverBaseUrl = API_ORIGIN,
                streamBaseUrl = STREAM_ORIGIN,
                m5Binding = checkpoint,
            ),
        )
        fixture.credentials.write(PROFILE, "{".toByteArray(StandardCharsets.UTF_8))

        fixture.runtime.recoverAndRefresh()

        assertEquals(listOf(PROFILE), fixture.purgedProfiles)
        assertNull(fixture.credentials.read(PROFILE))
        assertNull(fixture.settings.value.activeServerProfileId)
        assertNull(fixture.settings.value.m5Binding)
    }

    @Test
    fun matchingPendingExchangeReplaysExactlyAndPromotesBinding() = runBlocking {
        val pending = pendingFixture()
        val fixture = Fixture(initialSettings = pending.settings)
        fixture.credentials.write(PROFILE, SessionCredentialEnvelopeCodec.encode(pending.envelope))
        fixture.runtime.recoverAndRefresh()
        val replay = requireNotNull(fixture.port.lastExchange)
        assertEquals(EXCHANGE_ID, replay.snapshot.operationId)
        assertEquals(BINDING_COMMIT_ID, replay.snapshot.bindingCommitId)
        assertEquals("MDEyMzQ1Njc4OWFiY2RlZg", replay.clientNonceB64Url)
        assertArrayEquals(REFRESH_TOKEN, replay.nextRefreshToken)
        assertEquals(INVITATION_ID, replay.invitationId)
        assertTrue(fixture.port.identitySeeded)
        assertTrue(fixture.runtime.state.value.pairing is PairingState.Connected)
        val stored = fixture.settings.value
        assertEquals(PROFILE, stored.activeServerProfileId)
        assertEquals(DEVICE, stored.deviceId)
        assertNull(stored.m5PendingExchangeCheckpoint)
        assertEquals(BINDING_COMMIT_ID, stored.m5Binding?.bindingCommitId)
        assertEquals("KEEP_LOCAL", stored.m5LocalDataDecision)
        assertEquals(1L, stored.m5TrustEvidence?.capabilityRevisionHighWater)
    }

    @Test
    fun mismatchedPendingExchangeClearsBothStoresFailClosed() = runBlocking {
        val pending = pendingFixture()
        val fixture = Fixture(initialSettings = pending.settings)
        val mismatched = pending.envelope.copy(m5PendingExchangeId = OTHER_OPERATION_ID)
        fixture.credentials.write(PROFILE, SessionCredentialEnvelopeCodec.encode(mismatched))
        fixture.runtime.recoverAndRefresh()
        assertNull(fixture.credentials.read(PROFILE))
        assertNull(fixture.settings.value.m5PendingExchangeCheckpoint)
        assertNull(fixture.settings.value.m5TrustEvidence)
        assertNull(fixture.settings.value.m5Binding)
        assertEquals(
            PairingState.Blocked(PairingFailure.AUTH_ATTENTION_REQUIRED),
            fixture.runtime.state.value.pairing,
        )
        assertEquals(0, fixture.port.exchangeCalls)
    }

    @Test
    fun successorCredentialPromotesStaleRotationCheckpointAfterProcessDeath() = runBlocking {
        val parent = M5BindingCheckpoint(
            BINDING_COMMIT_ID,
            SERVER_INSTANCE_ID,
            1,
            IDENTITY_THUMBPRINT,
            KEY_ALIAS,
            SESSION_ID,
            SESSION_FAMILY_ID,
            0,
        )
        val fixture = Fixture(
            initialSettings = NonSecretSettings(
                activeServerProfileId = PROFILE,
                activeUserId = USER,
                deviceId = DEVICE,
                serverBaseUrl = API_ORIGIN,
                streamBaseUrl = STREAM_ORIGIN,
                m5Binding = parent,
                m5TrustEvidence = M5TrustEvidence(
                    identityPublicKeySpkiB64 = Base64.getEncoder().encodeToString(IDENTITY_SPKI),
                    serverLabelHint = "Test server",
                ),
                m5LocalDataDecision = "KEEP_LOCAL",
            ),
        )
        fixture.credentials.write(
            PROFILE,
            SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope(
                    accessToken = "successor-access",
                    refreshToken = REFRESH_TOKEN.toString(StandardCharsets.US_ASCII),
                    generation = 1,
                    bindingCommitId = BINDING_COMMIT_ID,
                    sessionId = SUCCESSOR_SESSION_ID,
                    sessionFamilyId = SESSION_FAMILY_ID,
                    sessionGeneration = 1,
                ),
            ),
        )

        fixture.runtime.recoverAndRefresh()

        assertTrue(fixture.runtime.state.value.pairing is PairingState.Connected)
        assertEquals(SUCCESSOR_SESSION_ID, fixture.settings.value.m5Binding?.sessionId)
        assertEquals(1L, fixture.settings.value.m5Binding?.sessionGeneration)
    }

    @Test
    fun coldRecoveryUsesDurableRotationAndReplaysLostResponseAfterRestart() = runBlocking {
        for (decision in listOf("KEEP_LOCAL", "REVIEW_SELECTED")) for (loseResponse in listOf(false, true)) {
            val server = MockWebServer()
            val requests = mutableListOf<String>()
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body.readUtf8()
                    requests += body
                    if (loseResponse && requests.size == 1) return MockResponse()
                        .setHeader("Cache-Control", "no-store").setHeader("Pragma", "no-cache")
                        .setBody("{").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                    val rotation = Json.parseToJsonElement(body).jsonObject.getValue("rotation_id").jsonPrimitive.content
                    return MockResponse().setHeader("Cache-Control", "no-store").setHeader("Pragma", "no-cache")
                        .setBody(buildJsonObject {
                            put("contract_version", "v1"); put("schema_version", 1); put("rotation_id", rotation)
                            put("parent_session_id", SESSION_ID); put("session_id", SUCCESSOR_SESSION_ID)
                            put("family_id", SESSION_FAMILY_ID); put("generation", 1)
                            put("access_token", "rotated-access-token-with-enough-length")
                        }.toString())
                }
            }
            server.start()
            try {
                val materializer = RecordingMaterializer()
                val fixture = Fixture(
                    materializer = materializer,
                    port = FakePort(initialCapabilitiesFailure = if (decision == "KEEP_LOCAL") "authentication_required" else null),
                    initialSettings = NonSecretSettings(
                        activeServerProfileId = PROFILE, activeUserId = USER, deviceId = DEVICE,
                        serverBaseUrl = server.url("/").toString(), streamBaseUrl = STREAM_ORIGIN,
                        m5Binding = M5BindingCheckpoint(BINDING_COMMIT_ID, SERVER_INSTANCE_ID, 1, IDENTITY_THUMBPRINT,
                            KEY_ALIAS, SESSION_ID, SESSION_FAMILY_ID, 0),
                        m5TrustEvidence = M5TrustEvidence(
                            identityPublicKeySpkiB64 = Base64.getEncoder().encodeToString(IDENTITY_SPKI),
                            serverLabelHint = "Test server", capabilitySignedPayloadB64 = Base64.getEncoder().encodeToString("old".toByteArray()),
                            capabilityPayloadSha256 = "0".repeat(64), capabilityRevisionHighWater = 1,
                        ),
                        m5LocalDataDecision = decision,
                    ),
                )
                fixture.credentials.write(PROFILE, SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope(
                    accessToken = if (decision == "REVIEW_SELECTED") "e30.eyJleHAiOjF9.signature" else "expired-access-token",
                    refreshToken = REFRESH_TOKEN.toString(StandardCharsets.US_ASCII),
                    generation = 0, bindingCommitId = BINDING_COMMIT_ID, sessionId = SESSION_ID,
                    sessionFamilyId = SESSION_FAMILY_ID, sessionGeneration = 0,
                    m5PendingMaterializationRequest = if (decision == "REVIEW_SELECTED") materializationMarker(server.url("/").toString()) else null,
                )))
                fixture.runtime.recoverAndRefresh()
                val completed = if (loseResponse) {
                    assertTrue(fixture.runtime.state.value.pairing is PairingState.Blocked)
                    val pending = SessionCredentialEnvelopeCodec.decode(requireNotNull(fixture.credentials.read(PROFILE)))
                    assertTrue(pending.refreshPending)
                    assertEquals(requests.single(), pending.m5PendingRotationRequest)
                    Fixture(initialSettings = fixture.settings.value, credentials = fixture.credentials, materializer = materializer).also {
                        it.runtime.recoverAndRefresh()
                    }
                } else fixture
                assertEquals(if (decision == "REVIEW_SELECTED") listOf(LocalId(LOCAL_CHANGE_ID)) else emptyList<LocalId>(), materializer.calls)
                assertNull(SessionCredentialEnvelopeCodec.decode(requireNotNull(completed.credentials.read(PROFILE))).m5PendingMaterializationRequest)
                assertEquals(if (loseResponse) 2 else 1, requests.size)
                assertEquals(requests.first(), requests.last())
                assertEquals(0, fixture.port.rotateCalls)
                assertTrue(completed.runtime.state.value.pairing is PairingState.Connected)
                assertEquals(SUCCESSOR_SESSION_ID, completed.settings.value.m5Binding?.sessionId)
                assertEquals(1L, completed.settings.value.m5Binding?.sessionGeneration)
                assertEquals(1L, completed.settings.value.m5TrustEvidence?.capabilityRevisionHighWater)
                assertFalse(SessionCredentialEnvelopeCodec.decode(requireNotNull(completed.credentials.read(PROFILE))).refreshPending)
            } finally { server.shutdown() }
        }
    }

    @Test
    fun pendingReviewSelectionIsMaterializedAfterProcessDeathThenMarkerClears() = runBlocking {
        val materializer = RecordingMaterializer()
        val binding = M5BindingCheckpoint(
            BINDING_COMMIT_ID,
            SERVER_INSTANCE_ID,
            1,
            IDENTITY_THUMBPRINT,
            KEY_ALIAS,
            SESSION_ID,
            SESSION_FAMILY_ID,
            0,
        )
        val fixture = Fixture(
            initialSettings = NonSecretSettings(
                activeServerProfileId = PROFILE,
                activeUserId = USER,
                deviceId = DEVICE,
                serverBaseUrl = API_ORIGIN,
                streamBaseUrl = STREAM_ORIGIN,
                m5Binding = binding,
                m5TrustEvidence = M5TrustEvidence(
                    identityPublicKeySpkiB64 = Base64.getEncoder().encodeToString(IDENTITY_SPKI),
                    serverLabelHint = "Test server",
                ),
                m5LocalDataDecision = "REVIEW_SELECTED",
            ),
            materializer = materializer,
        )
        fixture.credentials.write(
            PROFILE,
            SessionCredentialEnvelopeCodec.encode(
                SessionCredentialEnvelope(
                    accessToken = "access",
                    refreshToken = REFRESH_TOKEN.toString(StandardCharsets.US_ASCII),
                    generation = 0,
                    bindingCommitId = BINDING_COMMIT_ID,
                    sessionId = SESSION_ID,
                    sessionFamilyId = SESSION_FAMILY_ID,
                    sessionGeneration = 0,
                    m5PendingMaterializationRequest = materializationMarker(),
                ),
            ),
        )

        fixture.runtime.recoverAndRefresh()

        assertTrue(fixture.runtime.state.value.pairing is PairingState.Connected)
        assertEquals(listOf(LocalId(LOCAL_CHANGE_ID)), materializer.calls)
        val stored = requireNotNull(fixture.credentials.read(PROFILE))
        val decoded = try {
            SessionCredentialEnvelopeCodec.decode(stored)
        } finally {
            stored.fill(0)
        }
        assertNull(decoded.m5PendingMaterializationRequest)
    }

    @Test
    fun publicRegistrationEvidenceClearsOnlyAfterDurableBinding() = runBlocking {
        val fixture = Fixture()
        assertTrue(fixture.firstBindGate.reserve(FirstBindCeremonyOwner.PUBLIC_ACCESS))
        fixture.credentials.write(PROFILE, publicPendingEnvelope())

        assertTrue(
            fixture.runtime.completePublicAccountRegistration(
                publicSnapshot(),
                KEY_ALIAS,
                publicSession(),
                IDENTITY_SPKI.copyOf(),
            ),
        )

        assertEquals(BINDING_COMMIT_ID, fixture.settings.value.m5Binding?.bindingCommitId)
        assertEquals(AccountRecoverySetupCheckpoint(SERVER_INSTANCE_ID, USER.value, BINDING_COMMIT_ID),
            fixture.settings.value.accountRecoverySetup)
        assertTrue(requireNotNull(fixture.settings.value.accountRecoverySetup).matches(fixture.settings.value))
        assertTrue(fixture.runtime.state.value.pairing is PairingState.Connected)
        val material = requireNotNull(fixture.credentials.read(PROFILE))
        val stored = try { SessionCredentialEnvelopeCodec.decode(material) } finally { material.fill(0) }
        assertFalse(stored.refreshPending)
        assertNull(stored.publicAccessPendingRegistrationId)
        assertNull(stored.publicAccessPendingCanonicalRequest)
        assertNull(stored.publicAccessPendingSuccessorRefreshToken)
    }

    @Test fun exactPublicBindingReplayPreservesVerifiedRecoverySave() = runBlocking {
        val saved = AccountRecoverySetupCheckpoint(SERVER_INSTANCE_ID, USER.value, BINDING_COMMIT_ID,
            savedCodeGeneration = 2, savedDocumentSha256 = "a".repeat(64))
        val fixture = Fixture(initialSettings = NonSecretSettings(accountRecoverySetup = saved))
        assertTrue(fixture.firstBindGate.reserve(FirstBindCeremonyOwner.PUBLIC_ACCESS))
        fixture.credentials.write(PROFILE, publicPendingEnvelope())
        assertTrue(fixture.runtime.completePublicAccountRegistration(publicSnapshot(), KEY_ALIAS,
            publicSession(), IDENTITY_SPKI.copyOf()))
        assertEquals(saved, fixture.settings.value.accountRecoverySetup)
    }

    @Test fun publicBindingCommitThenThrowCannotLoseRequiredRecoverySetupOnRestart() = runBlocking {
        val fixture = Fixture()
        fixture.settings.failAfterBindingCommit = true
        assertTrue(fixture.firstBindGate.reserve(FirstBindCeremonyOwner.PUBLIC_ACCESS))
        fixture.credentials.write(PROFILE, publicPendingEnvelope())
        assertFalse(fixture.runtime.completePublicAccountRegistration(publicSnapshot(), KEY_ALIAS,
            publicSession(), IDENTITY_SPKI.copyOf()))
        val marker = requireNotNull(fixture.settings.value.accountRecoverySetup)
        assertTrue(marker.matches(fixture.settings.value))
        assertNull(marker.savedCodeGeneration)
        val restarted = Fixture(initialSettings = fixture.settings.value, credentials = fixture.credentials)
        restarted.runtime.recoverAndRefresh()
        assertTrue(restarted.runtime.state.value.pairing is PairingState.Connected)
        assertEquals(marker, restarted.settings.value.accountRecoverySetup)
        assertEquals(0, restarted.port.exchangeCalls)
    }

    @Test
    fun failedPostBindingCleanupKeepsReplayEvidenceAndDurableBinding() = runBlocking {
        val credentials = FailOnThirdWriteCredentials()
        val fixture = Fixture(credentials = credentials)
        assertTrue(fixture.firstBindGate.reserve(FirstBindCeremonyOwner.PUBLIC_ACCESS))
        fixture.credentials.write(PROFILE, publicPendingEnvelope())

        assertFalse(
            fixture.runtime.completePublicAccountRegistration(
                publicSnapshot(),
                KEY_ALIAS,
                publicSession(),
                IDENTITY_SPKI.copyOf(),
            ),
        )

        assertEquals(BINDING_COMMIT_ID, fixture.settings.value.m5Binding?.bindingCommitId)
        assertTrue(requireNotNull(fixture.settings.value.accountRecoverySetup).matches(fixture.settings.value))
        val material = requireNotNull(fixture.credentials.read(PROFILE))
        val stored = try { SessionCredentialEnvelopeCodec.decode(material) } finally { material.fill(0) }
        assertTrue(stored.refreshPending)
        assertEquals(INVITATION_ID, stored.publicAccessPendingRegistrationId)
        assertTrue(KEY_ALIAS !in fixture.keys.deletedAliases)

        val restarted = Fixture(
            initialSettings = fixture.settings.value,
            credentials = credentials,
        )
        restarted.runtime.recoverAndRefresh()

        assertTrue(restarted.runtime.state.value.pairing is PairingState.Connected)
        assertEquals(fixture.settings.value.accountRecoverySetup, restarted.settings.value.accountRecoverySetup)
        val cleanedMaterial = requireNotNull(credentials.read(PROFILE))
        val cleaned = try {
            SessionCredentialEnvelopeCodec.decode(cleanedMaterial)
        } finally {
            cleanedMaterial.fill(0)
        }
        assertFalse(cleaned.refreshPending)
        assertNull(cleaned.publicAccessPendingRegistrationId)
        assertNull(cleaned.publicAccessPendingCanonicalRequest)
        assertNull(cleaned.publicAccessPendingSuccessorRefreshToken)
    }

    private fun publicPendingEnvelope() = SessionCredentialEnvelopeCodec.encode(
        SessionCredentialEnvelope(
            accessToken = "pending-account-registration",
            refreshToken = null,
            generation = 0,
            refreshPending = true,
            publicAccessPendingRegistrationId = INVITATION_ID,
            publicAccessPendingCanonicalRequest = "e30",
            publicAccessPendingSuccessorRefreshToken = "r".repeat(43),
        ),
    )

    private fun publicSnapshot() = PairingFlowSnapshot(
        GENERATION_ID,
        API_ORIGIN,
        STREAM_ORIGIN,
        PROFILE,
        SERVER_INSTANCE_ID,
        1,
        IDENTITY_THUMBPRINT,
        USER,
        DEVICE,
        DEVICE_THUMBPRINT,
        null,
        BINDING_COMMIT_ID,
    )

    private fun publicSession() = EnrollmentSession(
        DEVICE,
        SESSION_ID,
        SESSION_FAMILY_ID,
        0,
        "access".toByteArray(),
        REFRESH_TOKEN.copyOf(),
    )

    @Test fun temporaryRotationRefusalCanRecoverWithoutAuthorizingOfflineLogout() = runBlocking {
        // Expiry triggers prepareSession, a rejected bearer triggers rotateRejectedSession.
        for (status in listOf(429, 500)) MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(status))
            val expired = status == 429
            val binding = M5BindingCheckpoint(BINDING_COMMIT_ID, SERVER_INSTANCE_ID, 1, IDENTITY_THUMBPRINT,
                KEY_ALIAS, SESSION_ID, SESSION_FAMILY_ID, 0)
            val fixture = Fixture(
                port = FakePort(initialCapabilitiesFailure = if (expired) null else "authentication_required"),
                initialSettings = NonSecretSettings(
                    activeServerProfileId = PROFILE, activeUserId = USER, deviceId = DEVICE,
                    serverBaseUrl = server.url("/").toString(), streamBaseUrl = STREAM_ORIGIN,
                    m5Binding = binding, m5LocalDataDecision = "KEEP_LOCAL",
                    m5TrustEvidence = M5TrustEvidence(Base64.getEncoder().encodeToString(IDENTITY_SPKI)),
                ),
            )
            val initial = SessionCredentialEnvelope(
                accessToken = if (expired) "e30.eyJleHAiOjF9.signature" else "rejected",
                refreshToken = REFRESH_TOKEN.toString(StandardCharsets.US_ASCII),
                generation = 0, bindingCommitId = BINDING_COMMIT_ID, sessionId = SESSION_ID,
                sessionFamilyId = SESSION_FAMILY_ID, sessionGeneration = 0,
            )
            fixture.credentials.write(PROFILE, SessionCredentialEnvelopeCodec.encode(initial))
            val runtime = fixture.runtime
            runtime.recoverAndRefresh()
            val blocked = runtime.state.value
            assertEquals(PairingState.Blocked(PairingFailure.SERVER_UNAVAILABLE), blocked.pairing)
            assertEquals(PairingConnectionFailure.HTTP, blocked.connectionIssue?.failure)
            assertEquals(status, blocked.connectionIssue?.status)
            assertNull(blocked.unreachableServerOrigin)
            assertFalse(runtime.canDeferSignOut(fixture.settings.value))
            assertNull(runtime.prepareServerChange("https://other.example"))
            // A worker has now completed the same rotation. Recovery should only read capabilities.
            fixture.credentials.write(PROFILE, SessionCredentialEnvelopeCodec.encode(initial.copy(
                accessToken = "renewed", generation = 1, sessionId = SUCCESSOR_SESSION_ID, sessionGeneration = 1,
            )))
            fixture.settings.mutate { it.copy(m5Binding = binding.copy(sessionId = SUCCESSOR_SESSION_ID, sessionGeneration = 1)) }
            runtime.recoverUnavailableBinding(BINDING_COMMIT_ID)
            assertTrue(runtime.state.value.pairing is PairingState.Connected)
            assertNull(runtime.state.value.connectionIssue)
            assertEquals(1, server.requestCount)
            assertEquals(0, fixture.port.exchangeCalls)
        }
    }

    @Test fun rotationCertificateFailureNeverGrantsAnOfflineExitOrATransportRetry() {
        val error = javax.net.ssl.SSLHandshakeException("fixture")
        val issue = error.rotationIssue()
        assertEquals(PairingConnectionFailure.TLS, issue.failure)
        assertNull(issue.status)
        assertFalse(error.isServerUnreachable())
        assertFalse(issue.canRecheckBinding())
    }

    @Test fun reconnectChecksOnlyTheCurrentBindingAndNeverReplaysTheExchange() = runBlocking {
        val port = FakePort(initialCapabilitiesFailure = "server_unavailable",
            capabilityIssue = PairingConnectionIssue(PairingConnectionFailure.TIMEOUT, "probe"))
        val fixture = Fixture(port)
        val runtime = fixture.runtime
        runtime.startDiscovery(API_ORIGIN).join()
        runtime.confirmTrust()
        runtime.exchangeInvitation(invitation()).join()
        runtime.chooseLocalData(review = false).join()
        assertEquals(PairingState.Blocked(PairingFailure.SERVER_UNAVAILABLE), runtime.state.value.pairing)
        val bound = fixture.settings.value
        val commit = requireNotNull(bound.m5Binding).bindingCommitId
        runtime.recoverUnavailableBinding(OTHER_OPERATION_ID)
        fixture.settings.update(bound.copy(m5PendingExchangeCheckpoint = pendingFixture().settings.m5PendingExchangeCheckpoint))
        runtime.recoverUnavailableBinding(commit)
        fixture.settings.update(bound.copy(activeUserId = UserId(OTHER_OPERATION_ID)))
        runtime.recoverUnavailableBinding(commit)
        assertEquals(1, port.capabilityCalls)
        fixture.settings.update(bound)
        val release = CompletableDeferred<Unit>()
        port.capabilitiesGate = release
        val recovery = async(start = CoroutineStart.UNDISPATCHED) { runtime.recoverUnavailableBinding(commit) }
        try {
            assertEquals(2, port.capabilityCalls)
            assertTrue((runtime.state.value.pairing as PairingState.ExchangingInvitation).recheckingBinding)
            runtime.cancel()
            assertEquals(bound.m5Binding, fixture.settings.value.m5Binding)
            runtime.recoverUnavailableBinding(commit)
        } finally { release.complete(Unit) }
        recovery.await()
        runtime.recoverUnavailableBinding(commit)
        assertTrue(runtime.state.value.pairing is PairingState.Connected)
        assertEquals(2, port.capabilityCalls)
        assertEquals(1, port.exchangeCalls)
        assertEquals(bound.m5Binding, fixture.settings.value.m5Binding)
    }

    @Test fun lateCapabilitiesCannotPublishWriteOrRotateForAReplacementBinding() = runBlocking {
        for (error in listOf(null, "authentication_required", "server_unavailable")) {
            val release = CompletableDeferred<Unit>()
            val port = FakePort(initialCapabilitiesFailure = error, capabilitiesGate = release)
            val fixture = Fixture(port)
            val runtime = fixture.runtime
            runtime.startDiscovery(API_ORIGIN).join()
            runtime.confirmTrust()
            runtime.exchangeInvitation(invitation()).join()
            val exchange = runtime.chooseLocalData(review = false)
            port.capabilitiesStarted.await()
            val original = fixture.settings.value
            val before = runtime.state.value
            val replacement = original.copy(
                activeUserId = UserId(OTHER_OPERATION_ID),
                m5Binding = requireNotNull(original.m5Binding).copy(bindingCommitId = OTHER_OPERATION_ID),
            )
            fixture.settings.update(replacement)
            release.complete(Unit)
            exchange.join()
            assertEquals(replacement, fixture.settings.value)
            assertEquals(before, runtime.state.value)
            assertEquals(1, port.capabilityCalls)
            assertEquals(0, port.rotateCalls)
        }
    }

    @Test fun lateCapabilitiesRespectANewerRevisionSavedDuringTheProbe() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val port = FakePort(capabilitiesGate = release)
        val fixture = Fixture(port)
        val runtime = fixture.runtime
        runtime.startDiscovery(API_ORIGIN).join()
        runtime.confirmTrust()
        runtime.exchangeInvitation(invitation()).join()
        val exchange = runtime.chooseLocalData(review = false)
        port.capabilitiesStarted.await()
        val prior = requireNotNull(fixture.settings.value.m5TrustEvidence).copy(
            capabilitySignedPayloadB64 = "bmV3ZXI=", capabilityPayloadSha256 = "e".repeat(64), capabilityRevisionHighWater = 2,
        )
        fixture.settings.mutate { it.copy(m5TrustEvidence = prior) }
        release.complete(Unit)
        exchange.join()
        assertEquals(PairingState.Blocked(PairingFailure.CAPABILITY_ROLLBACK_DETECTED), runtime.state.value.pairing)
        assertEquals(prior, fixture.settings.value.m5TrustEvidence)
    }

    @Test fun trustedStartupRecoversFromOneUnavailableCapabilityProbe() = runBlocking {
        val fixture = Fixture()
        fixture.runtime.startDiscovery(API_ORIGIN).join()
        fixture.runtime.confirmTrust()
        fixture.runtime.exchangeInvitation(invitation()).join()
        fixture.runtime.chooseLocalData(review = false).join()
        assertTrue(fixture.runtime.state.value.pairing is PairingState.Connected)
        val restarted = Fixture(port = FakePort(initialCapabilitiesFailure = "server_unavailable"),
            initialSettings = fixture.settings.value, credentials = fixture.credentials)
        restarted.runtime.recoverAndRefresh()
        assertTrue(restarted.runtime.state.value.pairing is PairingState.Connected)
        assertEquals(2, restarted.port.capabilityCalls)
        assertEquals(0, restarted.port.exchangeCalls)
        assertEquals(0, restarted.port.rotateCalls)
        assertEquals(fixture.settings.value.m5Binding, restarted.settings.value.m5Binding)
    }

    private class Fixture(
        val port: FakePort = FakePort(),
        initialSettings: NonSecretSettings = NonSecretSettings(),
        val credentials: CredentialStore = FakeCredentials(),
        materializer: M5LocalIntentMaterializer = EmptyMaterializer,
    ) {
        val settings = FakeSettings(initialSettings)
        val keys = FakeKeys()
        val registeredOrigins = mutableListOf<Pair<ServerProfileId, String>>()
        val purgedProfiles = mutableListOf<ServerProfileId>()
        val firstBindGate = FirstBindCeremonyGate()
        val runtime = ProfilePairingRuntime(
            scope = CoroutineScope(Dispatchers.Unconfined),
            settings = settings,
            credentials = credentials,
            deviceKeys = keys,
            port = port,
            materialization = M5BindingMaterializationCoordinator(settings, credentials, keys, materializer),
            deviceName = "Test device",
            reportSafeError = {},
            registerOrigin = { profile, origin -> registeredOrigins += profile to origin },
            purgeRecommendationContext = { profile -> purgedProfiles += profile },
            firstBindGate = firstBindGate,
        )
    }

    private object EmptyMaterializer : M5LocalIntentMaterializer {
        override suspend fun pending(limit: Int) = emptyList<PendingLocalIntentSummary>()
        override suspend fun materialize(
            binding: ClientEventBinding,
            localChangeId: LocalId,
            eventId: LocalId,
            materializedAtMs: Long,
        ) = eventId
    }

    private class RecordingMaterializer : M5LocalIntentMaterializer {
        val calls = mutableListOf<LocalId>()
        override suspend fun pending(limit: Int) = emptyList<PendingLocalIntentSummary>()
        override suspend fun materialize(
            binding: ClientEventBinding,
            localChangeId: LocalId,
            eventId: LocalId,
            materializedAtMs: Long,
        ): LocalId {
            calls += localChangeId
            return eventId
        }
    }

    private class FakeSettings(initial: NonSecretSettings) : NonSecretSettingsStore {
        private val state = MutableStateFlow(initial)
        var failAfterBindingCommit = false
        override val settings: Flow<NonSecretSettings> = state
        val value: NonSecretSettings get() = state.value
        override suspend fun update(settings: NonSecretSettings) {
            state.value = settings
            if (failAfterBindingCommit && settings.m5Binding != null) {
                failAfterBindingCommit = false
                error("settings committed before failure")
            }
        }
    }

    private class FakeCredentials : CredentialStore {
        private val values = mutableMapOf<ServerProfileId, ByteArray>()
        override suspend fun read(profileId: ServerProfileId) = values[profileId]?.copyOf()
        override suspend fun write(profileId: ServerProfileId, material: ByteArray) {
            values[profileId] = material.copyOf()
        }
        override suspend fun clear(profileId: ServerProfileId) { values.remove(profileId)?.fill(0) }
        override suspend fun hasPublicAccessPendingRegistration(): Boolean = values.values.any {
            SessionCredentialEnvelopeCodec.decode(it).publicAccessPendingRegistrationId != null
        }
    }

    private class GatedCredentials : CredentialStore {
        private val values = mutableMapOf<ServerProfileId, ByteArray>()
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()

        override suspend fun read(profileId: ServerProfileId) = values[profileId]?.copyOf()

        override suspend fun write(profileId: ServerProfileId, material: ByteArray) {
            writeStarted.complete(Unit)
            releaseWrite.await()
            values[profileId] = material.copyOf()
        }

        override suspend fun clear(profileId: ServerProfileId) {
            values.remove(profileId)?.fill(0)
        }
        override suspend fun hasPublicAccessPendingRegistration(): Boolean = values.values.any {
            SessionCredentialEnvelopeCodec.decode(it).publicAccessPendingRegistrationId != null
        }
    }

    private class FailOnThirdWriteCredentials : CredentialStore {
        private var value: ByteArray? = null
        private var writes = 0
        override suspend fun read(profileId: ServerProfileId) = if (profileId == PROFILE) value?.copyOf() else null
        override suspend fun write(profileId: ServerProfileId, material: ByteArray) {
            require(profileId == PROFILE)
            writes += 1
            if (writes == 3) error("simulated process death after binding")
            value?.fill(0)
            value = material.copyOf()
        }
        override suspend fun clear(profileId: ServerProfileId) {
            if (profileId != PROFILE) return
            value?.fill(0)
            value = null
        }
        override suspend fun hasPublicAccessPendingRegistration(): Boolean = value?.let {
            SessionCredentialEnvelopeCodec.decode(it).publicAccessPendingRegistrationId != null
        } ?: false
    }

    private class FakeKeys : M5DeviceKeyStore {
        val deletedAliases = mutableSetOf<String>()
        override fun publicKeySpki(alias: String) = IDENTITY_SPKI.copyOf()
        override fun publicKeyThumbprintSha256(alias: String) = DEVICE_THUMBPRINT
        override fun signP1363(alias: String, domainSeparator: String, payloadSha256: ByteArray) = ByteArray(64)
        override fun ensure(alias: String) = Unit
        override fun delete(alias: String) { deletedAliases += alias }
    }

    private class FakePort(
        val devicesGate: CompletableDeferred<Unit>? = null,
        val capabilityIssue: PairingConnectionIssue? = null,
        private val discoveryGate: CompletableDeferred<Unit>? = null,
        var capabilitiesGate: CompletableDeferred<Unit>? = null,
        private val wipeSeedInput: Boolean = false,
        initialCapabilitiesFailure: String? = null,
        private val rotationSession: EnrollmentSession? = null,
        private val registrations: List<DeviceSummary> = emptyList(),
        authorizations: List<SessionSummary> = emptyList(),
        private val sessionsResult: suspend () -> PairingNetworkResult<List<SessionSummary>> = {
            PairingNetworkResult.Success(authorizations)
        },
        private val lifecycleResult: (LifecycleCommand) -> PairingNetworkResult<Unit> = {
            PairingNetworkResult.Failure("server_unavailable")
        },
    ) : ProfilePairingPort {
        var exchangeCalls = 0
        var capabilityCalls = 0
        var discoveryCalls = 0
        var rotateCalls = 0
        var lastExchange: EnrollmentExchangeCommand? = null
        var identitySeeded = false
        private var capabilitiesFailure = initialCapabilitiesFailure
        val capabilitiesStarted = CompletableDeferred<Unit>()

        override fun seedTrustedIdentity(identity: TrustedServerIdentity, publicKeySpki: ByteArray) {
            identitySeeded = identity == IDENTITY && publicKeySpki.contentEquals(IDENTITY_SPKI)
            if (wipeSeedInput) publicKeySpki.fill(0)
        }
        override suspend fun discovery(apiOrigin: String): PairingNetworkResult<DiscoveryDocument> {
            discoveryCalls += 1
            discoveryGate?.await()
            return PairingNetworkResult.Success(
                DiscoveryDocument(
                    IDENTITY,
                    "Test server",
                    API_ORIGIN,
                    STREAM_ORIGIN,
                    setOf(1),
                    Instant.now().plusSeconds(300),
                    IDENTITY_SPKI.copyOf(),
                ),
            )
        }
        override suspend fun capabilities(profileId: ServerProfileId, snapshot: PairingFlowSnapshot): PairingNetworkResult<CapabilityDocument> {
            capabilityCalls++
            capabilitiesStarted.complete(Unit)
            capabilitiesGate?.await()
            capabilitiesFailure?.let { code ->
                capabilitiesFailure = null
                return PairingNetworkResult.Failure(code, connectionIssue = capabilityIssue)
            }
            return PairingNetworkResult.Success(
                CapabilityDocument(
                    CapabilityState(
                        IDENTITY,
                        USER,
                        DEVICE,
                        1,
                        1,
                        System.currentTimeMillis() + 300_000,
                        setOf("createEnrollmentInvitation"),
                    ),
                    "signed".toByteArray(StandardCharsets.US_ASCII),
                    "1".repeat(64),
                ),
            )
        }
        override suspend fun exchange(request: EnrollmentExchangeCommand): PairingNetworkResult<EnrollmentSession> {
            exchangeCalls += 1
            lastExchange = request.copy(
                invitationSecret = request.invitationSecret.copyOf(),
                nextRefreshToken = request.nextRefreshToken.copyOf(),
            )
            return PairingNetworkResult.Success(
                EnrollmentSession(
                    DEVICE,
                    SESSION_ID,
                    SESSION_FAMILY_ID,
                    0,
                    "access".toByteArray(StandardCharsets.US_ASCII),
                    request.nextRefreshToken.copyOf(),
                ),
            )
        }
        override suspend fun createInvitation(profileId: ServerProfileId, operationId: String, expiresInSeconds: Int) = PairingNetworkResult.Failure("server_unavailable")
        override suspend fun cancelInvitation(profileId: ServerProfileId, invitationId: String, operationId: String) = PairingNetworkResult.Failure("server_unavailable")
        override suspend fun rotate(request: SessionRotationCommand): PairingNetworkResult<EnrollmentSession> {
            rotateCalls += 1
            assertEquals(KEY_ALIAS, request.deviceKeyAlias)
            return rotationSession?.let { session ->
                PairingNetworkResult.Success(
                    session.copy(
                        accessToken = session.accessToken.copyOf(),
                        refreshToken = request.nextRefreshToken.copyOf(),
                    ),
                )
            } ?: PairingNetworkResult.Failure("server_unavailable")
        }
        override suspend fun devices(profileId: ServerProfileId): PairingNetworkResult<List<DeviceSummary>> {
            devicesGate?.await()
            return PairingNetworkResult.Success(registrations)
        }
        override suspend fun sessions(profileId: ServerProfileId) = sessionsResult()
        override suspend fun lifecycle(profileId: ServerProfileId, command: LifecycleCommand) = lifecycleResult(command)
    }

    private data class PendingFixture(
        val settings: NonSecretSettings,
        val envelope: SessionCredentialEnvelope,
    )

    private fun pendingFixture(): PendingFixture {
        val request = """{"invitation_id":"$INVITATION_ID","invitation_secret":"${Base64.getUrlEncoder().withoutPadding().encodeToString(INVITATION_SECRET)}","binding_commit_id":"$BINDING_COMMIT_ID","exchange_id":"$EXCHANGE_ID","generation_id":"$GENERATION_ID","client_nonce_b64url":"MDEyMzQ1Njc4OWFiY2RlZg","device_name":"Test device","next_refresh_token_sha256":"${"2".repeat(64)}","local_data_decision":"KEEP_LOCAL","selected_local_change_ids":[]}"""
        val checkpoint = listOf(
            "v1", PROFILE.value, GENERATION_ID, API_ORIGIN, STREAM_ORIGIN, SERVER_INSTANCE_ID, "1",
            IDENTITY_THUMBPRINT, USER.value, KEY_ALIAS, BINDING_COMMIT_ID, EXCHANGE_ID,
        ).joinToString("|")
        return PendingFixture(
            NonSecretSettings(
                m5TrustEvidence = M5TrustEvidence(
                    identityPublicKeySpkiB64 = Base64.getEncoder().encodeToString(IDENTITY_SPKI),
                    serverLabelHint = "Test server",
                ),
                m5PendingExchangeCheckpoint = checkpoint,
            ),
            SessionCredentialEnvelope(
                accessToken = "pending",
                refreshToken = null,
                generation = 0,
                refreshPending = true,
                m5PendingExchangeId = EXCHANGE_ID,
                m5PendingExchangeRequest = request,
                m5PendingExchangeSuccessorRefreshToken = REFRESH_TOKEN.toString(StandardCharsets.US_ASCII),
            ),
        )
    }

    private fun invitation(expiresAt: String = "2099-01-01T00:00:00Z") = """
        {"contract_version":"v1","schema_version":"1","invitation_id":"$INVITATION_ID",
        "invitation_secret":"${Base64.getUrlEncoder().withoutPadding().encodeToString(INVITATION_SECRET)}",
        "server_instance_id":"$SERVER_INSTANCE_ID","identity_epoch":"1",
        "identity_thumbprint_sha256":"$IDENTITY_THUMBPRINT","api_origin":"$API_ORIGIN",
        "stream_origin":"$STREAM_ORIGIN","user_id":"${USER.value}","account_display_name":"Owner",
        "expires_at":"$expiresAt","secret_handling":"DISPLAY_ONCE_NO_CLIPBOARD_NO_LOG_NO_EXPORT"}
    """.trimIndent()

    private fun admissionCheckpoint() = AdmissionCheckpoint(
        requestId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
        requestSha256 = "c".repeat(64),
        serverProfileId = PROFILE,
        serverInstanceId = SERVER_INSTANCE_ID,
        identityEpoch = 1,
        identityThumbprintSha256 = IDENTITY_THUMBPRINT,
        deviceKeyThumbprintSha256 = DEVICE_THUMBPRINT,
        generationId = GENERATION_ID,
        apiOrigin = API_ORIGIN,
        streamOrigin = STREAM_ORIGIN,
    )

    private fun materializationMarker(apiOrigin: String = API_ORIGIN) = buildJsonObject {
        put("marker_version", 1)
        put("generation_id", GENERATION_ID)
        put("api_origin", apiOrigin)
        put("stream_origin", STREAM_ORIGIN)
        put("server_profile_id", PROFILE.value)
        put("server_instance_id", SERVER_INSTANCE_ID)
        put("identity_epoch", 1)
        put("identity_thumbprint_sha256", IDENTITY_THUMBPRINT)
        put("user_id", USER.value)
        put("device_id", DEVICE.value)
        put("device_key_thumbprint_sha256", DEVICE_THUMBPRINT)
        put("device_name", "Test device")
        put("exchange_id", EXCHANGE_ID)
        put("binding_commit_id", BINDING_COMMIT_ID)
        put("session_id", SESSION_ID)
        put("session_family_id", SESSION_FAMILY_ID)
        put("session_generation", 0)
        put("local_data_decision", "REVIEW_SELECTED")
        put("selected_local_change_ids", buildJsonArray {
            add(kotlinx.serialization.json.JsonPrimitive(LOCAL_CHANGE_ID))
        })
    }.toString()

    private companion object {
        const val SERVER_INSTANCE_ID = "11111111-1111-4111-8111-111111111111"
        const val GENERATION_ID = "22222222-2222-4222-8222-222222222222"
        const val BINDING_COMMIT_ID = "33333333-3333-4333-8333-333333333333"
        const val EXCHANGE_ID = "44444444-4444-4444-8444-444444444444"
        const val OTHER_OPERATION_ID = "55555555-5555-4555-8555-555555555555"
        const val INVITATION_ID = "66666666-6666-4666-8666-666666666666"
        const val SESSION_ID = "77777777-7777-4777-8777-777777777777"
        const val SESSION_FAMILY_ID = "88888888-8888-4888-8888-888888888888"
        const val SUCCESSOR_SESSION_ID = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        const val API_ORIGIN = "https://server.example"
        const val STREAM_ORIGIN = "https://stream.example"
        const val IDENTITY_THUMBPRINT = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val DEVICE_THUMBPRINT = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val KEY_ALIAS = "autplay.m5.99999999-9999-4999-8999-999999999999"
        const val LOCAL_CHANGE_ID = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val PROFILE = ServerProfileId("99999999-9999-4999-8999-999999999999")
        val USER = UserId("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        val DEVICE = DeviceId("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        val IDENTITY = TrustedServerIdentity(SERVER_INSTANCE_ID, 1, IDENTITY_THUMBPRINT)
        val IDENTITY_SPKI = ByteArray(64) { 7 }
        val INVITATION_SECRET = ByteArray(32) { 3 }
        val REFRESH_TOKEN = "r".repeat(43).toByteArray(StandardCharsets.US_ASCII)
    }
}
