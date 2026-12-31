package app.autplay.application.portableaccount

import app.autplay.application.portableaccount.PortableAccountRuntime.Enrollment
import app.autplay.application.profilebinding.M5BindingMaterializationCoordinator
import app.autplay.application.profilebinding.M5LocalIntentMaterializer
import app.autplay.application.profilebinding.PendingLocalIntentSummary
import app.autplay.application.profilepairing.*
import app.autplay.application.publicaccess.ActiveProfileGate
import app.autplay.application.selfpairing.OkHttpSelfPairingTransport
import app.autplay.application.selfpairing.ProfilePairingSelfBindingCommitter
import app.autplay.application.selfpairing.SelfPairingIdentity
import app.autplay.application.selfpairing.SelfPairingProof
import app.autplay.application.selfpairing.SelfPairingQr
import app.autplay.application.selfpairing.SelfPairingRecipientRuntime
import app.autplay.application.selfpairing.SelfPairingRecipientState
import app.autplay.application.selfpairing.hasSelfDevicePairingPendingRecipient
import app.autplay.application.sync.ClientEventBinding
import app.autplay.completePhoneOnboarding
import app.autplay.data.security.CredentialJournalSlots
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.isReservedCredentialProfile
import app.autplay.data.security.M5DeviceKeyStore
import app.autplay.data.security.M5SessionRotationClient
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.security.SettingsM5RotationContextResolver
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.VerifiedProfileLogin
import app.autplay.data.settings.currentProfileLogin
import app.autplay.data.settings.profileBindingKey
import app.autplay.hasCompletedOnboarding
import app.autplay.ONBOARDING_REVISION
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.ui.profilepairing.InvitationQrEncoder
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

class PortableAccountRuntimeTest {
    @Test fun savedProfileCanSignInAfterLeavingApprovalAndRetryingGatewayFailure() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "test-fixture!".toCharArray()
            try {
                assertTrue(h.runtime.create("listener", password))
                val account = requireNotNull(h.store.read())
                h.trust()
                h.settings.mutate { it.copy(m5AdmissionCheckpoint = "pending") }
                assertFalse(h.runtime.connect(account.publicId, password, register = true))
                assertEquals("FIRST_BIND_CEREMONY_BUSY", h.runtime.state.value.error)
                assertEquals(0, server.requestCount)

                h.settings.mutate { it.copy(m5AdmissionCheckpoint = null) }
                server.enqueue(MockResponse().setResponseCode(503).setBody("<html>Unavailable</html>"))
                assertFalse(h.runtime.connect(account.publicId, password, register = true))
                assertEquals("SERVER_UNAVAILABLE", h.runtime.state.value.error)
                assertEquals(1, server.requestCount)
                assertEquals(account.fields, h.store.read()?.fields)
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                assertNull(h.settings.settings.value.m5Binding)

                h.acceptEnrollment(server, account, loginDeviceId = UUID.randomUUID().toString())
                assertTrue(h.runtime.connect(account.publicId, password, register = true))
                assertEquals(0, h.registrationChallenges)
                assertEquals(account.accountId, h.settings.settings.value.activeUserId?.value)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun coldStartKeepsOnlyTheVerifiedQrLoginAndRecoversAfterAnInterruptedRead() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.bindLegacy()
            val current = h.settings.settings.value
            val owner = requireNotNull(current.activeUserId).value
            val login = "verified_listener"
            val hint = VerifiedProfileLogin(login, requireNotNull(current.profileBindingKey()))
            h.settings.update(current.copy(pendingPublicId = "registration_input", verifiedProfileLogin = hint))
            val password = "fixture7!".toCharArray()
            try {
                PortableAccountCrypto.create(login, password, owner).use { account ->
                    val response = buildJsonObject { put("public_id", login); put("account", account.document.fields) }
                    server.enqueue(json(response).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
                    server.enqueue(json(response))
                    h.restart()
                    val before = h.runtime.state.value.forSettings(h.settings.settings.value)
                    assertEquals(login, before.displayPublicId)
                    assertNull(before.publicId)
                    assertNull(before.serverPublicId)
                    assertFalse(before.serverCopyReady)
                    h.runtime.refresh()
                    val interrupted = h.runtime.state.value
                    assertEquals(ProfileLoadFailure.TEMPORARY, interrupted.profileFailure)
                    assertEquals(login, interrupted.displayPublicId)
                    assertNull(interrupted.publicId)
                    assertNull(interrupted.serverPublicId)
                    assertNull(h.store.read())
                    val retry = launch { h.runtime.retryIncompleteProfile(MutableStateFlow(true)) }
                    try {
                        h.pairing.recoverAndRefresh()
                        val loaded = withTimeout(10_000) { h.runtime.state.first { it.serverCopyReady && !it.refreshing } }
                        assertEquals(login, loaded.publicId)
                        assertNull(loaded.profileFailure)
                        assertEquals(account.document.fields, h.store.read()?.fields)
                        h.pairing.recoverAndRefresh()
                        assertEquals(current.m5Binding, h.settings.settings.value.m5Binding)
                        assertEquals(2, server.requestCount)
                        repeat(2) {
                            val request = server.takeRequest()
                            assertEquals("GET", request.method)
                            assertEquals("/portable-accounts/current", request.path)
                        }
                    } finally { retry.cancelAndJoin() }
                }
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun profileNeverUsesFormInputAndConcurrentRefreshesJoinOneGet() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.bindLegacy()
            h.settings.mutate { it.copy(pendingPublicId = "form_input") }
            server.enqueue(MockResponse().setResponseCode(503))
            h.runtime.refresh()
            assertNull(h.runtime.state.value.displayPublicId)
            assertEquals(ProfileLoadFailure.TEMPORARY, h.runtime.state.value.profileFailure)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    entered.complete(Unit)
                    runBlocking { withTimeout(5_000) { release.await() } }
                    return json(buildJsonObject { put("public_id", "server_login"); put("account", JsonNull) })
                }
            }
            val refresh = launch { h.runtime.refresh() }
            withTimeout(5_000) { entered.await() }
            val others = List(3) { launch(start = CoroutineStart.UNDISPATCHED) { h.runtime.refresh() } }
            release.complete(Unit)
            refresh.join()
            others.forEach { it.join() }
            assertEquals(2, server.requestCount)
            assertNull(h.runtime.state.value.profileFailure)
            assertNull(h.runtime.state.value.publicId)
            assertEquals("server_login", h.runtime.state.value.serverPublicId)
            assertEquals("server_login", h.settings.settings.value.currentProfileLogin()?.publicId)
            assertTrue(h.runtime.signOut())
            assertNull(h.runtime.state.value.displayPublicId)
        }
    }

    @Test fun latePassportCannotCrossSignOutServerOwnerOrBindingChange() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.bindLegacy()
            val original = h.settings.settings.value
            val binding = requireNotNull(original.m5Binding)
            val owner = requireNotNull(original.activeUserId).value
            val login = "old_listener"
            val saved = original.copy(verifiedProfileLogin = VerifiedProfileLogin(login, requireNotNull(original.profileBindingKey())))
            val password = "fixture7!".toCharArray()
            try {
                PortableAccountCrypto.create(login, password, owner).use { account ->
                    val response = buildJsonObject { put("public_id", login); put("account", account.document.fields) }
                    for (changed in listOf(
                        saved.copy(accountSignedOut = true),
                        saved.copy(serverBaseUrl = "https://other.example.test"),
                        saved.copy(activeUserId = app.autplay.domain.UserId(UUID.randomUUID().toString())),
                        saved.copy(m5Binding = binding.copy(bindingCommitId = UUID.randomUUID().toString())),
                        saved.copy(m5Binding = binding.copy(sessionFamilyId = UUID.randomUUID().toString())),
                    )) {
                        h.settings.update(saved)
                        server.dispatcher = object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse {
                                assertEquals(login, h.runtime.state.value.displayPublicId)
                                h.settings.settings.value = changed
                                return json(response)
                            }
                        }
                        h.runtime.refresh()
                        assertNull(h.runtime.state.value.displayPublicId)
                        assertNull(h.runtime.state.value.forSettings(changed).displayPublicId)
                        assertNull(h.store.read())
                        assertEquals(changed, h.settings.settings.value)
                    }
                }
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun stale401DoesNotStartASessionRotationAfterSignOut() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.bindLegacy()
            val original = h.settings.settings.value
            val profile = requireNotNull(original.activeServerProfileId)
            val authority = h.credentials.read(profile)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    h.settings.settings.value = original.copy(accountSignedOut = true)
                    return MockResponse().setResponseCode(401)
                }
            }
            h.runtime.refresh()
            assertEquals(1, server.requestCount)
            assertArrayEquals(authority, h.credentials.read(profile))
            assertNull(h.runtime.state.value.displayPublicId)
            assertNull(h.runtime.state.value.profileFailure)
        }
    }

    @Test fun permissionFailureAndWrongOwnerAreNotTransientOrPasswordSetup() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.bindLegacy()
            server.enqueue(MockResponse().setResponseCode(403))
            h.runtime.refresh()
            assertEquals(ProfileLoadFailure.DENIED, h.runtime.state.value.profileFailure)
            val password = "fixture7!".toCharArray()
            try {
                PortableAccountCrypto.create("other_owner", password).use { account ->
                    server.enqueue(json(buildJsonObject { put("public_id", "other_owner"); put("account", account.document.fields) }))
                    h.runtime.refresh()
                    assertEquals(ProfileLoadFailure.OWNER_MISMATCH, h.runtime.state.value.profileFailure)
                    assertNull(h.runtime.state.value.displayPublicId)
                    assertNull(h.runtime.state.value.serverPublicId)
                    assertNull(h.store.read())
                    assertNull(h.settings.settings.value.currentProfileLogin())
                }
            } finally { password.fill('\u0000') }
            h.credentials.clear(requireNotNull(h.settings.settings.value.activeServerProfileId))
            h.runtime.refresh()
            assertEquals(ProfileLoadFailure.SESSION_REQUIRED, h.runtime.state.value.profileFailure)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun challengeExpiryAcceptsSonaOffsetsAndKeepsTheTimeWindow() {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                PortableAccountCrypto.create("fixture_user", password).use { created ->
                    val doc = created.document
                    fun checkExpiry(time: String) {
                        val response = h.challenge(doc, "REGISTER") { put("expires_at", time) }
                        val serverId = response.getValue("challenge").jsonObject.string("server_instance_id")
                        verifyChallenge(response, doc, serverId, 1, hash(h.keys.spki), h.origin, h.origin, "REGISTER")
                    }
                    val now = Instant.now()
                    for (offset in listOf(ZoneOffset.UTC, ZoneOffset.ofHours(3), ZoneOffset.ofHours(-4))) {
                        checkExpiry(now.plusSeconds(120).atOffset(offset).toString())
                        for (seconds in listOf(-1L, 240L)) {
                            val rejected = runCatching { checkExpiry(now.plusSeconds(seconds).atOffset(offset).toString()) }
                            assertEquals("ACCOUNT_CHALLENGE_EXPIRED", rejected.exceptionOrNull()?.message)
                        }
                    }
                    assertTrue(runCatching { checkExpiry("2026-12-30T12:00:00") }.isFailure)
                }
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun settingsRegistrationBindsOnlyTheExistingOfflineLogin() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.settings.update(NonSecretSettings(onboardingRevision = ONBOARDING_REVISION, pendingPublicId = "fixture_user"))
            val password = "fixture7!".toCharArray()
            try {
                h.acceptEnrollment(server)
                h.trust()
                assertFalse(h.runtime.registerNew("fixture_user", password))
                assertFalse(h.runtime.registerProfile("another_user", password))
                assertEquals(0, server.requestCount)
                assertNull(h.store.read())
                assertTrue(h.runtime.registerProfile("@Fixture_User", password))
                val account = requireNotNull(h.store.read())
                assertEquals("fixture_user", account.publicId)
                assertEquals(account.accountId, h.settings.settings.value.activeUserId?.value)
                assertEquals(account.accountId, h.store.ownership()?.accountId)
                assertTrue(hasCompletedOnboarding(h.settings.settings.value))
                assertTrue(h.runtime.state.value.recoveryUnsaved)
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                assertEquals(1, h.completions)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun settingsRegistrationLateLoginConflictFreesTheOriginalProfileForPairing() = runBlocking {
        for (interrupted in listOf(false, true)) MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.settings.update(NonSecretSettings(onboardingRevision = ONBOARDING_REVISION, pendingPublicId = "fixture_user",
                libraryRootTreeUri = "content://fixture/music"))
            val password = "fixture7!".toCharArray()
            try {
                h.trust()
                // A legacy login has no passport. Sona reports the conflict only at /complete.
                h.acceptEnrollment(server, loseFirstResponse = interrupted, registrationFailure = "public_id_unavailable")
                assertFalse(h.runtime.registerProfile("fixture_user", password))
                if (interrupted) {
                    assertTrue(h.credentials.hasPortableAccountPendingEnrollment())
                    val recovery = requireNotNull(h.store.recoveryExport())
                    try {
                        h.restart()
                        h.runtime.refresh()
                        assertNull(h.settings.settings.value.portableAccountId)
                        assertNull(h.store.ownership())
                        assertArrayEquals(recovery, h.store.recoveryExport())
                    } finally { recovery.fill(0) }
                    assertFalse(h.runtime.resume())
                }
                assertEquals("PUBLIC_ID_UNAVAILABLE", h.runtime.state.value.error)
                assertEquals(if (interrupted) 2 else 1, h.completions)
                assertNull(h.store.read())
                assertNull(h.store.ownership())
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                assertFalse(h.gate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT))
                val current = h.settings.settings.value
                assertNull(current.portableAccountId)
                assertNull(current.portableAccountKeyThumbprint)
                assertEquals("fixture_user", current.pendingPublicId)
                assertEquals("content://fixture/music", current.libraryRootTreeUri)
                assertTrue(hasCompletedOnboarding(current))
                assertEquals("PUBLIC_ID_UNAVAILABLE", h.runtime.state.value.forSettings(current).error)
                pairLegacyProfileByQr(h)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun lateLoginConflictClearsAfterSecondPhoneQrAndAccountRefresh() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val local = NonSecretSettings(onboardingRevision = ONBOARDING_REVISION, pendingPublicId = "fixture_user",
                libraryRootTreeUri = "content://fixture/music")
            h.settings.update(local)
            h.trust()
            h.acceptEnrollment(server, registrationFailure = "public_id_unavailable")
            val password = "fixture7!".toCharArray()
            try {
                assertFalse(h.runtime.registerProfile("fixture_user", password))
            } finally { password.fill('\u0000') }
            assertEquals(1, h.completions)
            assertEquals("PUBLIC_ID_UNAVAILABLE", h.runtime.state.value.error)
            assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
            assertNull(h.store.ownership())

            val phone = SecondPhoneServer(h)
            server.dispatcher = phone
            val recipient = h.phoneRecipient()
            recipient.inspectQr(scanQr(phone.qr()).toByteArray())
            assertTrue(recipient.state.value is SelfPairingRecipientState.AwaitingTrust)
            recipient.confirmTrust()
            assertTrue(recipient.state.value is SelfPairingRecipientState.WaitingForApproval)
            recipient.poll()
            val approval = recipient.state.value as SelfPairingRecipientState.AwaitingAccountConfirmation
            assertEquals(phone.user, approval.status.accountId)
            assertNull(h.settings.settings.value.m5Binding)
            recipient.confirmAccount(phone.user)
            assertEquals(SelfPairingRecipientState.Connected, recipient.state.value)
            val binding = requireNotNull(h.settings.settings.value.m5Binding)
            assertEquals(phone.session, binding.sessionId)

            // This must clear the actual error on the same runtime, even without the UI projection.
            h.runtime.refresh()
            assertNull(h.runtime.state.value.error)
            assertNull(h.runtime.state.value.profileFailure)
            assertEquals("fixture_user", h.runtime.state.value.serverPublicId)
            val saved = h.settings.settings.value
            assertEquals(binding, saved.m5Binding)
            assertEquals(phone.user, saved.activeUserId?.value)
            assertEquals(phone.device, saved.deviceId?.value)
            assertEquals(h.serverId, saved.activeServerProfileId?.value)
            assertEquals(local.pendingPublicId, saved.currentProfileLogin()?.publicId)
            assertEquals(local.pendingPublicId, saved.pendingPublicId)
            assertEquals(local.libraryRootTreeUri, saved.libraryRootTreeUri)
            assertEquals("KEEP_LOCAL", saved.m5LocalDataDecision)
            assertTrue(hasCompletedOnboarding(saved))
            assertNull(saved.portableAccountId)
            assertNull(h.store.read())
            assertFalse(h.credentials.hasSelfDevicePairingPendingRecipient())
            assertFalse(h.gate.isReservedBy(FirstBindCeremonyOwner.SELF_DEVICE_PAIRING))
            val material = requireNotNull(h.credentials.read(ServerProfileId(h.serverId)))
            try {
                val session = SessionCredentialEnvelopeCodec.decode(material)
                assertEquals(binding.bindingCommitId, session.bindingCommitId)
                assertEquals(phone.session, session.sessionId)
            } finally { material.fill(0) }
        }
    }

    private class SecondPhoneServer(h: Harness) : Dispatcher() {
        private val identity = SelfPairingIdentity(h.serverId, 1, hash(h.keys.spki), h.origin, h.origin)
        private val ceremony = UUID.randomUUID().toString()
        private val expiry = Instant.now().plusSeconds(900)
        private val prefix = "/api/v1/pairing/self-service/$ceremony"
        private lateinit var claim: JsonObject
        val user = UUID.randomUUID().toString()
        val device = UUID.randomUUID().toString()
        val session = UUID.randomUUID().toString()

        fun qr() = SelfPairingQr(ceremony, identity, expiry, SelfPairingProof.secret()).use {
            it.encode().toString(Charsets.UTF_8)
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.path == "/portable-accounts/current" && request.method == "GET" &&
                request.getHeader("Authorization") == "Bearer fixture-phone") {
                return json(buildJsonObject { put("public_id", "fixture_user"); put("account", JsonNull) })
            }
            if (request.method != "POST") return errorResponse("unexpected_request")
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            val response = buildJsonObject {
                put("contract_version", "v1"); put("schema_version", 1)
                when (request.path) {
                    "$prefix/claim", "$prefix/poll" -> {
                        val approved = request.path == "$prefix/poll"
                        if (!approved) claim = body
                        put("ceremony_id", ceremony); put("expires_at", expiry.toString())
                        put("state", if (approved) "APPROVED" else "CLAIMED")
                        put("revision", if (approved) 3 else 2); put("retry_after_seconds", 2)
                        put("claim_id", claim.string("claim_id")); put("device_name", claim.string("device_name"))
                        put("claim_request_sha256", claim.string("request_sha256"))
                        put("device_key_thumbprint_sha256", claim.string("device_key_thumbprint_sha256"))
                        put("comparison_code", SelfPairingProof.comparisonCode(identity, ceremony,
                            claim.string("request_sha256"), claim.string("device_key_thumbprint_sha256")))
                        if (approved) {
                            put("account_id", user); put("account_label", "Original profile")
                            put("approval_operation_id", UUID.randomUUID().toString())
                        }
                    }
                    "$prefix/exchange" -> {
                        val now = Instant.now()
                        put("exchange_id", body.string("exchange_id")); put("binding_commit_id", body.string("binding_commit_id"))
                        put("server_instance_id", identity.serverInstanceId); put("user_id", user)
                        put("device_id", device); put("session_id", session); put("refresh_generation", 0)
                        put("refresh_absolute_expires_at", now.plusSeconds(86400).toString())
                        put("receipt_expires_at", now.plusSeconds(86700).toString())
                        put("access_token", "fixture-phone"); put("access_expires_at", now.plusSeconds(300).toString())
                        put("replayed", false)
                    }
                }
            }
            return json(response).setHeader("Cache-Control", "no-store")
        }
    }

    private fun scanQr(payload: String): String {
        val matrix = InvitationQrEncoder.encode(payload)
        val scale = 8
        val side = matrix.side * scale
        val luma = ByteArray(side * side) { index ->
            if (matrix.isDark((index % side) / scale, (index / side) / scale)) 0 else 0xff.toByte()
        }
        // The generated image is square and aligned. ZXing's camera detector can mistake
        // random invitation data for a finder pattern. EnrollmentQrScannerTest covers camera detection.
        val source = PlanarYUVLuminanceSource(luma, side, side, 0, 0, side, side, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val decoded = QRCodeReader().decode(bitmap, mapOf(DecodeHintType.PURE_BARCODE to true)).text
        assertTrue("QR payload changed during decoding", decoded == payload)
        return decoded
    }

    private fun deviceInvitation(h: Harness, userId: String): String = scanQr(buildJsonObject {
        put("contract_version", "v1"); put("schema_version", "1")
        put("invitation_id", UUID.randomUUID().toString())
        put("invitation_secret", Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 }))
        put("server_instance_id", h.serverId); put("identity_epoch", "1")
        put("identity_thumbprint_sha256", hash(h.keys.spki))
        put("api_origin", h.origin); put("stream_origin", h.origin)
        put("user_id", userId); put("account_display_name", "Original profile")
        put("expires_at", Instant.now().plusSeconds(120).toString())
        put("secret_handling", "DISPLAY_ONCE_NO_CLIPBOARD_NO_LOG_NO_EXPORT")
    }.toString())

    private suspend fun pairLegacyProfileByQr(h: Harness) {
        val userId = UUID.randomUUID().toString()
        val deviceId = DeviceId(UUID.randomUUID().toString())
        val sessionId = UUID.randomUUID().toString()
        var exchanges = 0
        h.invitationExchange = { request ->
            exchanges++
            assertEquals(userId, request.snapshot.expectedUserId?.value)
            assertArrayEquals(ByteArray(32) { 7 }, request.invitationSecret)
            PairingNetworkResult.Success(EnrollmentSession(deviceId, sessionId, sessionId, 0,
                "fixture-access".toByteArray(), request.nextRefreshToken.copyOf()))
        }
        val invitation = deviceInvitation(h, userId)
        h.pairing.startDiscovery(scanQr(h.origin)).join()
        h.pairing.exchangeInvitation(invitation).join()
        assertTrue(h.pairing.state.value.pairing is PairingState.AwaitingTrust)
        assertFalse(h.pairing.state.value.trustConfirmed)
        assertEquals(0, exchanges)
        h.pairing.confirmTrust()
        h.pairing.exchangeInvitation(invitation).join()
        val confirmation = h.pairing.state.value.pairing as PairingState.AwaitingConfirmation
        assertEquals(userId, confirmation.snapshot.expectedUserId?.value)
        assertEquals("Original profile", h.pairing.state.value.accountLabel)
        assertTrue(h.pairing.state.value.localDataChoiceRequired)
        assertNull(h.settings.settings.value.m5Binding)
        assertEquals(0, exchanges)
        h.pairing.chooseLocalData(review = false).join()
        assertEquals(1, exchanges)
        assertTrue(h.pairing.state.value.pairing is PairingState.Connected)
        val bound = h.settings.settings.value
        val binding = requireNotNull(bound.m5Binding)
        assertEquals(confirmation.snapshot.bindingCommitId, binding.bindingCommitId)
        assertEquals(userId, bound.activeUserId?.value)
        assertEquals(deviceId, bound.deviceId)
        assertEquals("KEEP_LOCAL", bound.m5LocalDataDecision)
        assertEquals("content://fixture/music", bound.libraryRootTreeUri)
        assertEquals("fixture_user", bound.pendingPublicId)
        assertNull(bound.portableAccountId)
        assertNull(bound.m5PendingExchangeCheckpoint)
        assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
        assertFalse(h.gate.isReservedBy(FirstBindCeremonyOwner.M5))
        assertFalse(h.gate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT))
        val material = requireNotNull(h.credentials.read(requireNotNull(bound.activeServerProfileId)))
        try {
            val saved = SessionCredentialEnvelopeCodec.decode(material)
            assertEquals(binding.bindingCommitId, saved.bindingCommitId)
            assertEquals(sessionId, saved.sessionId)
            assertNull(saved.m5PendingExchangeRequest)
        } finally { material.fill(0) }
        assertNull(h.runtime.state.value.forSettings(bound).error)
    }

    @Test fun lateLoginConflictNeverReleasesAnExistingPassportForAnUnrelatedQr() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                assertTrue(h.runtime.create("fixture_user", password))
                val local = requireNotNull(h.store.read())
                h.trust()
                h.acceptEnrollment(server, local, registrationFailure = "public_id_unavailable")
                assertFalse(h.runtime.connect("fixture_user", password, register = true))
                assertEquals("PUBLIC_ID_UNAVAILABLE", h.runtime.state.value.error)
                assertEquals(1, h.completions)
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                h.trust()
                h.invitationExchange = { error("Unrelated account must never reach exchange") }
                h.pairing.exchangeInvitation(deviceInvitation(h, UUID.randomUUID().toString())).join()
                assertTrue(h.pairing.state.value.pairing is PairingState.Blocked)
                assertNull(h.settings.settings.value.m5Binding)
                assertEquals(local.accountId, h.settings.settings.value.portableAccountId)
                assertEquals(local.fields, h.store.read()?.fields)
                assertEquals(local.accountId, h.store.ownership()?.accountId)
                assertTrue(h.store.hasUnsavedRecovery())
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun settingsRegistrationRetainsTheProfileAndRecoveryAfterLateRejection() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.settings.update(NonSecretSettings(onboardingRevision = ONBOARDING_REVISION, pendingPublicId = "fixture_user"))
            val password = "fixture7!".toCharArray()
            try {
                h.trust()
                PortableAccountCrypto.create("fixture_user", password).use { other ->
                    server.enqueue(json(h.challenge(other.document, "LOGIN")))
                    assertFalse(h.runtime.registerProfile("fixture_user", password))
                    assertEquals("PUBLIC_ID_UNAVAILABLE", h.runtime.state.value.error)
                    assertNull(h.store.read())
                }
                h.acceptEnrollment(server, registrationFailure = "account_limit_reached")
                assertFalse(h.runtime.registerProfile("fixture_user", password))
                assertEquals("ACCOUNT_LIMIT_REACHED", h.runtime.state.value.error)
                val account = requireNotNull(h.store.read())
                assertEquals(account.accountId, h.settings.settings.value.portableAccountId)
                assertEquals("fixture_user", h.settings.settings.value.pendingPublicId)
                assertTrue(hasCompletedOnboarding(h.settings.settings.value))
                assertTrue(h.runtime.state.value.recoveryUnsaved)
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                h.trust()
                assertFalse(h.runtime.registerProfile("fixture_user", password))
                h.acceptEnrollment(server, account)
                assertTrue(h.runtime.connect("fixture_user", password, register = true))
                assertEquals(account.accountId, h.settings.settings.value.activeUserId?.value)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun firstRegistrationRequiresTrustAndSavesTheRecoveryFileAndBinding() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                h.acceptEnrollment(server)
                assertFalse(h.runtime.registerNew("fixture_user", password))
                assertEquals("ACCOUNT_SERVER_TRUST_REQUIRED", h.runtime.state.value.error)
                assertEquals(0, server.requestCount)
                assertNull(h.store.read())
                h.trust()
                assertTrue(h.runtime.registerNew("@Fixture_User", password))
                val account = requireNotNull(h.store.read())
                assertEquals("fixture_user", account.publicId)
                assertEquals(account.accountId, h.settings.settings.value.activeUserId?.value)
                assertEquals(account.accountId, h.settings.settings.value.portableAccountId)
                assertTrue(h.pairing.state.value.pairing is PairingState.Connected)
                assertTrue(h.runtime.state.value.recoveryUnsaved)
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                assertTrue(h.store.verify("fixture_user", password))
                val recovery = requireNotNull(h.store.recoveryExport())
                try {
                    PortableRecoveryFile.parse(recovery).use { assertEquals(account.fields, it.document.fields) }
                } finally { recovery.fill(0) }
                assertEquals(1, h.completions)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun firstRegistrationRejectsAnExistingLoginAndKeepsLocalIdentityIntact() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                PortableAccountCrypto.create("fixture_user", password).use { account ->
                    server.enqueue(json(h.challenge(account.document, "LOGIN")))
                    h.trust()
                    assertFalse(h.runtime.registerNew("fixture_user", password))
                    assertEquals("PUBLIC_ID_UNAVAILABLE", h.runtime.state.value.error)
                    assertEquals(1, server.requestCount)
                    assertNull(h.store.read())
                    assertNull(h.settings.settings.value.portableAccountId)
                }
                h.pairing.leaveSignInDiscovery()
                assertTrue(h.runtime.create("local_user", password))
                val saved = requireNotNull(h.store.read())
                h.trust()
                assertFalse(h.runtime.registerNew("fixture_user", password))
                assertEquals("ACCOUNT_ALREADY_EXISTS", h.runtime.state.value.error)
                assertEquals(saved.fields, h.store.read()?.fields)
                assertEquals(1, server.requestCount)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun rejectedChallengeAndLateIdCollisionAllowTryingAnotherLogin() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                server.enqueue(errorResponse("account_authentication_failed"))
                server.enqueue(errorResponse("registration_closed"))
                h.trust()
                assertFalse(h.runtime.registerNew("fixture_user", password))
                assertEquals("REGISTRATION_CLOSED", h.runtime.state.value.error)
                assertNull(h.store.read())
                assertNull(h.settings.settings.value.pendingPublicId)
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())

                h.acceptEnrollment(server, registrationFailure = "account_limit_reached")
                assertFalse(h.runtime.registerNew("fixture_user", password))
                assertEquals("ACCOUNT_LIMIT_REACHED", h.runtime.state.value.error)
                assertNull(h.store.read())
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                h.trust()
                h.acceptEnrollment(server, registrationFailure = "public_id_unavailable")
                assertFalse(h.runtime.registerNew("fixture_user", password))
                assertEquals("PUBLIC_ID_UNAVAILABLE", h.runtime.state.value.error)
                assertNull(h.store.read())
                assertNull(h.settings.settings.value.portableAccountId)
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                assertFalse(h.gate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT))
                h.acceptEnrollment(server)
                h.trust()
                assertTrue(h.runtime.registerNew("other_user", password))
                assertEquals("other_user", h.settings.settings.value.pendingPublicId)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun lateRejectionAfterExpiryReleasesOnlyTheRequestAndKeepsTheSavedAccount() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.settings.update(NonSecretSettings(onboardingRevision = ONBOARDING_REVISION))
            val password = "fixture7!".toCharArray()
            try {
                h.acceptEnrollment(server, registrationFailure = "account_challenge_expired")
                h.trust()
                assertFalse(h.runtime.registerNew("fixture_user", password))
                assertFalse(hasCompletedOnboarding(h.settings.settings.value))
                val saved = requireNotNull(h.store.read())
                val recovery = requireNotNull(h.store.recoveryExport())
                try {
                    for (error in listOf("public_id_unavailable", "account_limit_reached")) {
                        h.restart()
                        h.acceptEnrollment(server, saved, registrationFailure = error)
                        h.trust()
                        assertFalse(h.runtime.connect(saved.publicId, password, register = true))
                        assertEquals(error.uppercase(), h.runtime.state.value.error)
                        assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                        assertFalse(h.gate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT))
                        assertEquals(saved.fields, h.store.read()?.fields)
                        assertEquals(saved.accountId, h.settings.settings.value.portableAccountId)
                        assertArrayEquals(recovery, h.store.recoveryExport())
                        assertNull(h.settings.settings.value.m5Binding)
                    }
                    h.acceptEnrollment(server, saved)
                    h.trust()
                    assertTrue(h.runtime.connect(saved.publicId, password, register = true))
                    assertEquals(saved.accountId, h.settings.settings.value.activeUserId?.value)
                    assertArrayEquals(recovery, h.store.recoveryExport())
                } finally { recovery.fill(0) }
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun interruptedFirstRegistrationRetainsRecoveryAndReplaysExactly() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                h.acceptEnrollment(server, loseFirstResponse = true)
                h.trust()
                h.credentials.failNextRootWrite = true
                assertFalse(h.runtime.registerNew("fixture_user", password))
                assertTrue(h.runtime.state.value.pendingEnrollment)
                assertEquals(0, h.completions)
                h.restart()
                assertFalse(h.runtime.resume())
                assertTrue(h.runtime.state.value.pendingEnrollment)
                val before = requireNotNull(h.store.recoveryExport())
                h.restart()
                assertTrue(h.runtime.resume())
                assertEquals(2, h.completions)
                val after = requireNotNull(h.store.recoveryExport())
                try { assertArrayEquals(before, after) } finally { before.fill(0); after.fill(0) }
                assertTrue(h.runtime.state.value.recoveryUnsaved)
                assertFalse(h.runtime.state.value.pendingEnrollment)
                assertTrue(h.pairing.state.value.pairing is PairingState.Connected)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun pendingOnboardingBlocksOtherFormsAndOnlyRetriesTheDisplayedRequest() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.settings.update(NonSecretSettings(onboardingRevision = ONBOARDING_REVISION))
            val password = "fixture7!".toCharArray()
            try {
                h.acceptEnrollment(server, loseFirstResponse = true)
                assertFalse(h.runtime.connectOnboarding(h.origin, "fixture_user", password, Enrollment.REGISTER_NEW) { true })
                assertEquals(0, h.settings.settings.value.onboardingRevision)
                val target = requireNotNull(h.runtime.state.value.pendingConnection)
                assertEquals(h.origin, target.apiOrigin)
                assertEquals("fixture_user", target.publicId)
                assertNotNull(target.bindingCommitId)
                val journal = requireNotNull(h.credentials.read(CredentialJournalSlots.portableEnrollment))
                val discover = h.discover
                val origins = mutableListOf<String>()
                h.discover = { origins += it; discover(it) }
                h.restart()
                try {
                    val other = "https://other.example"
                    assertFalse(h.runtime.connectOnboarding(other, target.publicId, password, Enrollment.SIGN_IN) { true })
                    assertFalse(h.runtime.connectOnboarding(other, "other_user", password, Enrollment.REGISTER_NEW) { true })
                    assertEquals("ACCOUNT_CONNECTION_OUTCOME_PENDING", h.runtime.state.value.error)
                    assertFalse(h.runtime.signInLocal(target.publicId, password))
                    assertFalse(h.runtime.resume(target.copy(apiOrigin = other)))
                    assertFalse(h.runtime.resume(target.copy(publicId = "other_user")))
                    assertFalse(h.runtime.resume(target.copy(bindingCommitId = UUID.randomUUID().toString())))
                    assertTrue(origins.isEmpty())
                    assertEquals(1, h.completions)
                    assertNull(h.settings.settings.value.m5Binding)
                    assertEquals(target, h.runtime.state.value.pendingConnection)
                    val unchanged = requireNotNull(h.credentials.read(CredentialJournalSlots.portableEnrollment))
                    try { assertArrayEquals(journal, unchanged) } finally { unchanged.fill(0) }
                } finally { journal.fill(0) }
                val entered = CompletableDeferred<Unit>()
                val proceed = CompletableDeferred<Unit>()
                h.discover = { address ->
                    origins += address
                    entered.complete(Unit)
                    proceed.await()
                    discover(address)
                }
                val retry = async { h.runtime.resume(target) }
                try {
                    withTimeout(5_000) { entered.await() }
                    assertFalse(h.runtime.resume(target))
                } finally { proceed.complete(Unit) }
                assertTrue(retry.await())
                assertEquals(listOf(h.origin), origins)
                assertEquals(2, h.completions)
                assertEquals(target.bindingCommitId, h.settings.settings.value.m5Binding?.bindingCommitId)
                assertNull(h.runtime.state.value.pendingConnection)
                assertTrue(h.runtime.state.value.recoveryUnsaved)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun lateSuccessCannotCommitOrEraseANewerEnrollmentForTheSameAccount() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            val replyReady = CompletableDeferred<Unit>()
            val releaseReply = CompletableDeferred<Unit>()
            try {
                assertTrue(h.runtime.create("fixture_user", password))
                val account = requireNotNull(h.store.read())
                h.acceptEnrollment(server, account)
                val accepting = server.dispatcher
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val response = accepting.dispatch(request)
                        if (request.path == "/portable-accounts/complete") {
                            replyReady.complete(Unit)
                            runBlocking { withTimeout(10_000) { releaseReply.await() } }
                        }
                        return response
                    }
                }
                h.trust()
                val previous = h.runtime
                val previousPairing = h.pairing
                val late = async { previous.connect(account.publicId, password, register = true) }
                withTimeout(10_000) { replyReady.await() }
                val exchange = previousPairing.state.value.pairing as PairingState.ExchangingInvitation

                // A new activity sees an expired receipt and starts a second signed operation.
                h.restart()
                h.acceptEnrollment(server, account, registrationFailure = "account_receipt_expired")
                assertFalse(h.runtime.resume())
                assertEquals("ACCOUNT_RECEIPT_EXPIRED", h.runtime.state.value.error)
                val device = UUID.randomUUID().toString()
                h.acceptEnrollment(server, account, loginDeviceId = device, registrationFailure = "account_server_unavailable")
                assertFalse(h.runtime.connectOnboarding(h.origin, account.publicId, password, Enrollment.CONNECT_LOCAL) { true })
                val target = requireNotNull(h.runtime.state.value.pendingConnection)
                assertNotEquals(exchange.snapshot.bindingCommitId, target.bindingCommitId)
                val slot = CredentialJournalSlots.portableEnrollment
                val newer = requireNotNull(h.credentials.read(slot))
                try {
                    releaseReply.complete(Unit)
                    assertFalse(withTimeout(10_000) { late.await() })
                    assertEquals("ACCOUNT_CONTEXT_CHANGED", previous.state.value.error)
                    assertSame(exchange, previousPairing.state.value.pairing)
                    assertNull(h.settings.settings.value.m5Binding)
                    assertNull(h.credentials.read(exchange.snapshot.serverProfileId))
                    val remaining = requireNotNull(h.credentials.read(slot))
                    try { assertArrayEquals(newer, remaining) } finally { remaining.fill(0) }
                } finally { newer.fill(0) }
                h.acceptEnrollment(server, account, loginDeviceId = device)
                assertTrue(h.runtime.resume(target))
                assertEquals(target.bindingCommitId, h.settings.settings.value.m5Binding?.bindingCommitId)
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
            } finally {
                releaseReply.complete(Unit)
                password.fill('\u0000')
            }
        }
    }

    @Test fun interruptedLocalSetupDoesNotAuthorizeServerRegistration() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                assertTrue(h.runtime.create("local_user", password))
                val owner = requireNotNull(h.store.read())
                // Process stops before the UI writes the onboarding revision.
                h.restart()
                h.runtime.refresh()
                assertTrue(h.runtime.state.value.recoveryUnsaved)
                assertTrue(h.runtime.state.value.offlineRecoveryAllowed)
                assertNull(h.settings.settings.value.onboardingRegistrationOrigin)
                h.discover = { error("Offline setup must not contact a server") }
                assertFalse(h.runtime.connectOnboarding(h.origin, owner.publicId, password, Enrollment.CONNECT_LOCAL) { true })
                assertEquals("ACCOUNT_CONTEXT_CHANGED", h.runtime.state.value.error)
                assertTrue(h.runtime.signInLocal(owner.publicId, password))
                assertEquals(owner.fields, h.store.read()?.fields)
                assertEquals(0, server.requestCount)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun expiredChallengeContinuesOnlyWithSavedCredentialsAndRegistersTheSameRoot() = runBlocking {
        withExpiredRegistration("account_challenge_expired") { server, h, account, password ->
            h.restart()
            h.runtime.refresh()
            val retainedOrigin = requireNotNull(h.settings.settings.value.onboardingRegistrationOrigin)
            assertEquals(h.origin, retainedOrigin)
            assertNull(h.runtime.state.value.pendingConnection)
            assertEquals(account.publicId, h.runtime.state.value.publicId)
            assertTrue(h.runtime.state.value.recoveryUnsaved)
            val discover = h.discover
            h.discover = { fail("Check saved credentials before discovery"); discover(it) }
            val wrong = "incorrect7!".toCharArray()
            try {
                assertFalse(h.runtime.connectOnboarding(h.origin, "other_user", password, Enrollment.CONNECT_LOCAL) { true })
                assertFalse(h.runtime.connectOnboarding(h.origin, account.publicId, wrong, Enrollment.CONNECT_LOCAL) { true })
                assertEquals("ACCOUNT_SAVED_PASSWORD_INVALID", h.runtime.state.value.error)
                assertFalse(h.runtime.signInLocal(account.publicId, wrong))
            } finally { wrong.fill('\u0000') }
            assertNull(h.settings.settings.value.m5Binding)
            h.discover = discover
            h.acceptEnrollment(server)
            val before = h.registrationChallenges
            assertTrue(h.runtime.connectOnboarding(retainedOrigin, account.publicId, password, Enrollment.CONNECT_LOCAL) { true })
            assertEquals(before + 1, h.registrationChallenges)
            assertEquals(account.accountId, h.settings.settings.value.activeUserId?.value)
        }
    }

    @Test fun expiredRegistrationCannotReplaceTheOwnerWithAnUnrelatedAccountUsingTheSameId() = runBlocking {
        withExpiredRegistration("account_challenge_expired") { server, h, saved, password ->
            PortableAccountCrypto.create(saved.publicId, password).use { other ->
                h.acceptEnrollment(server, other.document, loginDeviceId = UUID.randomUUID().toString())
                val before = server.requestCount
                assertFalse(h.runtime.connectOnboarding(h.origin, saved.publicId, password, Enrollment.CONNECT_LOCAL) { true })
                assertEquals("ACCOUNT_IDENTITY_CONFLICT", h.runtime.state.value.error)
                assertEquals(before + 1, server.requestCount)
                assertNull(h.settings.settings.value.m5Binding)
                assertEquals(saved.accountId, h.settings.settings.value.portableAccountId)
                assertTrue(h.runtime.signInLocal(saved.publicId, password))
            }
        }
    }

    @Test fun expiredReceiptSignsInToTheSavedAccountWithoutRegisteringAgain() = runBlocking {
        withExpiredRegistration("account_receipt_expired") { server, h, account, password ->
            val device = UUID.randomUUID().toString()
            h.acceptEnrollment(server, account, loginDeviceId = device)
            val before = h.registrationChallenges
            assertTrue(h.runtime.connectOnboarding(h.origin, account.publicId, password, Enrollment.CONNECT_LOCAL) { true })
            assertEquals(before, h.registrationChallenges)
            assertEquals(device, h.settings.settings.value.deviceId?.value)
            assertEquals(account.accountId, h.settings.settings.value.activeUserId?.value)
        }
    }

    @Test fun rejectedContinuationReleasesEnrollmentAndPreservesOfflineAccess() = runBlocking {
        withExpiredRegistration("account_challenge_expired") { server, h, account, password ->
            for (code in listOf("public_id_unavailable", "account_limit_reached", "registration_closed", "account_device_limit_reached")) {
                val device = if (code == "account_device_limit_reached") UUID.randomUUID().toString() else null
                h.acceptEnrollment(server, account, loginDeviceId = device, registrationFailure = code)
                assertFalse(h.runtime.connectOnboarding(h.origin, account.publicId, password, Enrollment.CONNECT_LOCAL) { true })
                assertEquals(code.uppercase(), h.runtime.state.value.error)
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                assertFalse(h.gate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT))
                assertNull(h.settings.settings.value.m5Binding)
                assertEquals(account.accountId, h.settings.settings.value.portableAccountId)
            }
            assertTrue(h.runtime.signInLocal(account.publicId, password))
            assertTrue(h.runtime.state.value.recoveryUnsaved)
        }
    }

    private suspend fun withExpiredRegistration(
        expiry: String, check: suspend (MockWebServer, Harness, PortableAccountDocument, CharArray) -> Unit,
    ) {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                h.acceptEnrollment(server, loseFirstResponse = true, registrationFailure = expiry)
                h.trust()
                assertFalse(h.runtime.registerNew("fixture_user", password))
                val account = requireNotNull(h.store.read())
                val recovery = requireNotNull(h.store.recoveryExport())
                try {
                    h.restart()
                    assertFalse(h.runtime.resume())
                    assertEquals(expiry.uppercase(), h.runtime.state.value.error)
                    assertEquals(h.origin, h.settings.settings.value.onboardingRegistrationOrigin)
                    assertNull(h.settings.settings.value.serverBaseUrl)
                    assertEquals(account.publicId, h.runtime.state.value.publicId)
                    assertTrue(h.runtime.state.value.recoveryUnsaved)
                    assertFalse(h.runtime.state.value.pendingEnrollment)
                    assertNull(h.settings.settings.value.m5Binding)
                    check(server, h, account, password)
                    assertEquals(account.fields, h.store.read()?.fields)
                    val after = requireNotNull(h.store.recoveryExport())
                    try { assertArrayEquals(recovery, after) } finally { after.fill(0) }
                } finally { recovery.fill(0) }
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun replacingTheAccountScreenOnBindingDoesNotCancelSessionCompletion() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                assertTrue(h.runtime.create("fixture_user", password))
                val account = requireNotNull(h.store.read())
                h.acceptEnrollment(server, account)
                h.trust()
                val form = launch(start = CoroutineStart.LAZY) {
                    h.runtime.connect(account.publicId, password, register = true)
                }
                h.settings.afterBindingPublished = {
                    form.cancel()
                    yield()
                }
                form.start()
                form.join()
                assertTrue(form.isCancelled)
                val saved = requireNotNull(h.settings.settings.value.m5Binding)
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                val state = withTimeout(10_000) { h.pairing.state.first { it.pairing is PairingState.Connected } }
                assertEquals(saved.bindingCommitId, (state.pairing as PairingState.Connected).snapshot.bindingCommitId)
                h.restart()
                h.pairing.recoverAndRefresh()
                assertTrue(h.pairing.state.value.pairing is PairingState.Connected)
                assertEquals(saved, h.settings.settings.value.m5Binding)
                assertEquals(1, h.completions)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun committedEnrollmentRestoresTheSameSessionWhenJournalCleanupWasInterrupted() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                assertTrue(h.runtime.create("fixture_user", password))
                val account = requireNotNull(h.store.read())
                h.acceptEnrollment(server, account)
                h.trust()
                h.credentials.failNextEnrollmentClear = true
                assertFalse(h.runtime.connect(account.publicId, password, register = true))
                val saved = h.settings.settings.value
                val binding = requireNotNull(saved.m5Binding)
                assertTrue(h.credentials.hasPortableAccountPendingEnrollment())
                h.restart()
                assertTrue(h.runtime.resume())
                val connected = h.pairing.state.value.pairing as PairingState.Connected
                assertEquals(binding.bindingCommitId, connected.snapshot.bindingCommitId)
                assertEquals(saved.activeUserId, connected.snapshot.expectedUserId)
                assertEquals(saved.deviceId, connected.snapshot.expectedDeviceId)
                assertEquals(binding, h.settings.settings.value.m5Binding)
                assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                assertFalse(h.runtime.state.value.pendingEnrollment)
                assertTrue(h.runtime.state.value.serverCopyReady)
                assertEquals(1, h.completions)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun startupResumeWaitsForConcurrentStatusRefreshAndReplaysOnlyThePendingRequest() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                assertTrue(h.runtime.create("fixture_user", password))
                val account = requireNotNull(h.store.read())
                h.acceptEnrollment(server, account, loseFirstResponse = true)
                h.trust()
                assertFalse(h.runtime.connect(account.publicId, password, register = true))
                assertNull(h.settings.settings.value.m5Binding)
                h.restart()
                val releaseRefresh = CompletableDeferred<Unit>()
                h.credentials.nextEnrollmentRead = { releaseRefresh.await() }
                val refresh = launch(start = CoroutineStart.UNDISPATCHED) { h.runtime.refresh() }
                val retry = async { h.runtime.resume() }
                try {
                    assertNull(withTimeoutOrNull(500) { retry.await() })
                } finally { releaseRefresh.complete(Unit) }
                refresh.join()
                assertTrue(withTimeout(10_000) { retry.await() })
                assertFalse(h.runtime.state.value.pendingEnrollment)
                assertEquals(2, h.completions)
                assertTrue(h.pairing.state.value.pairing is PairingState.Connected)
                assertEquals(account.accountId, h.settings.settings.value.activeUserId?.value)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun legacyLogoutUsesDeviceSessionAndKeepsBindingUntilServerConfirms() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.bindLegacy()
            val bound = h.settings.settings.value
            val profile = requireNotNull(bound.activeServerProfileId)
            val session = requireNotNull(h.credentials.read(profile))
            assertFalse(h.runtime.confirmLifecycle(RuntimeLifecycleAction.LOGOUT_CURRENT, "", charArrayOf()))
            assertFalse(h.settings.settings.value.accountSignedOut)
            assertNull(h.pairing.state.value.pendingLifecycle)
            assertEquals(bound.m5Binding, h.settings.settings.value.m5Binding)
            assertArrayEquals(session, h.credentials.read(profile))
            h.lifecycleResult = PairingNetworkResult.Success(Unit)
            assertTrue(h.runtime.confirmLifecycle(RuntimeLifecycleAction.LOGOUT_CURRENT, "", charArrayOf()))
            assertTrue(h.settings.settings.value.accountSignedOut)
            assertNull(h.settings.settings.value.m5Binding)
            assertNull(h.settings.settings.value.activeServerProfileId)
            assertNull(h.credentials.read(profile))
            assertNull(h.store.read())
            assertEquals(2, h.lifecycleCalls.size)
            assertEquals(h.lifecycleCalls[0], h.lifecycleCalls[1])
            assertNull(h.lifecycleCalls[0].portableAuthorization)
            assertTrue(h.logoutJobs.isEmpty())
            session.fill(0)
        }
    }

    @Test fun cancellingTheFormAsTheBindingDisappearsCannotInterruptConfirmedLogout() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.bindLegacy()
            val profile = requireNotNull(h.settings.settings.value.activeServerProfileId)
            h.lifecycleResult = PairingNetworkResult.Success(Unit)
            val form = launch(start = CoroutineStart.LAZY) {
                h.runtime.confirmLifecycle(RuntimeLifecycleAction.LOGOUT_CURRENT, "", charArrayOf())
            }
            h.settings.afterBindingCleared = {
                assertTrue(h.settings.settings.value.accountSignedOut)
                form.cancel()
                yield()
            }
            form.start()
            form.join()
            assertTrue(form.isCancelled)
            assertEquals(1, h.lifecycleCalls.size)
            assertNull(h.credentials.read(profile))
            assertEquals(PairingState.NotConnected, h.pairing.state.value.pairing)
            assertFalse(h.gate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT))
            h.restart()
            assertTrue(h.settings.settings.value.accountSignedOut)
        }
    }

    @Test fun confirmedLogoutCannotClearANewerBindingForTheSameServer() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.bindLegacy()
            val bound = h.settings.settings.value
            val replacement = requireNotNull(bound.m5Binding).copy(bindingCommitId = java.util.UUID.randomUUID().toString())
            h.lifecycleResult = PairingNetworkResult.Success(Unit)
            h.beforeLifecycleResponse = { h.settings.update(bound.copy(m5Binding = replacement)) }
            assertFalse(h.runtime.confirmLifecycle(RuntimeLifecycleAction.LOGOUT_CURRENT, "", charArrayOf()))
            assertEquals(1, h.lifecycleCalls.size)
            assertEquals(replacement, h.settings.settings.value.m5Binding)
            assertFalse(h.settings.settings.value.accountSignedOut)
            assertNotNull(h.credentials.read(requireNotNull(bound.activeServerProfileId)))
            assertNull(h.pairing.state.value.pendingLifecycle)
        }
    }

    @Test fun authenticatedLogoutEndsOneSessionAndKeepsTheSavedAccount() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                assertTrue(h.runtime.create("fixture_user", password))
                val account = requireNotNull(h.store.read())
                h.acceptEnrollment(server, account)
                h.trust()
                assertTrue(h.runtime.connect(account.publicId, password, register = true))
                h.lifecycleResult = PairingNetworkResult.Success(Unit)
                assertTrue(h.runtime.confirmLifecycle(RuntimeLifecycleAction.LOGOUT_CURRENT, account.publicId, password))
                assertTrue(h.settings.settings.value.accountSignedOut)
                assertNull(h.settings.settings.value.m5Binding)
                assertEquals(account.fields, h.store.read()?.fields)
                val command = h.lifecycleCalls.single()
                assertEquals(LifecycleAction.LOGOUT_CURRENT, command.action)
                assertNotNull(command.portableAuthorization)
                assertTrue(h.logoutJobs.isEmpty())
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun offlineSignOutRequiresAnOutageExplicitConfirmationAndTheLocalPassword() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            assertFalse(h.runtime.signOut())
            assertFalse(h.runtime.signOutDeferred(account.publicId, password))
            h.rejectReauthentication = true
            h.assertSignOutUnavailable(account, password)
            assertFalse(h.runtime.signOutDeferred(account.publicId, "wrong7!".toCharArray()))
            assertEquals("ACCOUNT_AUTHENTICATION_FAILED", h.runtime.state.value.error)
            assertTrue(h.logoutJobs.isEmpty())
            assertEquals(bound, h.settings.settings.value)
            assertTrue(h.runtime.signOutDeferred(account.publicId, password))
            h.assertSignedOutWithPendingExit(bound, account)
            assertEquals(1, h.reauthRequests.size)
            assertTrue(h.lifecycleCalls.isEmpty())
        }
    }

    @Test fun timedOutSignOutReplaysOnlyTheDeferredExitAfterRestart() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            val binding = requireNotNull(bound.m5Binding)
            h.lifecycleResult = serverTimeout()
            h.assertSignOutUnavailable(account, password)
            assertTrue(h.runtime.signOutDeferred(account.publicId, password))
            h.assertSignedOutWithPendingExit(bound, account)
            val signedOut = h.settings.settings.value
            val job = h.logoutJobs.single()
            assertNotEquals(h.lifecycleCalls.single().operationId, job.toString())
            var pending: JsonObject? = null
            assertFalse(DeferredLogout.deliver(job, h.credentials, h.settings) { origin, body ->
                assertEquals(h.origin, origin)
                val request = body.getValue("request").jsonObject
                assertEquals("LOGOUT_DEFERRED", request.string("action"))
                assertEquals(job.toString(), request.string("operation_id"))
                assertEquals(binding.sessionId, request.string("session_id"))
                assertEquals(binding.sessionFamilyId, request.string("family_id"))
                pending = body
                false
            })
            h.restart()
            var deliveries = 0
            assertTrue(DeferredLogout.deliver(job, h.credentials, h.settings) { origin, body ->
                assertEquals(h.origin, origin)
                assertEquals(requireNotNull(pending), body)
                deliveries++
                true
            })
            assertEquals(1, deliveries)
            assertNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
            assertEquals(signedOut, h.settings.settings.value)
            assertEquals(account.fields, h.store.read()?.fields)
            assertEquals(1, h.reauthRequests.size)
            assertEquals(1, h.lifecycleCalls.size)
        }
    }

    private suspend fun Harness.logoutStart(job: UUID): Long {
        val bytes = requireNotNull(credentials.read(CredentialJournalSlots.deferredLogout(job)))
        return try {
            val entry = requireNotNull(SessionCredentialEnvelopeCodec.decode(bytes).portableAccountPendingCommand)
            Json.parseToJsonElement(entry).jsonObject.number("expires") - 90 * dayMs
        } finally { bytes.fill(0) }
    }

    @Test fun signOutSwitchesToDailyRetriesAt24HoursAndStopsOnSuccess() = runBlocking {
        withPendingSignOut { h, _, _, _, job ->
            val start = h.logoutStart(job)
            val attempts = mutableListOf<Long>()
            val scheduled = mutableListOf<Long>()
            val payloads = mutableSetOf<JsonObject>()
            suspend fun attempt(now: Long, success: Boolean = false) = DeferredLogout.deliver(
                job, h.credentials, h.settings, nowMs = now, scheduleAt = { scheduled += it },
            ) { origin, body ->
                assertEquals(h.origin, origin)
                payloads += body
                attempts += now
                success
            }
            assertFalse(attempt(start))
            assertFalse(attempt(start + dayMs - 1))
            assertTrue(scheduled.isEmpty())
            assertTrue(attempt(start + dayMs))
            val due = start + 2 * dayMs
            assertEquals(listOf(due), scheduled)
            assertNotNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
            h.restart()
            assertTrue(attempt(due - 1))
            assertEquals(listOf(due, due), scheduled)
            assertTrue(attempt(due, success = true))
            assertNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
            assertTrue(attempt(due + dayMs))
            assertEquals(listOf(start, start + dayMs - 1, start + dayMs, due), attempts)
            assertEquals(1, payloads.size)
            assertEquals(listOf(due, due), scheduled)
        }
    }

    @Test fun dailySignOutSurvivesInterruptionDuringDeliveryOrScheduling() = runBlocking {
        withPendingSignOut { h, _, _, _, job ->
            val first = h.logoutStart(job) + dayMs + 1234
            val stopped = IOException("worker stopped")
            for (now in listOf(first, first + dayMs)) {
                val due = now + dayMs
                var attempts = 0
                val failure = runCatching {
                    DeferredLogout.deliver(job, h.credentials, h.settings, nowMs = now, scheduleAt = {
                        assertEquals(due, it)
                        throw stopped
                    }) { _, _ ->
                        attempts++
                        if (now == first) throw stopped
                        false
                    }
                }.exceptionOrNull()
                assertSame(stopped, failure)
                assertEquals(1, attempts)
                h.restart()
                val scheduled = mutableListOf<Long>()
                assertTrue(DeferredLogout.deliver(job, h.credentials, h.settings,
                    nowMs = now + 1, scheduleAt = { scheduled += it },
                ) { _, _ -> error("restart sent a second request before the daily retry") })
                assertEquals(listOf(due), scheduled)
            }
        }
    }

    @Test fun signInDuringDailyDeliveryDoesNotRequeueTheRetiredLogout() = runBlocking {
        withPendingSignOut { h, account, password, previous, job ->
            val now = h.logoutStart(job) + dayMs
            assertTrue(withTimeout(15_000) {
                DeferredLogout.deliver(job, h.credentials, h.settings, nowMs = now,
                    scheduleAt = { error("rescheduled after concurrent login") },
                ) { _, _ ->
                    assertTrue(h.runtime.connect(account.publicId, password, register = false))
                    false
                }
            })
            assertTrue(h.logoutJobs.isEmpty())
            assertNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
            h.assertNewSession(previous, account, password)
        }
    }

    @Test fun lastDailySignOutRetryIsCappedAtExpiryAndNeverSendsAfterwards() = runBlocking {
        withPendingSignOut { h, _, _, _, job ->
            val expires = h.logoutStart(job) + 90 * dayMs
            val scheduled = mutableListOf<Long>()
            var attempts = 0
            assertTrue(DeferredLogout.deliver(job, h.credentials, h.settings,
                nowMs = expires - 1, scheduleAt = { scheduled += it },
            ) { _, _ -> attempts++; false })
            assertEquals(1, attempts)
            assertEquals(listOf(expires), scheduled)
            assertNotNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
            assertTrue(DeferredLogout.deliver(job, h.credentials, h.settings,
                nowMs = expires, scheduleAt = { error("rescheduled expired logout") },
            ) { _, _ -> error("sent expired logout") })
            assertNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
        }
    }

    @Test fun signingBackInOnTheSameDeviceCancelsTheDeferredExitAndErasesItsCommand() = runBlocking {
        withPendingSignOut { h, account, password, previous, job ->
            val now = h.logoutStart(job) + dayMs
            val scheduled = mutableListOf<Long>()
            assertTrue(DeferredLogout.deliver(job, h.credentials, h.settings,
                nowMs = now, scheduleAt = { scheduled += it },
            ) { _, _ -> false })
            assertEquals(listOf(now + dayMs), scheduled)
            h.restart()
            h.trust()
            assertNotNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
            assertTrue(h.runtime.connect(account.publicId, password, register = false))
            assertEquals(listOf(job), h.cancellationAttempts)
            assertTrue(h.logoutJobs.isEmpty())
            assertNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
            assertTrue(DeferredLogout.deliver(job, h.credentials, h.settings,
                nowMs = scheduled.single(), scheduleAt = { error("rescheduled after login") },
            ) { _, _ -> error("stale worker sent an exit") })
            h.assertNewSession(previous, account, password)
        }
    }

    @Test fun cleanupRequiresTheSameServerAccountAndDeviceAndANewSessionFamily() = runBlocking {
        withPendingSignOut { h, account, password, previous, job ->
            fun id() = UUID.randomUUID().toString()
            val old = requireNotNull(previous.m5Binding)
            val session = id()
            val next = old.copy(bindingCommitId = id(), sessionId = session, sessionFamilyId = session)
            val active = previous.copy(m5Binding = next)
            val other = id()
            for (unrelated in listOf(
                active.copy(activeUserId = app.autplay.domain.UserId(other), portableAccountId = other),
                active.copy(deviceId = app.autplay.domain.DeviceId(other)),
                active.copy(m5Binding = next.copy(serverInstanceId = other)),
                active.copy(m5Binding = next.copy(identityEpoch = old.identityEpoch + 1)),
                active.copy(m5Binding = next.copy(identityThumbprintSha256 = "f".repeat(64))),
                active.copy(m5Binding = next.copy(sessionFamilyId = old.sessionFamilyId, sessionGeneration = 1)),
            )) {
                DeferredLogout.discardSuperseded(h.logoutQueue, h.credentials, unrelated)
                assertTrue(h.cancellationAttempts.isEmpty())
                assertNotNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
            }
            // An unreadable job must not prevent cleanup of any of the matching jobs.
            val unreadable = UUID.randomUUID()
            h.credentials.write(CredentialJournalSlots.deferredLogout(unreadable), byteArrayOf(1))
            h.logoutJobs.add(0, unreadable)
            PortableAccountCrypto.unlock(account, password).use {
                DeferredLogout.sign(it, h.keys, previous).stage(h.credentials, h.logoutQueue::enqueue)
            }
            val duplicate = h.logoutJobs.last()
            DeferredLogout.discardSuperseded(h.logoutQueue, h.credentials, active)
            assertEquals(listOf(unreadable), h.logoutJobs)
            assertEquals(listOf(job, duplicate), h.cancellationAttempts)
            assertNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
            assertNull(h.credentials.read(CredentialJournalSlots.deferredLogout(duplicate)))
        }
    }

    @Test fun resumingAnInterruptedLoginAlsoDiscardsTheOldLogout() = runBlocking {
        withPendingSignOut { h, account, password, previous, job ->
            h.failListing = true
            h.credentials.failNextEnrollmentClear = true
            assertFalse(h.runtime.connect(account.publicId, password, register = false))
            assertNotNull(h.settings.settings.value.m5Binding)
            assertTrue(h.credentials.hasPortableAccountPendingEnrollment())
            assertEquals(listOf(job), h.logoutJobs)
            h.restart()
            h.failListing = false
            assertTrue(h.runtime.resume())
            assertTrue(h.logoutJobs.isEmpty())
            assertNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
            h.assertNewSession(previous, account, password)
        }
    }

    @Test fun failedLoginAndLocalSignInLeaveTheServerExitPending() = runBlocking {
        withPendingSignOut { h, account, password, _, job ->
            val slot = CredentialJournalSlots.deferredLogout(job)
            val original = requireNotNull(h.credentials.read(slot))
            assertFalse(h.runtime.connect(account.publicId, "wrong7!".toCharArray(), register = false))
            assertEquals("ACCOUNT_AUTHENTICATION_FAILED", h.runtime.state.value.error)
            assertTrue(h.settings.settings.value.accountSignedOut)
            assertEquals(listOf(job), h.logoutJobs)
            assertArrayEquals(original, h.credentials.read(slot))
            assertTrue(h.runtime.signInLocal(account.publicId, password))
            assertFalse(h.settings.settings.value.accountSignedOut)
            assertNull(h.settings.settings.value.m5Binding)
            assertTrue(h.cancellationAttempts.isEmpty())
            assertEquals(listOf(job), h.logoutJobs)
            assertArrayEquals(original, h.credentials.read(slot))
        }
    }

    @Test fun queueFailuresDoNotBreakLoginOrSendTheSupersededExit() = runBlocking {
        for (failListing in listOf(true, false)) withPendingSignOut { h, account, password, previous, job ->
            h.failListing = failListing
            h.failCancellation = !failListing
            assertTrue(h.runtime.connect(account.publicId, password, register = false))
            assertEquals(listOf(job), h.logoutJobs)
            val slot = CredentialJournalSlots.deferredLogout(job)
            if (failListing) {
                assertTrue(h.cancellationAttempts.isEmpty())
                assertNotNull(h.credentials.read(slot))
            } else {
                assertEquals(listOf(job), h.cancellationAttempts)
                assertNull(h.credentials.read(slot))
            }
            assertTrue(DeferredLogout.deliver(job, h.credentials, h.settings) { _, _ -> error("sent after login") })
            assertNull(h.credentials.read(slot))
            h.assertNewSession(previous, account, password)
        }
    }

    private suspend fun withPendingSignOut(
        block: suspend (Harness, PortableAccountDocument, CharArray, NonSecretSettings, UUID) -> Unit,
    ) {
        withEnrolledAccount { server, h, account, password ->
            val previous = h.settings.settings.value
            h.rejectReauthentication = true
            h.assertSignOutUnavailable(account, password)
            assertTrue(h.runtime.signOutDeferred(account.publicId, password))
            h.assertSignedOutWithPendingExit(previous, account)
            val job = h.logoutJobs.single()
            h.restart()
            h.rejectReauthentication = false
            h.acceptEnrollment(server, account, loginDeviceId = requireNotNull(previous.deviceId).value)
            h.trust()
            block(h, account, password, previous, job)
        }
    }

    private suspend fun Harness.assertNewSession(previous: NonSecretSettings, account: PortableAccountDocument, password: CharArray) {
        val current = settings.settings.value
        val binding = requireNotNull(current.m5Binding)
        val old = requireNotNull(previous.m5Binding)
        assertNull(runtime.state.value.error)
        assertFalse(current.accountSignedOut)
        assertEquals(previous.activeUserId, current.activeUserId)
        assertEquals(previous.deviceId, current.deviceId)
        assertEquals(old.serverInstanceId, binding.serverInstanceId)
        assertNotEquals(old.sessionFamilyId, binding.sessionFamilyId)
        assertEquals(old.deviceKeyAlias, binding.deviceKeyAlias)
        val profile = requireNotNull(current.activeServerProfileId)
        val envelope = SessionCredentialEnvelopeCodec.decode(requireNotNull(credentials.read(profile)))
        assertEquals(binding.sessionId, envelope.sessionId)
        assertEquals(binding.sessionFamilyId, envelope.sessionFamilyId)
        assertTrue(store.verify(account.publicId, password))
        assertTrue(pairing.state.value.pairing is PairingState.Connected)
    }

    @Test fun offlineStartupCanQueueSignOutWithoutAnotherRemoteRequest() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            h.restart()
            h.capabilitiesFailure = serverTimeout()
            h.pairing.recoverAndRefresh()
            assertEquals(h.origin, h.pairing.state.value.unreachableServerOrigin)
            assertFalse(h.runtime.signOut())
            assertEquals(bound, h.settings.settings.value)
            assertTrue(h.runtime.signOutDeferred(account.publicId, password))
            h.assertSignedOutWithPendingExit(bound, account)
            assertTrue(h.reauthRequests.isEmpty())
            assertTrue(h.lifecycleCalls.isEmpty())
        }
    }

    @Test fun rejectedOrMalformedSignOutRetryRevokesTheOfflineChoice() = runBlocking {
        for (issue in listOf(
            PairingConnectionIssue(PairingConnectionFailure.HTTP, UUID.randomUUID().toString(), 401),
            PairingConnectionIssue(PairingConnectionFailure.RESPONSE, UUID.randomUUID().toString(), 200),
        )) withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            h.lifecycleResult = serverTimeout()
            h.assertSignOutUnavailable(account, password)
            h.lifecycleResult = PairingNetworkResult.Failure(
                if (issue.status == 401) "authentication_required" else "server_unavailable", connectionIssue = issue,
            )
            assertFalse(h.runtime.confirmLifecycle(RuntimeLifecycleAction.LOGOUT_CURRENT, account.publicId, password))
            assertNotEquals("ACCOUNT_SIGN_OUT_SERVER_UNAVAILABLE", h.runtime.state.value.error)
            assertFalse(h.runtime.signOutDeferred(account.publicId, password))
            assertTrue(h.logoutJobs.isEmpty())
            assertEquals(bound, h.settings.settings.value)
            assertEquals(2, h.lifecycleCalls.size)
        }
    }

    @Test fun reauthOutageAfterSessionRotationRequiresANewSignOutAttempt() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            val profile = requireNotNull(bound.activeServerProfileId)
            val binding = requireNotNull(bound.m5Binding)
            val next = binding.copy(sessionId = UUID.randomUUID().toString(), sessionGeneration = binding.sessionGeneration + 1)
            h.reauthFailure = {
                val old = SessionCredentialEnvelopeCodec.decode(requireNotNull(h.credentials.read(profile)))
                h.credentials.write(profile, SessionCredentialEnvelopeCodec.encode(old.copy(
                    generation = old.generation + 1, sessionId = next.sessionId, sessionGeneration = next.sessionGeneration,
                )))
                h.settings.update(bound.copy(m5Binding = next))
                MockResponse().setResponseCode(503)
            }
            assertFalse(h.runtime.confirmLifecycle(RuntimeLifecycleAction.LOGOUT_CURRENT, account.publicId, password))
            assertEquals("ACCOUNT_CONTEXT_CHANGED", h.runtime.state.value.error)
            assertFalse(h.runtime.signOutDeferred(account.publicId, password))
            assertEquals(next, h.settings.settings.value.m5Binding)
            assertTrue(h.logoutJobs.isEmpty())
            assertTrue(h.lifecycleCalls.isEmpty())
            h.reauthFailure = null
            assertTrue(h.runtime.confirmLifecycle(RuntimeLifecycleAction.LOGOUT_CURRENT, account.publicId, password))
            assertTrue(h.settings.settings.value.accountSignedOut)
            assertEquals(2, h.reauthRequests.size)
            assertEquals(1, h.lifecycleCalls.size)
            assertTrue(h.logoutJobs.isEmpty())
        }
    }

    @Test fun interruptedForbiddenReauthResponseDoesNotPermitDeferredSignOut() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            h.reauthFailure = {
                errorResponse("forbidden").setResponseCode(403).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            }
            assertFalse(h.runtime.confirmLifecycle(RuntimeLifecycleAction.LOGOUT_CURRENT, account.publicId, password))
            assertEquals("ACCOUNT_EXIT_UNAVAILABLE", h.runtime.state.value.error)
            assertFalse(h.runtime.signOutDeferred(account.publicId, password))
            assertEquals(bound, h.settings.settings.value)
            assertEquals(1, h.reauthRequests.size)
            assertTrue(h.lifecycleCalls.isEmpty())
            assertTrue(h.logoutJobs.isEmpty())
        }
    }

    @Test fun deferredSignOutRejectsAReplacementSessionAndPendingEnrollment() = runBlocking {
        for (pending in listOf(true, false)) withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            h.rejectReauthentication = true
            h.assertSignOutUnavailable(account, password)
            if (pending) {
                h.credentials.write(CredentialJournalSlots.portableEnrollment, "pending".toByteArray())
            } else {
                val next = requireNotNull(bound.m5Binding).copy(sessionId = UUID.randomUUID().toString())
                h.settings.update(bound.copy(m5Binding = next))
            }
            val current = h.settings.settings.value
            assertFalse(h.runtime.signOutDeferred(account.publicId, password))
            assertTrue(h.logoutJobs.isEmpty())
            assertEquals(current, h.settings.settings.value)
            assertNotNull(h.credentials.read(requireNotNull(bound.activeServerProfileId)))
        }
    }

    @Test fun failedSchedulingKeepsTheSessionUntilSignOutCanBeQueued() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            h.rejectReauthentication = true
            h.assertSignOutUnavailable(account, password)
            h.failScheduling = true
            assertFalse(h.runtime.signOutDeferred(account.publicId, password))
            assertEquals("ACCOUNT_DEFERRED_LOGOUT_UNAVAILABLE", h.runtime.state.value.error)
            assertTrue(h.logoutJobs.isEmpty())
            assertEquals(bound, h.settings.settings.value)
            assertNotNull(h.credentials.read(requireNotNull(bound.activeServerProfileId)))
            assertFalse(h.gate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT))
            h.failScheduling = false
            assertTrue(h.runtime.signOutDeferred(account.publicId, password))
            h.assertSignedOutWithPendingExit(bound, account)
        }
    }

    private suspend fun Harness.assertSignOutUnavailable(account: PortableAccountDocument, password: CharArray) {
        val bound = settings.settings.value
        assertFalse(runtime.confirmLifecycle(RuntimeLifecycleAction.LOGOUT_CURRENT, account.publicId, password))
        assertEquals("ACCOUNT_SIGN_OUT_SERVER_UNAVAILABLE", runtime.state.value.error)
        assertEquals(bound, settings.settings.value)
        assertTrue(logoutJobs.isEmpty())
    }

    private suspend fun Harness.assertSignedOutWithPendingExit(bound: NonSecretSettings, account: PortableAccountDocument) {
        val signedOut = settings.settings.value
        assertTrue(signedOut.accountSignedOut)
        assertEquals(bound.serverBaseUrl, signedOut.serverBaseUrl)
        assertNull(signedOut.activeServerProfileId)
        assertNull(signedOut.activeUserId)
        assertNull(signedOut.m5Binding)
        assertNull(credentials.read(requireNotNull(bound.activeServerProfileId)))
        assertEquals(account.fields, store.read()?.fields)
        assertEquals(PairingState.NotConnected, pairing.state.value.pairing)
        assertNull(pairing.state.value.lastUnknownLifecycle)
        assertNotNull(credentials.read(CredentialJournalSlots.deferredLogout(logoutJobs.single())))
    }

    @Test fun failedOrSupersededServerChecksKeepTheExistingConnection() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.bindLegacy()
            val current = h.pairing.state.value.pairing
            val bound = h.settings.settings.value
            val remote = h.alternateServer()
            h.discover = { error("Malformed or unchanged address must not be queried") }
            assertNull(h.pairing.prepareServerChange(h.origin + "/"))
            assertNull(h.pairing.prepareServerChange("https://invalid.example/path"))
            h.discover = { PairingNetworkResult.Failure("server_unavailable") }
            assertNull(h.pairing.prepareServerChange("offline.example"))
            for (invalid in listOf(
                remote.copy(apiOrigin = h.origin),
                remote.copy(expiresAt = Instant.EPOCH),
                remote.copy(supportedApiMajors = setOf(2)),
            )) {
                h.discover = { PairingNetworkResult.Success(invalid) }
                assertNull(h.pairing.prepareServerChange("alias.example"))
            }
            val release = CompletableDeferred<Unit>()
            h.discover = { address ->
                if (address == "https://slow.example") release.await()
                PairingNetworkResult.Success(remote)
            }
            val delayed = async(start = CoroutineStart.UNDISPATCHED) { h.pairing.prepareServerChange("slow.example") }
            try {
                assertNotNull(h.pairing.prepareServerChange("new.example"))
            } finally { release.complete(Unit) }
            assertNull(delayed.await())
            assertSame(current, h.pairing.state.value.pairing)
            assertEquals(bound, h.settings.settings.value)
            assertFalse(h.gate.isReservedBy(FirstBindCeremonyOwner.M5))
        }
    }

    @Test fun serverChangeChecksDestinationAndPasswordBeforeLoggingOutTheOldSession() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            val profile = requireNotNull(bound.activeServerProfileId)
            val session = requireNotNull(h.credentials.read(profile))
            val connected = h.pairing.state.value.pairing
            val remote = h.alternateServer()
            h.discover = { address ->
                assertEquals("https://new.example", address)
                PairingNetworkResult.Success(remote)
            }
            val stale = requireNotNull(h.pairing.prepareServerChange("new.example"))
            val candidate = requireNotNull(h.pairing.prepareServerChange("  NEW.example:443/  "))
            assertEquals(ServerChangeCandidate(remote.apiOrigin, remote.streamOrigin, remote.labelHint), candidate)
            assertFalse(h.runtime.switchServer(stale, account.publicId, password))
            assertFalse(h.runtime.switchServer(candidate, account.publicId, "wrong7!".toCharArray()))
            assertTrue(h.reauthRequests.isEmpty())
            assertTrue(h.lifecycleCalls.isEmpty())
            assertSame(connected, h.pairing.state.value.pairing)
            assertEquals(bound, h.settings.settings.value)
            assertArrayEquals(session, h.credentials.read(profile))
            session.fill(0)
            assertTrue(h.runtime.switchServer(candidate, account.publicId, password))
            assertTrue(h.logoutJobs.isEmpty())
            assertNull(h.credentials.read(profile))
            assertNull(h.settings.settings.value.m5Binding)
            assertFalse(h.settings.settings.value.accountSignedOut)
            assertEquals(account.fields, h.store.read()?.fields)
            assertEquals(1, h.lifecycleCalls.size)
            assertEquals(1, h.reauthRequests.size)
            val state = h.pairing.state.value
            val snapshot = (state.pairing as PairingState.AwaitingTrust).snapshot
            assertNotEquals(profile, snapshot.serverProfileId)
            assertEquals(remote.apiOrigin, snapshot.apiOrigin)
            assertEquals(remote.streamOrigin, snapshot.streamOrigin)
            assertEquals(remote.identity.serverInstanceId, snapshot.expectedServerInstanceId)
            assertFalse(state.trustConfirmed)
            h.pairing.confirmTrust()
            assertTrue(h.pairing.state.value.trustConfirmed)
        }
    }

    @Test fun unavailableReauthenticationNeedsExplicitConsentAndTheCorrectPassword() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            val candidate = requireNotNull(h.pairing.prepareServerChange("new.example"))
            assertFalse(h.runtime.switchServerWithoutLogout(candidate, account.publicId, password))
            h.rejectReauthentication = true
            assertFalse(h.runtime.switchServer(candidate, account.publicId, password))
            assertEquals("ACCOUNT_PREVIOUS_SERVER_UNAVAILABLE", h.runtime.state.value.error)
            assertEquals(bound, h.settings.settings.value)
            assertTrue(h.pairing.state.value.pairing is PairingState.Connected)
            assertNull(h.pairing.state.value.pendingLifecycle)
            assertFalse(h.runtime.switchServerWithoutLogout(candidate, account.publicId, "wrong7!".toCharArray()))
            assertTrue(h.logoutJobs.isEmpty())
            assertEquals(bound, h.settings.settings.value)

            assertTrue(h.runtime.switchServerWithoutLogout(candidate, account.publicId, password))
            assertEquals(1, h.reauthRequests.size)
            assertTrue(h.lifecycleCalls.isEmpty())
            h.assertAwaitingNewServer(candidate, account, bound)
        }
    }

    @Test fun deferredExitSurvivesRestartAndRetriesOnlyTheSignedOldSession() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            val binding = requireNotNull(bound.m5Binding)
            val candidate = requireNotNull(h.pairing.prepareServerChange("new.example"))
            h.rejectReauthentication = true
            assertFalse(h.runtime.switchServer(candidate, account.publicId, password))
            assertTrue(h.logoutJobs.isEmpty())
            assertTrue(h.runtime.switchServerWithoutLogout(candidate, account.publicId, password))
            val job = h.logoutJobs.single()
            val slot = CredentialJournalSlots.deferredLogout(job)
            assertTrue(slot.isReservedCredentialProfile())
            assertNotNull(h.credentials.read(slot))
            h.restart()
            val newSession = UUID.randomUUID().toString()
            val next = bound.copy(deviceId = app.autplay.domain.DeviceId(UUID.randomUUID().toString()), m5Binding = binding.copy(
                bindingCommitId = UUID.randomUUID().toString(), sessionId = newSession, sessionFamilyId = newSession,
            ))
            h.settings.update(next)
            var first: JsonObject? = null
            assertFalse(DeferredLogout.deliver(job, h.credentials, h.settings) { origin, body ->
                assertEquals(h.origin, origin)
                assertEquals(setOf("request", "proof", "device_signature_b64url"), body.keys)
                val request = body.getValue("request").jsonObject
                assertEquals(setOf("contract_version", "schema_version", "action", "operation_id", "server_instance_id",
                    "identity_epoch", "identity_thumbprint_sha256", "account_id", "device_id", "session_id", "family_id"), request.keys)
                assertEquals("LOGOUT_DEFERRED", request.string("action"))
                assertEquals(job.toString(), request.string("operation_id"))
                assertEquals(account.accountId, request.string("account_id"))
                assertEquals(binding.sessionId, request.string("session_id"))
                assertEquals(binding.sessionFamilyId, request.string("family_id"))
                assertEquals(bound.deviceId?.value, request.string("device_id"))
                assertEquals(binding.serverInstanceId, request.string("server_instance_id"))
                assertEquals(binding.identityEpoch, request.number("identity_epoch"))
                assertEquals(binding.identityThumbprintSha256, request.string("identity_thumbprint_sha256"))
                val canonical = canonicalAccountRequest(request)
                val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(account.publicKeySpki))
                assertTrue(Signature.getInstance("SHA256withECDSA").run {
                    initVerify(publicKey)
                    update("autplay:portable-account:deferred-logout:v1\n".toByteArray())
                    update(canonical)
                    verify(Base64.getDecoder().decode(body.string("proof")))
                })
                assertTrue(Signature.getInstance("SHA256withECDSAinP1363Format").run {
                    initVerify(h.keys.pair.public)
                    update("AutPlay deferred logout v1\n".toByteArray())
                    update(MessageDigest.getInstance("SHA-256").digest(canonical))
                    verify(Base64.getUrlDecoder().decode(body.string("device_signature_b64url")))
                })
                first = body
                false
            })
            assertNotNull(h.credentials.read(slot))
            assertTrue(DeferredLogout.deliver(job, h.credentials, h.settings) { origin, body ->
                assertEquals(h.origin, origin)
                assertEquals(first, body)
                true
            })
            assertNull(h.credentials.read(slot))
            assertTrue(DeferredLogout.deliver(job, h.credentials, h.settings) { _, _ -> error("already delivered") })
            assertEquals(next, h.settings.settings.value)
        }
    }

    @Test fun interruptedSwitchCannotLogOutAnActiveBinding() = runBlocking {
        withConnectedAccount { h, account, password ->
            val original = h.settings.settings.value
            val command = PortableAccountCrypto.unlock(account, password).use { DeferredLogout.sign(it, h.keys, original) }
            command.stage(h.credentials) { h.logoutJobs += it }
            val job = h.logoutJobs.single()
            assertTrue(DeferredLogout.deliver(job, h.credentials, h.settings) { _, _ -> error("old binding still active") })
            assertNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
            assertEquals(original, h.settings.settings.value)
        }
    }

    @Test fun interruptedSwitchAfterCredentialRemovalStillDeliversTheExit() = runBlocking {
        withConnectedAccount { h, account, password ->
            val original = h.settings.settings.value
            val command = PortableAccountCrypto.unlock(account, password).use { DeferredLogout.sign(it, h.keys, original) }
            command.stage(h.credentials) { h.logoutJobs += it }
            val job = h.logoutJobs.single()
            h.credentials.clear(requireNotNull(original.activeServerProfileId))
            var delivered = false
            assertTrue(DeferredLogout.deliver(job, h.credentials, h.settings) { origin, _ ->
                assertEquals(h.origin, origin)
                delivered = true
                true
            })
            assertTrue(delivered)
            assertNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
            assertEquals(original, h.settings.settings.value)
        }
    }

    @Test fun failedSchedulingDoesNotDetachTheCurrentAccount() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            h.rejectReauthentication = true
            val candidate = requireNotNull(h.pairing.prepareServerChange("new.example"))
            assertFalse(h.runtime.switchServer(candidate, account.publicId, password))
            h.failScheduling = true
            assertFalse(h.runtime.switchServerWithoutLogout(candidate, account.publicId, password))
            assertEquals("ACCOUNT_DEFERRED_LOGOUT_UNAVAILABLE", h.runtime.state.value.error)
            assertEquals(bound, h.settings.settings.value)
            assertNotNull(h.credentials.read(requireNotNull(bound.activeServerProfileId)))
            assertTrue(h.logoutJobs.isEmpty())
            h.failScheduling = false
            assertTrue(h.runtime.switchServerWithoutLogout(candidate, account.publicId, password))
            assertEquals(1, h.logoutJobs.size)
        }
    }

    @Test fun explicitChangeAfterLogoutTimeoutDoesNotRetryTheRemoteCommand() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            val candidate = requireNotNull(h.pairing.prepareServerChange("new.example"))
            h.lifecycleResult = serverTimeout()
            assertFalse(h.runtime.switchServer(candidate, account.publicId, password))
            assertEquals("ACCOUNT_PREVIOUS_SERVER_UNAVAILABLE", h.runtime.state.value.error)
            assertEquals(bound, h.settings.settings.value)
            assertTrue(h.runtime.switchServerWithoutLogout(candidate, account.publicId, password))
            assertEquals(1, h.reauthRequests.size)
            assertEquals(1, h.lifecycleCalls.size)
            h.assertAwaitingNewServer(candidate, account, bound)
        }
    }

    @Test fun retryThatReachesTheServerRevokesThePreviousOfflineChoice() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            val candidate = requireNotNull(h.pairing.prepareServerChange("new.example"))
            h.lifecycleResult = serverTimeout()
            assertFalse(h.runtime.switchServer(candidate, account.publicId, password))
            assertEquals("ACCOUNT_PREVIOUS_SERVER_UNAVAILABLE", h.runtime.state.value.error)
            h.lifecycleResult = PairingNetworkResult.Failure("authentication_required", connectionIssue =
                PairingConnectionIssue(PairingConnectionFailure.HTTP, java.util.UUID.randomUUID().toString(), 401))
            assertFalse(h.runtime.switchServer(candidate, account.publicId, password))
            assertEquals("ACCOUNT_SERVER_LOGOUT_UNCONFIRMED", h.runtime.state.value.error)
            assertFalse(h.runtime.switchServerWithoutLogout(candidate, account.publicId, password))
            assertEquals(bound, h.settings.settings.value)
            assertEquals(2, h.lifecycleCalls.size)
            assertEquals(h.lifecycleCalls.first().operationId, h.lifecycleCalls.last().operationId)
        }
    }

    @Test fun authorizationAndResponseErrorsDoNotPermitSkippingLogout() = runBlocking {
        for (issue in listOf(
            PairingConnectionIssue(PairingConnectionFailure.HTTP, java.util.UUID.randomUUID().toString(), 401),
            PairingConnectionIssue(PairingConnectionFailure.RESPONSE, java.util.UUID.randomUUID().toString(), 200),
        )) withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            val candidate = requireNotNull(h.pairing.prepareServerChange("new.example"))
            h.lifecycleResult = PairingNetworkResult.Failure(
                if (issue.status == 401) "authentication_required" else "server_unavailable", connectionIssue = issue,
            )
            assertFalse(h.runtime.switchServer(candidate, account.publicId, password))
            assertEquals("ACCOUNT_SERVER_LOGOUT_UNCONFIRMED", h.runtime.state.value.error)
            assertFalse(h.runtime.switchServerWithoutLogout(candidate, account.publicId, password))
            assertEquals(bound, h.settings.settings.value)
            assertEquals(1, h.lifecycleCalls.size)
            assertEquals(1, h.reauthRequests.size)
        }
    }

    @Test fun offlinePermissionDoesNotCarryOverToAnotherDestinationOrBinding() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            val candidate = requireNotNull(h.pairing.prepareServerChange("new.example"))
            h.rejectReauthentication = true
            assertFalse(h.runtime.switchServer(candidate, account.publicId, password))
            h.discover = { PairingNetworkResult.Success(h.alternateServer().copy(apiOrigin = it)) }
            val other = requireNotNull(h.pairing.prepareServerChange("other.example"))
            assertFalse(h.runtime.switchServerWithoutLogout(candidate, account.publicId, password))
            assertFalse(h.runtime.switchServerWithoutLogout(other, account.publicId, password))
            assertEquals(bound, h.settings.settings.value)
            assertFalse(h.runtime.switchServer(other, account.publicId, password))
            assertEquals("ACCOUNT_PREVIOUS_SERVER_UNAVAILABLE", h.runtime.state.value.error)
            val replacement = requireNotNull(bound.m5Binding).copy(bindingCommitId = java.util.UUID.randomUUID().toString())
            h.settings.update(bound.copy(m5Binding = replacement))
            assertFalse(h.runtime.switchServerWithoutLogout(other, account.publicId, password))
            assertEquals(replacement, h.settings.settings.value.m5Binding)
            assertEquals(2, h.reauthRequests.size)
            assertTrue(h.lifecycleCalls.isEmpty())
        }
    }

    @Test fun coldStartWithUnreachableBoundServerAllowsAnExplicitChange() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            h.restart()
            h.capabilitiesFailure = serverTimeout()
            h.pairing.recoverAndRefresh()
            assertEquals(PairingFailure.SERVER_UNAVAILABLE, (h.pairing.state.value.pairing as PairingState.Blocked).code)
            assertEquals(h.origin, h.pairing.state.value.unreachableServerOrigin)
            assertEquals(bound.m5Binding, h.settings.settings.value.m5Binding)
            val candidate = requireNotNull(h.pairing.prepareServerChange("new.example"))
            assertTrue(h.runtime.switchServerWithoutLogout(candidate, account.publicId, password))
            assertTrue(h.reauthRequests.isEmpty())
            assertTrue(h.lifecycleCalls.isEmpty())
            h.assertAwaitingNewServer(candidate, account, bound)
        }
    }

    @Test fun restoredConnectionInvalidatesTheOfflineChoice() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value.m5Binding
            h.restart()
            h.capabilitiesFailure = serverTimeout()
            h.pairing.recoverAndRefresh()
            val candidate = requireNotNull(h.pairing.prepareServerChange("new.example"))
            h.capabilitiesFailure = null
            h.pairing.recoverAndRefresh()
            assertTrue(h.pairing.state.value.pairing is PairingState.Connected)
            assertNull(h.pairing.state.value.unreachableServerOrigin)
            assertFalse(h.runtime.switchServerWithoutLogout(candidate, account.publicId, password))
            assertFalse(h.runtime.signOutDeferred(account.publicId, password))
            assertTrue(h.logoutJobs.isEmpty())
            assertEquals(bound, h.settings.settings.value.m5Binding)
            assertTrue(h.lifecycleCalls.isEmpty())
        }
    }

    private fun serverTimeout() = PairingNetworkResult.Failure("server_unavailable",
        connectionIssue = PairingConnectionIssue(PairingConnectionFailure.TIMEOUT, java.util.UUID.randomUUID().toString()))

    private suspend fun Harness.assertAwaitingNewServer(
        candidate: ServerChangeCandidate, account: PortableAccountDocument, previous: NonSecretSettings,
    ) {
        val state = pairing.state.value
        assertEquals(candidate.apiOrigin, (state.pairing as PairingState.AwaitingTrust).snapshot.apiOrigin)
        assertFalse(state.trustConfirmed)
        assertNull(state.unreachableServerOrigin)
        assertNull(state.lastUnknownLifecycle)
        assertNotNull(credentials.read(CredentialJournalSlots.deferredLogout(logoutJobs.single())))
        assertNull(credentials.read(requireNotNull(previous.activeServerProfileId)))
        assertNull(settings.settings.value.m5Binding)
        assertFalse(settings.settings.value.accountSignedOut)
        assertEquals(account.fields, store.read()?.fields)
    }

    @Test fun unconfirmedServerChangeKeepsTheOldBindingAndRetriesTheSameLogoutOperation() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            val profile = requireNotNull(bound.activeServerProfileId)
            val session = requireNotNull(h.credentials.read(profile))
            val candidate = requireNotNull(h.pairing.prepareServerChange("new.example"))
            h.lifecycleResult = PairingNetworkResult.Failure("server_unavailable")
            assertFalse(h.runtime.switchServer(candidate, account.publicId, password))
            assertEquals("ACCOUNT_SERVER_LOGOUT_UNCONFIRMED", h.runtime.state.value.error)
            assertEquals(bound, h.settings.settings.value)
            assertArrayEquals(session, h.credentials.read(profile))
            session.fill(0)
            assertTrue(h.pairing.state.value.pairing is PairingState.Connected)
            assertNull(h.pairing.state.value.pendingLifecycle)
            val operation = h.lifecycleCalls.single().operationId

            h.lifecycleResult = PairingNetworkResult.Success(Unit)
            assertFalse(h.runtime.switchServer(candidate, account.publicId, "wrong7!".toCharArray()))
            assertEquals(1, h.lifecycleCalls.size)
            assertTrue(h.runtime.switchServer(candidate, account.publicId, password))
            assertEquals(listOf(operation, operation), h.lifecycleCalls.map { it.operationId })
            assertEquals(h.lifecycleCalls.first(), h.lifecycleCalls.last())
            assertEquals(1, h.reauthRequests.size)
            assertNull(h.pairing.state.value.lastUnknownLifecycle)
            assertTrue(h.pairing.state.value.pairing is PairingState.AwaitingTrust)
            assertNull(h.credentials.read(profile))
            assertFalse(h.settings.settings.value.accountSignedOut)
        }
    }

    @Test fun lateServerChangeLogoutCannotDisconnectANewerBinding() = runBlocking {
        withConnectedAccount { h, account, password ->
            val bound = h.settings.settings.value
            val profile = requireNotNull(bound.activeServerProfileId)
            val candidate = requireNotNull(h.pairing.prepareServerChange("new.example"))
            val replacement = requireNotNull(bound.m5Binding).copy(bindingCommitId = java.util.UUID.randomUUID().toString())
            h.beforeLifecycleResponse = { h.settings.update(bound.copy(m5Binding = replacement)) }
            assertFalse(h.runtime.switchServer(candidate, account.publicId, password))
            assertEquals(1, h.lifecycleCalls.size)
            assertEquals(replacement, h.settings.settings.value.m5Binding)
            assertNotNull(h.credentials.read(profile))
            assertFalse(h.settings.settings.value.accountSignedOut)
            assertFalse(h.pairing.state.value.pairing is PairingState.AwaitingTrust)
            assertNull(h.pairing.state.value.pendingLifecycle)
        }
    }

    @Test fun removingTheSettingsFormDuringServerChangeStillPublishesTheTrustReview() = runBlocking {
        withConnectedAccount { h, account, password ->
            val candidate = requireNotNull(h.pairing.prepareServerChange("new.example"))
            val form = launch(start = CoroutineStart.LAZY) { h.runtime.switchServer(candidate, account.publicId, password) }
            h.settings.afterBindingCleared = {
                form.cancel()
                yield()
            }
            form.start()
            form.join()
            assertTrue(form.isCancelled)
            assertEquals(1, h.lifecycleCalls.size)
            assertEquals(account.fields, h.store.read()?.fields)
            assertFalse(h.settings.settings.value.accountSignedOut)
            assertNull(h.settings.settings.value.activeServerProfileId)
            assertTrue(h.pairing.state.value.pairing is PairingState.AwaitingTrust)
            assertFalse(h.pairing.state.value.trustConfirmed)
            assertTrue(h.gate.isReservedBy(FirstBindCeremonyOwner.M5))
        }
    }

    private suspend fun withEnrolledAccount(block: suspend (MockWebServer, Harness, PortableAccountDocument, CharArray) -> Unit) {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                assertTrue(h.runtime.create("fixture_user", password))
                val account = requireNotNull(h.store.read())
                h.acceptEnrollment(server, account)
                h.trust()
                assertTrue(h.runtime.connect(account.publicId, password, register = true))
                block(server, h, account, password)
            } finally { password.fill('\u0000') }
        }
    }

    private suspend fun withConnectedAccount(block: suspend (Harness, PortableAccountDocument, CharArray) -> Unit) {
        withEnrolledAccount { server, h, account, password ->
            val requests = server.requestCount
            val oldProfile = requireNotNull(h.settings.settings.value.activeServerProfileId)
            h.discover = { PairingNetworkResult.Success(h.alternateServer()) }
            h.lifecycleResult = PairingNetworkResult.Success(Unit)
            block(h, account, password)
            // Only the original server receives the authenticated challenge. No destination login yet.
            assertEquals(requests + h.reauthRequests.size, server.requestCount)
            assertTrue(h.reauthRequests.all { it.string("action") == "LOGOUT_CURRENT" })
            if (!h.rejectReauthentication) {
                assertEquals(h.lifecycleCalls.map { it.operationId }.toSet(),
                    h.reauthRequests.map { it.string("operation_id") }.toSet() - h.failedReauthIds)
            }
            assertTrue(h.lifecycleProfiles.all { it == oldProfile })
            h.lifecycleCalls.forEach {
                assertEquals(LifecycleAction.LOGOUT_CURRENT, it.action)
                assertNull(it.targetDeviceId)
                assertNotNull(it.portableAuthorization)
            }
        }
    }

    @Test fun legacyLogoutCannotBypassPortableRootMarkerOrPendingEnrollment() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (guard in listOf("root", "marker", "pending", "admission", "firstBind")) {
                val h = Harness(server)
                h.bindLegacy()
                val bound = h.settings.settings.value
                when (guard) {
                    "marker" -> h.settings.update(bound.copy(portableAccountId = bound.activeUserId!!.value))
                    "pending" -> h.credentials.write(CredentialJournalSlots.portableEnrollment, "pending".toByteArray())
                    "admission" -> h.settings.update(bound.copy(m5AdmissionCheckpoint = "pending"))
                    "firstBind" -> assertTrue(h.gate.reserve(FirstBindCeremonyOwner.SELF_DEVICE_PAIRING))
                    else -> PortableAccountCrypto.create("fixture_owner", "fixture7!".toCharArray()).use { created ->
                        h.credentials.write(CredentialJournalSlots.portableAccount,
                            app.autplay.data.security.SessionCredentialEnvelopeCodec.encode(
                                app.autplay.data.security.SessionCredentialEnvelope("portable-account", null, 0,
                                    portableAccountDocument = created.document.encode().toString(Charsets.UTF_8))))
                    }
                }
                h.lifecycleResult = PairingNetworkResult.Success(Unit)
                assertFalse(guard, h.runtime.confirmLifecycle(RuntimeLifecycleAction.LOGOUT_CURRENT, "", charArrayOf()))
                assertFalse(h.settings.settings.value.accountSignedOut)
                assertEquals(bound.m5Binding, h.settings.settings.value.m5Binding)
                assertTrue(h.lifecycleCalls.isEmpty())
            }
        }
    }

    @Test fun signOutOnDeviceRetainsIdentityAndSurvivesRestart() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture7!".toCharArray()
            try {
                assertTrue(h.runtime.create("local_owner", password))
                val before = requireNotNull(h.store.read())
                assertFalse(h.settings.settings.value.accountSignedOut)
                assertTrue(h.runtime.signOut())
                assertTrue(h.settings.settings.value.accountSignedOut)
                assertTrue(h.logoutJobs.isEmpty())
                h.restart()
                assertEquals(before.fields, h.store.read()?.fields)
                assertFalse(h.runtime.signInLocal("other_owner", password))
                assertTrue(h.settings.settings.value.accountSignedOut)
                assertTrue(h.runtime.signInLocal("local_owner", password))
                assertFalse(h.settings.settings.value.accountSignedOut)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun currentDeviceCanSignOutWhileTheServerIsOffline() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.bindLegacy()
            val bound = h.settings.settings.value
            assertTrue(h.runtime.signOut())
            val signedOut = h.settings.settings.value
            assertTrue(signedOut.accountSignedOut)
            assertEquals(bound.serverBaseUrl, signedOut.serverBaseUrl)
            assertEquals(null, signedOut.activeUserId)
            assertEquals(null, signedOut.m5Binding)
            assertEquals(null, h.credentials.read(requireNotNull(bound.activeServerProfileId)))
            assertTrue(h.lifecycleCalls.isEmpty())
            assertTrue(h.logoutJobs.isEmpty())
        }
    }

    @Test fun uncertainEnrollmentReplaysExactlyAndAuthoritativeExpiryReleasesFirstBind(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "portable runtime fixture phrase!".toCharArray()
            try {
                assertTrue(h.runtime.create("fixture_user", password))
                val document = requireNotNull(h.store.read())
                val requests = mutableListOf<String>()
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        "/portable-accounts/login-challenge" -> errorResponse("account_authentication_failed")
                        "/portable-accounts/register-challenge" -> json(h.challenge(document, "REGISTER"))
                        "/portable-accounts/complete" -> {
                            requests += request.body.readUtf8()
                            errorResponse(if (requests.size == 1) "account_server_unavailable" else "account_challenge_expired")
                        }
                        else -> error("unexpected fixture request")
                    }
                }
                h.trust()
                assertFalse(h.runtime.connect("fixture_user", password, register = true))
                val exact = requireNotNull(h.credentials.read(CredentialJournalSlots.portableEnrollment))
                assertTrue(h.runtime.state.value.pendingEnrollment)
                h.restart()
                assertFalse(h.runtime.resume())
                assertEquals(2, requests.size)
                assertEquals(requests[0], requests[1])
                assertNull(h.credentials.read(CredentialJournalSlots.portableEnrollment))
                assertFalse(h.gate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT))
                assertEquals(document.accountId, h.store.read()?.accountId)
                h.trust()
                assertTrue(h.pairing.state.value.pairing is PairingState.AwaitingTrust)
                exact.fill(0)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun offlineCodeResetAndPriorServerPropagationKeepUuidAndReplayTheRotationAfterCrash(): Unit = runBlocking {
        MockWebServer().use { first -> MockWebServer().use { second ->
            first.start(); second.start()
            val h = Harness(first)
            val firstPassword = "offline original fixture phrase!".toCharArray()
            val localPassword = "offline recovered fixture phrase!".toCharArray()
            val currentPassword = "online recovered fixture phrase!".toCharArray()
            try {
                assertTrue(h.runtime.create("fixture_user", firstPassword))
                val original = requireNotNull(h.store.read())
                val code = requireNotNull(h.store.recoveryCodeExport())
                try { assertTrue(h.runtime.recover("fixture_user", code, null, localPassword)) } finally { code.fill('\u0000') }
                val beforeServer = requireNotNull(h.store.read())
                assertEquals(original.accountId, beforeServer.accountId)
                assertNotEquals(original.keyThumbprint, beforeServer.keyThumbprint)
                assertTrue(h.store.canRotateOffline())
                var firstRoot: PortableAccountDocument? = null
                val firstRotations = mutableListOf<String>()
                first.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        "/portable-accounts/login-challenge" -> firstRoot?.let { json(h.challenge(it, "LOGIN")) }
                            ?: errorResponse("account_authentication_failed")
                        "/portable-accounts/register-challenge" -> json(h.challenge(beforeServer, "REGISTER"))
                        "/portable-accounts/rotation-challenge" -> json(h.challenge(requireNotNull(firstRoot), "ROTATE"))
                        "/portable-accounts/complete" -> {
                            val raw = request.body.readUtf8()
                            val body = Json.parseToJsonElement(raw).jsonObject["request"]!!.jsonObject
                            if (body["challenge"]!!.jsonObject.string("purpose") == "ROTATE") {
                                firstRotations += raw
                                firstRoot = PortableAccountDocument.parse(canonicalAccountRequest(body["replacement_account"]!!.jsonObject))
                                if (firstRotations.size == 1) h.credentials.failNextRootWrite = true
                                json(buildJsonObject { put("account_id", original.accountId); put("rotated", true)
                                    put("revision", 2); put("account", requireNotNull(firstRoot).fields) })
                            } else {
                                firstRoot = beforeServer
                                errorResponse("account_receipt_expired")
                            }
                        }
                        else -> error("unexpected fixture request")
                    }
                }
                h.trust()
                assertFalse(h.runtime.connect("fixture_user", localPassword, register = true))
                assertEquals(beforeServer.keyThumbprint, firstRoot?.keyThumbprint)
                assertFalse(h.store.canRotateOffline())
                assertFalse(h.runtime.state.value.pendingEnrollment)
                h.trust()
                val nextCode = requireNotNull(h.store.recoveryCodeExport())
                try { assertFalse(h.runtime.recover("fixture_user", nextCode, null, currentPassword)) }
                finally { nextCode.fill('\u0000') }
                assertTrue(h.runtime.state.value.pendingEnrollment)
                h.restart()
                h.runtime.refresh()
                assertTrue(h.runtime.resumeRotation(requireNotNull(h.runtime.state.value.pendingRotation)))
                assertEquals(firstRotations[0], firstRotations[1])
                val current = requireNotNull(h.store.read())
                assertEquals(original.accountId, current.accountId)
                assertNotEquals(beforeServer.keyThumbprint, current.keyThumbprint)
                val other = Harness(second, h.credentials, h.settings)
                var otherRoot = beforeServer
                var propagationCount = 0
                second.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        "/portable-accounts/login-challenge" -> json(other.challenge(otherRoot, "LOGIN"))
                        "/portable-accounts/rotation-challenge" -> json(other.challenge(otherRoot, "ROTATE"))
                        "/portable-accounts/complete" -> {
                            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject["request"]!!.jsonObject
                            if (body["challenge"]!!.jsonObject.string("purpose") == "ROTATE") {
                                assertEquals(beforeServer.fields, body["account"])
                                assertEquals(current.fields, body["replacement_account"])
                                propagationCount++; otherRoot = current
                                json(buildJsonObject { put("account_id", current.accountId); put("rotated", true)
                                    put("revision", 2); put("account", current.fields) })
                            } else errorResponse("account_challenge_expired")
                        }
                        else -> error("unexpected fixture request")
                    }
                }
                other.trust()
                assertFalse(other.runtime.connect("fixture_user", currentPassword, register = true))
                assertEquals(1, propagationCount)
                assertEquals(current.keyThumbprint, otherRoot.keyThumbprint)
                assertEquals(current.keyThumbprint, other.store.read()?.keyThumbprint)
                assertFalse(other.runtime.state.value.pendingEnrollment)
                PortableAccountCrypto.unlock(requireNotNull(other.store.read()), currentPassword).close()
            } finally { firstPassword.fill('\u0000'); localPassword.fill('\u0000'); currentPassword.fill('\u0000') }
        } }
    }

    @Test fun newPhoneFileRecoveryResumesCommittedServerRotationAfterLocalRootWriteFailure(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val oldPassword = "old recovery fixture phrase!".toCharArray()
            val newPassword = "new recovery fixture phrase!".toCharArray()
            val created = try { PortableAccountCrypto.create("fixture_user", oldPassword) }
                finally { oldPassword.fill('\u0000') }
            created.use { old ->
                val recovery = PortableRecoveryFile.encode(old.document, old.recoveryCode)
                try {
                    val requests = mutableListOf<String>()
                    server.dispatcher = object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/portable-accounts/rotation-challenge" -> json(h.challenge(old.document, "ROTATE"))
                            "/portable-accounts/complete" -> {
                                val body = request.body.readUtf8()
                                requests += body
                                val replacement = Json.parseToJsonElement(body).jsonObject["request"]!!.jsonObject["replacement_account"]!!
                                json(buildJsonObject {
                                    put("account_id", old.document.accountId)
                                    put("rotated", true); put("revision", 2); put("account", replacement)
                                })
                            }
                            else -> error("unexpected fixture request")
                        }
                    }
                    h.trust()
                    h.credentials.failNextRootWrite = true
                    assertFalse(h.runtime.recover("fixture_user", charArrayOf(), recovery, newPassword))
                    assertNull(h.store.read())
                    assertTrue(h.runtime.state.value.pendingEnrollment)
                    val exact = h.credentials.read(CredentialJournalSlots.portableEnrollment)
                    h.restart()
                    val target = requireNotNull(h.runtime.inspectPending().pendingRotation)
                    assertNull(h.runtime.state.value.pendingConnection)
                    assertFalse(h.runtime.resume())
                    assertFalse(h.runtime.resumeRotation(target.copy(publicId = "different")))
                    assertFalse(h.runtime.resumeRotation(target.copy(apiOrigin = "https://different.example")))
                    assertFalse(h.runtime.resumeRotation(target.copy(operationId = "0".repeat(64))))
                    assertFalse(h.runtime.recover("fixture_user", charArrayOf(), recovery, newPassword))
                    assertEquals(1, requests.size)
                    val entered = CompletableDeferred<Unit>()
                    val proceed = CompletableDeferred<Unit>()
                    val discovery = h.discover
                    h.discover = { address -> entered.complete(Unit); proceed.await(); discovery(address) }
                    val retry = async { h.runtime.resumeRotation(target) }
                    try {
                        withTimeout(5_000) { entered.await() }
                        assertFalse(h.runtime.resumeRotation(target))
                    } finally { proceed.complete(Unit) }
                    assertTrue(retry.await())
                    assertFalse(h.runtime.resumeRotation(target))
                    assertEquals(2, requests.size)
                    assertEquals(requests[0], requests[1])
                    val root = requireNotNull(h.store.read())
                    assertEquals(old.document.accountId, root.accountId)
                    assertNotEquals(old.document.keyThumbprint, root.keyThumbprint)
                    PortableAccountCrypto.unlock(root, newPassword).close()
                    assertNotNull(h.store.recoveryExport())
                    assertNull(h.credentials.read(CredentialJournalSlots.portableEnrollment))
                    assertFalse(h.gate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT))
                    assertNull(h.settings.settings.value.activeServerProfileId)
                    assertTrue(h.settings.settings.value.accountSignedOut)
                    assertFalse(hasCompletedOnboarding(h.settings.settings.value))
                    exact?.fill(0)
                } finally { recovery.fill(0); newPassword.fill('\u0000') }
            }
        }
    }

    @Test fun migratedPhoneWithNoIdNeedsTrustedDocumentForCodeAndExplicitLoginAfterReset() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            h.settings.update(NonSecretSettings(onboardingRevision = ONBOARDING_REVISION))
            val oldPassword = "fixture-old!".toCharArray()
            val password = "fixture-new!".toCharArray()
            try {
                PortableAccountCrypto.create("fixture_user", oldPassword).use { account ->
                    val id = account.document.publicId
                    val code = Base64.getUrlEncoder().withoutPadding().encodeToString(account.recoveryCode).toCharArray()
                    val wrong = "A".repeat(43).toCharArray()
                    try {
                        assertFalse(h.runtime.recover(id, code, null, password, RestoreDestination.Local))
                        assertEquals("ACCOUNT_RECOVERY_DOCUMENT_REQUIRED", h.runtime.state.value.error)
                        val serverReview = requireNotNull(h.runtime.reviewRestoreServer(h.origin))
                        val destination = RestoreDestination.Server(serverReview)
                        assertFalse(h.pairing.state.value.trustConfirmed)
                        assertFalse(h.runtime.recover(id, code, null, password, destination))
                        assertEquals(0, server.requestCount)
                        assertTrue(h.runtime.confirmRestoreServer(serverReview))
                        val complete = h.acceptRotation(server, account.document)
                        assertFalse(h.runtime.recover(id, wrong, null, password, destination))
                        assertEquals("ACCOUNT_RECOVERY_CODE_INVALID", h.runtime.state.value.error)
                        assertNull(h.store.read())
                        assertTrue(complete.isEmpty())
                        assertTrue(h.runtime.recover(id, code, null, password, destination))
                        assertEquals(1, complete.size)
                        assertFalse(complete.single().contains("recovery_code"))
                        assertTrue(h.settings.settings.value.accountSignedOut)
                        assertFalse(hasCompletedOnboarding(h.settings.settings.value))
                        assertNull(h.settings.settings.value.m5Binding)
                        assertNull(h.settings.settings.value.activeUserId)
                        assertEquals(account.document.accountId, h.store.read()?.accountId)
                        assertTrue(h.runtime.state.value.recoveryUnsaved)
                        h.restart()
                        h.runtime.refresh()
                        assertFalse(hasCompletedOnboarding(h.settings.settings.value))
                        assertFalse(h.runtime.signInLocal(id, oldPassword))
                        assertTrue(h.settings.settings.value.accountSignedOut)
                        assertTrue(h.runtime.signInLocal(id, password))
                        assertTrue(hasCompletedOnboarding(h.settings.settings.value))
                        assertNull(h.settings.settings.value.m5Binding)
                    } finally { code.fill('\u0000'); wrong.fill('\u0000') }
                }
            } finally { oldPassword.fill('\u0000'); password.fill('\u0000') }
        }
    }

    @Test fun explicitServerDoesNotFallBackToLocalOrAcceptAnOldTrustConfirmation() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture-owner!".toCharArray()
            try {
                assertTrue(h.runtime.create("owner", password))
                val original = requireNotNull(h.store.read())
                val file = requireNotNull(h.store.recoveryExport())
                try {
                    val first = requireNotNull(h.runtime.reviewRestoreServer(h.origin))
                    val second = requireNotNull(h.runtime.reviewRestoreServer(h.origin))
                    assertFalse(h.runtime.confirmRestoreServer(first))
                    assertTrue(h.runtime.confirmRestoreServer(second))
                    assertFalse(h.runtime.recover("owner", charArrayOf(), file, password, RestoreDestination.Server(first)))
                    assertEquals(0, server.requestCount)
                    server.enqueue(errorResponse("account_server_unavailable").setResponseCode(503))
                    assertFalse(h.runtime.recover("owner", charArrayOf(), file, password, RestoreDestination.Server(second)))
                    assertEquals(1, server.requestCount)
                    assertEquals(original.fields, h.store.read()?.fields)
                    assertFalse(h.settings.settings.value.accountSignedOut)
                    assertTrue(h.store.canRotateOffline())
                    assertFalse(h.credentials.hasPortableAccountPendingEnrollment())
                } finally { file.fill(0) }
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun activeOwnerCannotBeReplacedAndInterruptedDetachReplaysWithoutAnotherSession() = runBlocking {
        withEnrolledAccount { server, h, owner, password ->
            val saved = h.settings.settings.value
            val file = requireNotNull(h.store.recoveryExport())
            val nextPassword = "fixture-new!".toCharArray()
            try {
                val complete = h.acceptRotation(server, owner)
                val before = server.requestCount
                PortableAccountCrypto.create(owner.publicId, password).use { alien ->
                    val wrongFile = PortableRecoveryFile.encode(alien.document, alien.recoveryCode)
                    try {
                        assertFalse(h.runtime.recover(owner.publicId, charArrayOf(), wrongFile, nextPassword))
                        assertEquals("ACCOUNT_IDENTITY_CONFLICT", h.runtime.state.value.error)
                    } finally { wrongFile.fill(0) }
                }
                assertEquals(before, server.requestCount)
                assertEquals(saved.m5Binding, h.settings.settings.value.m5Binding)
                h.credentials.failNextEnrollmentClear = true
                assertFalse(h.runtime.recover(owner.publicId, charArrayOf(), file, nextPassword))
                val rotated = requireNotNull(h.store.read())
                assertNotEquals(owner.keyThumbprint, rotated.keyThumbprint)
                assertTrue(h.settings.settings.value.accountSignedOut)
                assertNull(h.settings.settings.value.m5Binding)
                assertNull(h.credentials.read(requireNotNull(saved.activeServerProfileId)))
                assertFalse(h.runtime.signInLocal(owner.publicId, nextPassword))
                h.restart()
                val pending = requireNotNull(h.runtime.inspectPending().pendingRotation)
                assertTrue(h.runtime.resumeRotation(pending))
                assertEquals(2, complete.size)
                assertEquals(complete.first(), complete.last())
                assertEquals(rotated.fields, h.store.read()?.fields)
                assertTrue(h.settings.settings.value.accountSignedOut)
                assertNull(h.settings.settings.value.m5Binding)
                assertFalse(h.store.canRotateOffline())
                assertTrue(h.runtime.state.value.recoveryUnsaved)
            } finally { file.fill(0); nextPassword.fill('\u0000') }
        }
    }

    @Test fun rotationCannotDetachAReplacementBindingOrRetryAgainstAnotherServerIdentity() = runBlocking {
        withEnrolledAccount { server, h, owner, _ ->
            val initial = h.settings.settings.value
            val binding = requireNotNull(initial.m5Binding)
            val file = requireNotNull(h.store.recoveryExport())
            val next = "fixture-new!".toCharArray()
            try {
                val complete = h.acceptRotation(server, owner) { success ->
                    runBlocking {
                        h.settings.update(initial.copy(m5Binding = binding.copy(bindingCommitId = UUID.randomUUID().toString())))
                    }
                    success
                }
                assertFalse(h.runtime.recover(owner.publicId, charArrayOf(), file, next))
                assertEquals("ACCOUNT_CONTEXT_CHANGED", h.runtime.state.value.error)
                assertEquals(owner.fields, h.store.read()?.fields)
                assertNotEquals(binding.bindingCommitId, h.settings.settings.value.m5Binding?.bindingCommitId)
                assertNotNull(h.credentials.read(requireNotNull(initial.activeServerProfileId)))
                val pending = requireNotNull(h.runtime.inspectPending().pendingRotation)
                assertFalse(h.runtime.resumeRotation(pending))
                assertEquals(1, complete.size)
                h.settings.update(initial)
                h.discover = { PairingNetworkResult.Success(h.alternateServer()) }
                assertFalse(h.runtime.resumeRotation(pending))
                assertEquals("ACCOUNT_SERVER_IDENTITY_CHANGED", h.runtime.state.value.error)
                assertEquals(1, complete.size)
                assertEquals(binding, h.settings.settings.value.m5Binding)
                assertEquals(pending, h.runtime.state.value.pendingRotation)
            } finally { file.fill(0); next.fill('\u0000') }
        }
    }

    @Test fun rotationDoesNotCancelDeferredExitOrOpenTheSignedOutProfile() = runBlocking {
        withEnrolledAccount { server, h, owner, password ->
            h.rejectReauthentication = true
            h.assertSignOutUnavailable(owner, password)
            assertTrue(h.runtime.signOutDeferred(owner.publicId, password))
            val job = h.logoutJobs.single()
            val file = requireNotNull(h.store.recoveryExport())
            val next = "fixture-new!".toCharArray()
            try {
                h.restart()
                assertFalse(h.runtime.recover(owner.publicId, charArrayOf(), file, next, RestoreDestination.Local))
                h.trust()
                h.acceptRotation(server, owner)
                assertTrue(h.runtime.recover(owner.publicId, charArrayOf(), file, next))
                assertEquals(listOf(job), h.logoutJobs)
                val deferred = requireNotNull(h.credentials.read(CredentialJournalSlots.deferredLogout(job)))
                deferred.fill(0)
                assertTrue(h.settings.settings.value.accountSignedOut)
                assertNull(h.settings.settings.value.m5Binding)
                assertTrue(h.runtime.signInLocal(owner.publicId, next))
                assertTrue(h.cancellationAttempts.isEmpty())
            } finally { file.fill(0); next.fill('\u0000') }
        }
    }

    @Test fun lateRotationSuccessOrExpiryCannotWriteOverAnotherResetForTheSameOwner() = runBlocking {
        for (expired in listOf(false, true)) MockWebServer().use { server ->
            server.start()
            val h = Harness(server)
            val password = "fixture-old!".toCharArray()
            val next = "fixture-new!".toCharArray()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            try {
                assertTrue(h.runtime.create("owner", password))
                val original = requireNotNull(h.store.read())
                val file = requireNotNull(h.store.recoveryExport())
                try {
                    h.trust()
                    h.acceptRotation(server, original) { success ->
                        entered.complete(Unit)
                        runBlocking { withTimeout(20_000) { release.await() } }
                        if (expired) errorResponse("account_challenge_expired") else success
                    }
                    val previous = h.runtime
                    val late = async { previous.recover("owner", charArrayOf(), file, next) }
                    withTimeout(20_000) { entered.await() }
                    h.restart()
                    h.runtime.refresh()
                    val first = requireNotNull(h.runtime.state.value.pendingRotation)
                    h.acceptRotation(server, original) { errorResponse("account_challenge_expired") }
                    assertFalse(h.runtime.resumeRotation(first))
                    assertNull(h.runtime.state.value.pendingRotation)
                    h.trust()
                    h.acceptRotation(server, original) { errorResponse("account_server_unavailable") }
                    assertFalse(h.runtime.recover("owner", charArrayOf(), file, next))
                    val newer = requireNotNull(h.runtime.state.value.pendingRotation)
                    assertNotEquals(first.operationId, newer.operationId)
                    release.complete(Unit)
                    assertFalse(late.await())
                    assertEquals("ACCOUNT_CONTEXT_CHANGED", previous.state.value.error)
                    assertEquals(original.fields, h.store.read()?.fields)
                    assertFalse(h.settings.settings.value.accountSignedOut)
                    h.runtime.refresh()
                    assertEquals(newer, h.runtime.state.value.pendingRotation)
                    h.acceptRotation(server, original)
                    assertTrue(h.runtime.resumeRotation(newer))
                } finally { release.complete(Unit); file.fill(0) }
            } finally { password.fill('\u0000'); next.fill('\u0000') }
        }
    }

    private fun Harness.acceptRotation(server: MockWebServer, owner: PortableAccountDocument,
        respond: (MockResponse) -> MockResponse = { it }): List<String> {
        val bodies = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/portable-accounts/login-challenge" -> json(challenge(owner, "LOGIN"))
                "/portable-accounts/rotation-challenge" -> json(challenge(owner, "ROTATE"))
                "/portable-accounts/complete" -> {
                    val body = request.body.readUtf8()
                    bodies += body
                    val wire = Json.parseToJsonElement(body).jsonObject.getValue("request").jsonObject
                    respond(json(buildJsonObject {
                        put("account_id", owner.accountId)
                        put("rotated", true)
                        put("revision", 2)
                        put("account", wire.getValue("replacement_account"))
                    }))
                }
                else -> errorResponse("unexpected_request")
            }
        }
        return bodies
    }

    private class Harness(server: MockWebServer, val credentials: MemoryCredentials = MemoryCredentials(),
        val settings: MemorySettings = MemorySettings()) {
        val origin = server.url("/").toString().trimEnd('/')
        val keys = Keys()
        val store = PortableAccountStore(credentials, settings)
        var gate = FirstBindCeremonyGate()
        lateinit var pairing: ProfilePairingRuntime
        lateinit var runtime: PortableAccountRuntime
        val serverId = java.util.UUID.randomUUID().toString()
        var invitationExchange: (EnrollmentExchangeCommand) -> PairingNetworkResult<EnrollmentSession> =
            { PairingNetworkResult.Failure("unused") }
        var completions = 0
        @Volatile var registrationChallenges = 0
        fun acceptEnrollment(server: MockWebServer, initialAccount: PortableAccountDocument? = null, loseFirstResponse: Boolean = false,
            loginDeviceId: String? = null, registrationFailure: String? = null) {
            lateinit var account: PortableAccountDocument
            if (initialAccount != null) account = initialAccount
            val device = loginDeviceId ?: java.util.UUID.randomUUID().toString()
            val session = java.util.UUID.randomUUID().toString()
            var firstBody: String? = null
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/portable-accounts/login-challenge" -> if (loginDeviceId == null) errorResponse("account_authentication_failed")
                        else json(challenge(account, "LOGIN"))
                    "/portable-accounts/register-challenge" -> {
                        registrationChallenges++
                        if (initialAccount == null) {
                            val fields = Json.parseToJsonElement(request.body.readUtf8()).jsonObject["account"]!!.jsonObject
                            account = PortableAccountDocument.parse(canonicalAccountRequest(fields))
                        }
                        json(challenge(account, "REGISTER"))
                    }
                    "/portable-accounts/complete" -> {
                        val body = request.body.readUtf8()
                        if (firstBody == null) firstBody = body
                        val payload = Json.parseToJsonElement(body).jsonObject["request"]!!.jsonObject
                        completions++
                        if (firstBody != body || "registration_recovery" in body || "recovery_code" in body) errorResponse("unexpected_request")
                        else if (loseFirstResponse && completions == 1) errorResponse("account_server_unavailable")
                        else if (registrationFailure != null) errorResponse(registrationFailure)
                        else json(buildJsonObject {
                            put("account_id", account.accountId)
                            put("binding_commit_id", payload.string("binding_commit_id"))
                            put("device_id", device)
                            put("session_id", session)
                            put("session_family_id", session)
                            put("generation", 0)
                            put("access_token", "fixture-access")
                        })
                    }
                    "/portable-accounts/current" -> json(buildJsonObject {
                        put("account", account.fields)
                        put("public_id", account.publicId)
                    })
                    "/portable-accounts/reauth-challenge" -> {
                        val requestBody = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        reauthRequests += requestBody
                        if (request.getHeader("Authorization") != "Bearer fixture-access") errorResponse("unauthorized")
                        else if (reauthFailure != null) {
                            failedReauthIds += requestBody.string("operation_id")
                            runBlocking { requireNotNull(reauthFailure).invoke() }
                        }
                        else if (rejectReauthentication) MockResponse().setResponseCode(503).setBody("<html>Unavailable</html>")
                        else json(challenge(account, "REAUTH") {
                            put("operation_id", requestBody.string("operation_id"))
                            put("action", requestBody.string("action"))
                            put("actor_device_id", device)
                            put("actor_session_id", requireNotNull(settings.settings.value.m5Binding).sessionId)
                        })
                    }
                    else -> errorResponse("unexpected_request")
                }
            }
        }
        @Volatile var rejectReauthentication = false
        @Volatile var reauthFailure: (suspend () -> MockResponse)? = null
        val failedReauthIds = CopyOnWriteArrayList<String>()
        val reauthRequests = CopyOnWriteArrayList<JsonObject>()
        val lifecycleProfiles = mutableListOf<ServerProfileId>()
        val lifecycleCalls = mutableListOf<LifecycleCommand>()
        var lifecycleResult: PairingNetworkResult<Unit> = PairingNetworkResult.Failure("server_unavailable")
        var capabilitiesFailure: PairingNetworkResult.Failure? = null
        var beforeLifecycleResponse: suspend () -> Unit = {}

        suspend fun bindLegacy() {
            fun uuid() = java.util.UUID.randomUUID().toString()
            val snapshot = PairingFlowSnapshot(uuid(), origin, origin, ServerProfileId(serverId), serverId, 1,
                hash(keys.spki), app.autplay.domain.UserId(uuid()), app.autplay.domain.DeviceId(uuid()),
                hash(keys.spki), null, uuid())
            assertTrue(gate.reserve(FirstBindCeremonyOwner.PUBLIC_ACCESS))
            credentials.write(snapshot.serverProfileId, app.autplay.data.security.SessionCredentialEnvelopeCodec.encode(
                app.autplay.data.security.SessionCredentialEnvelope("pending-account-registration", null, 0,
                    refreshPending = true, publicAccessPendingRegistrationId = uuid(),
                    publicAccessPendingCanonicalRequest = "e30", publicAccessPendingSuccessorRefreshToken = "r".repeat(43))))
            assertTrue(pairing.completePublicAccountRegistration(snapshot, "fixture-key",
                EnrollmentSession(requireNotNull(snapshot.expectedDeviceId), uuid(), uuid(), 0,
                    "fixture-access".toByteArray(), ByteArray(32) { 1 }), keys.spki.copyOf()))
            assertTrue(pairing.state.value.pairing is PairingState.Connected)
        }

        suspend fun trust() { pairing.startDiscovery(origin).join(); pairing.confirmTrust() }
        fun restart() { gate = FirstBindCeremonyGate(); pairing = pairing(); runtime = runtime() }
        fun challenge(document: PortableAccountDocument, purpose: String, extra: JsonObjectBuilder.() -> Unit = {}): JsonObject = buildJsonObject {
            put("account", document.fields)
            put("challenge", buildJsonObject {
                put("account_id", document.accountId); put("purpose", purpose)
                put("server_instance_id", serverId); put("identity_epoch", 1)
                put("identity_thumbprint_sha256", hash(keys.spki)); put("api_origin", origin); put("stream_origin", origin)
                put("document_sha256", hash(document.encode())); put("expires_at", Instant.now().plusSeconds(120).toString())
                extra()
            })
        }
        val logoutJobs = CopyOnWriteArrayList<UUID>()
        var failScheduling = false
        var failListing = false
        var failCancellation = false
        val cancellationAttempts = CopyOnWriteArrayList<UUID>()
        val logoutQueue = object : DeferredLogoutQueue {
            override suspend fun enqueue(id: UUID) {
                if (failScheduling) throw IOException("fixture scheduler unavailable")
                logoutJobs += id
            }
            override suspend fun pending(): List<UUID> {
                if (failListing) throw IOException("fixture queue unavailable")
                return logoutJobs.toList()
            }
            override suspend fun cancel(id: UUID) {
                cancellationAttempts += id
                if (failCancellation) throw IOException("fixture cancellation unavailable")
                logoutJobs.remove(id)
            }
        }
        private fun runtime(): PortableAccountRuntime = PortableAccountRuntime(store, settings, credentials, keys,
            pairing, discovery, gate, { PortableAccountPort(it, credentials,
                M5SessionRotationClient(SettingsM5RotationContextResolver(settings), keys)) }, "Fixture phone", "fixture-1",
            deferredLogouts = logoutQueue)
        private fun pairing(): ProfilePairingRuntime = ProfilePairingRuntime(
            CoroutineScope(Dispatchers.Unconfined), settings, credentials, keys, discovery,
            M5BindingMaterializationCoordinator(settings, credentials, keys, object : M5LocalIntentMaterializer {
                override suspend fun pending(limit: Int): List<PendingLocalIntentSummary> = emptyList()
                override suspend fun materialize(binding: ClientEventBinding, localChangeId: LocalId, eventId: LocalId, materializedAtMs: Long): LocalId = error("unexpected materialization")
            }), "Fixture phone", {}, allowUnsafeDevelopmentHttp = true, firstBindGate = gate,
        )
        fun phoneRecipient() = SelfPairingRecipientRuntime(
            credentials, keys, OkHttpSelfPairingTransport({ _, _ -> error("unexpected source") }, allowDevelopmentHttp = true),
            discovery, ProfilePairingSelfBindingCommitter(pairing, discovery, settings, credentials, keys),
            ActiveProfileGate { settings.settings.value.activeServerProfileId != null },
            gate, "Fixture phone", "fixture-1", allowDevelopmentHttp = true,
            onDurableBinding = { intent ->
                completePhoneOnboarding(settings, intent) { error("onboarding already completed") }
            },
        )
        fun alternateServer() = DiscoveryDocument(
            TrustedServerIdentity(java.util.UUID.randomUUID().toString(), 1, hash(keys.spki)), "New server",
            "https://api.new.example", "https://music.new.example", setOf(1), Instant.now().plusSeconds(300), keys.spki.copyOf(),
        )
        var discover: suspend (String) -> PairingNetworkResult<DiscoveryDocument> = {
            PairingNetworkResult.Success(DiscoveryDocument(
                TrustedServerIdentity(serverId, 1, hash(keys.spki)), "Fixture", origin, origin, setOf(1), Instant.now().plusSeconds(300), keys.spki.copyOf()))
        }
        private val discovery = object : ProfilePairingPort {
            override suspend fun discovery(apiOrigin: String) = discover(apiOrigin)
            override suspend fun capabilities(profileId: ServerProfileId, snapshot: PairingFlowSnapshot): PairingNetworkResult<CapabilityDocument> =
                capabilitiesFailure ?: snapshot.let {
                    PairingNetworkResult.Success(CapabilityDocument(CapabilityState(
                        TrustedServerIdentity(serverId, 1, hash(keys.spki)), requireNotNull(it.expectedUserId),
                        requireNotNull(it.expectedDeviceId), 1, 1, System.currentTimeMillis() + 300_000, emptySet()),
                        "fixture".toByteArray(), "1".repeat(64)))
                }
            override suspend fun exchange(request: EnrollmentExchangeCommand) = invitationExchange(request)
            override suspend fun createInvitation(profileId: ServerProfileId, operationId: String, expiresInSeconds: Int) = PairingNetworkResult.Failure("unused")
            override suspend fun cancelInvitation(profileId: ServerProfileId, invitationId: String, operationId: String) = PairingNetworkResult.Failure("unused")
            override suspend fun rotate(request: SessionRotationCommand) = PairingNetworkResult.Failure("unused")
            override suspend fun devices(profileId: ServerProfileId) = PairingNetworkResult.Failure("unused")
            override suspend fun sessions(profileId: ServerProfileId) = PairingNetworkResult.Failure("unused")
            override suspend fun lifecycle(profileId: ServerProfileId, command: LifecycleCommand): PairingNetworkResult<Unit> {
                lifecycleProfiles += profileId
                lifecycleCalls += command
                beforeLifecycleResponse()
                return lifecycleResult
            }
        }
        init { pairing = pairing(); runtime = runtime() }
    }

    private class MemorySettings : NonSecretSettingsStore {
        override val settings = MutableStateFlow(NonSecretSettings())
        var afterBindingPublished: (suspend () -> Unit)? = null
        var afterBindingCleared: (suspend () -> Unit)? = null
        override suspend fun update(settings: NonSecretSettings) {
            val cleared = this.settings.value.m5Binding != null && settings.m5Binding == null
            this.settings.value = settings
            if (settings.m5Binding != null) afterBindingPublished?.also { afterBindingPublished = null }?.invoke()
            if (cleared) afterBindingCleared?.also { afterBindingCleared = null }?.invoke()
        }
    }
    private class MemoryCredentials : CredentialStore {
        private val values = ConcurrentHashMap<ServerProfileId, ByteArray>()
        var failNextRootWrite = false
        var failNextEnrollmentClear = false
        var nextEnrollmentRead: (suspend () -> Unit)? = null
        override suspend fun read(profileId: ServerProfileId): ByteArray? {
            if (profileId == CredentialJournalSlots.portableEnrollment) {
                nextEnrollmentRead?.also { nextEnrollmentRead = null }?.invoke()
            }
            return values[profileId]?.copyOf()
        }
        override suspend fun write(profileId: ServerProfileId, material: ByteArray) {
            if (profileId == CredentialJournalSlots.portableAccount && failNextRootWrite) {
                failNextRootWrite = false
                throw IOException("fixture local persistence interrupted")
            }
            values.put(profileId, material.copyOf())?.fill(0)
        }
        override suspend fun clear(profileId: ServerProfileId) {
            if (profileId == CredentialJournalSlots.portableEnrollment && failNextEnrollmentClear) {
                failNextEnrollmentClear = false
                throw IOException("fixture journal cleanup interrupted")
            }
            values.remove(profileId)?.fill(0)
        }
        override suspend fun hasPublicAccessPendingRegistration(): Boolean = false
    }
    private class Keys : M5DeviceKeyStore {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val spki: ByteArray = pair.public.encoded
        override fun ensure(alias: String) = Unit
        override fun delete(alias: String) = Unit
        override fun publicKeySpki(alias: String): ByteArray = spki.copyOf()
        override fun publicKeyThumbprintSha256(alias: String): String = hash(spki)
        override fun signP1363(alias: String, domainSeparator: String, payloadSha256: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSAinP1363Format").run {
                initSign(pair.private)
                update(domainSeparator.toByteArray(Charsets.US_ASCII))
                update(payloadSha256)
                sign()
            }
    }
    private companion object {
        val dayMs = Duration.ofDays(1).toMillis()
        fun json(value: JsonObject): MockResponse = MockResponse().setHeader("Content-Type", "application/json").setBody(value.toString())
        fun errorResponse(code: String): MockResponse = json(buildJsonObject {
            put("error", buildJsonObject { put("code", code) })
        }).setResponseCode(409)
    }
}
