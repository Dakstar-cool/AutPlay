package app.autplay.application.portableaccount

import app.autplay.application.profilepairing.*
import app.autplay.application.accountrecovery.hasAccountRecoveryPendingRecipient
import app.autplay.application.selfpairing.hasSelfDevicePairingPendingRecipient
import app.autplay.application.social.normalizeSocialPublicId
import app.autplay.data.security.*
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.signedInDeviceKeyScope
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** Only the destination and operation identity may leave the encrypted enrollment journal. */
data class PendingAccountConnection(val apiOrigin: String, val publicId: String, val bindingCommitId: String?)

data class PortableAccountStatus(val publicId: String? = null, val recoveryUnsaved: Boolean = false, val serverPublicId: String? = null,
    val serverCopyReady: Boolean = false, val pendingEnrollment: Boolean = false, val busy: Boolean = false, val error: String? = null,
    val offlineRecoveryAllowed: Boolean = false, val refreshing: Boolean = false, val pendingConnection: PendingAccountConnection? = null)

/** Passwords exist only for the duration of a command. Exact network replay is Keystore-encrypted. */
class PortableAccountRuntime(
    val store: PortableAccountStore,
    private val settings: NonSecretSettingsStore,
    private val credentials: CredentialStore,
    private val keys: M5DeviceKeyStore,
    private val pairing: ProfilePairingRuntime,
    private val pairingPort: ProfilePairingPort,
    private val gate: FirstBindCeremonyGate,
    private val port: (String) -> PortableAccountPort,
    private val deviceName: String,
    private val appVersion: String,
    private val deferredLogouts: DeferredLogoutQueue,
    private val beforeDisconnect: suspend (ServerProfileId, PortableAccountOwnership) -> Unit = { _, _ -> },
) {
    private val mutableState = MutableStateFlow(PortableAccountStatus())
    private val commands = Mutex()
    val state = mutableState.asStateFlow()

    suspend fun refresh() = commands.withLock {
        mutableState.value = mutableState.value.copy(refreshing = true)
        try {
            refreshState()
            publishEnrollmentState()
        }
        finally { mutableState.value = mutableState.value.copy(refreshing = false) }
    }

    private suspend fun refreshState() {
        var document = store.recoverIdentity()
        val current = settings.settings.first()
        val pending = credentials.hasPortableAccountPendingEnrollment()
        if (!pending && current.activeServerProfileId != null && current.m5Binding != null && current.serverBaseUrl != null) {
            try {
                val response = port(current.serverBaseUrl).request("/portable-accounts/current", null, current.activeServerProfileId)
                val remote = response["account"] as? JsonObject
                if (remote != null) {
                    val passport = PortableAccountDocument.parse(canonicalAccountRequest(remote))
                    store.adoptFromAuthenticatedBinding(passport, current.activeServerProfileId, current.m5Binding.bindingCommitId)
                    document = store.read()
                    mutableState.value = mutableState.value.copy(serverCopyReady = true)
                } else mutableState.value = mutableState.value.copy(serverCopyReady = false)
                mutableState.value = mutableState.value.copy(serverPublicId = (response["public_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { mutableState.value = mutableState.value.copy(serverCopyReady = false) }
        } else mutableState.value = mutableState.value.copy(serverCopyReady = false, serverPublicId = null)
        mutableState.value = mutableState.value.copy(publicId = document?.publicId,
            recoveryUnsaved = store.recoveryExport()?.let { it.fill(0); true } ?: false,
            offlineRecoveryAllowed = store.canRotateOffline())
    }

    suspend fun create(login: String, password: CharArray): Boolean = command {
        require(!credentials.hasPortableAccountPendingEnrollment()) { "ACCOUNT_CONNECTION_OUTCOME_PENDING" }
        require(gate.reserve(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) { "FIRST_BIND_CEREMONY_BUSY" }
        try {
        val current = settings.settings.first()
        val normalized = requireNotNull(normalizeSocialPublicId(login))
        if (current.activeServerProfileId != null) {
            val transport = port(requireNotNull(current.serverBaseUrl))
            val existing = transport.request("/portable-accounts/current", null, current.activeServerProfileId)
            val confirmedLogin = (existing["public_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            require(confirmedLogin == null || confirmedLogin == normalized) { "ACCOUNT_IDENTITY_CONFLICT" }
            val remote = existing["account"]
            if (remote is JsonObject) {
                val document = PortableAccountDocument.parse(canonicalAccountRequest(remote))
                require(document.publicId == normalized && document.accountId == current.activeUserId?.value) { "ACCOUNT_IDENTITY_CONFLICT" }
                store.adopt(document, password)
            } else {
                val document = store.create(normalized, password)
                val challenge = transport.request("/portable-accounts/claim-challenge", accountOnly(document), current.activeServerProfileId)
                verifyChallenge(challenge, document, current.m5Binding!!.serverInstanceId, current.m5Binding.identityEpoch,
                    current.m5Binding.identityThumbprintSha256, requireNotNull(current.serverBaseUrl), requireNotNull(current.streamBaseUrl), "CLAIM")
                PortableAccountCrypto.unlock(document, password).use { unlocked ->
                    store.markServerEnrollmentAttempted(document)
                    transport.request("/portable-accounts/complete", signed(unlocked, "claim", challenge), current.activeServerProfileId)
                }
            }
            mutableState.value = mutableState.value.copy(serverCopyReady = true)
        } else store.create(normalized, password)
        refreshState()
        } finally { gate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT) }
    }

    internal enum class Enrollment { SIGN_IN, CONNECT_LOCAL, REGISTER_NEW }

    /** A form submission never authorizes replay of a previous signed request. */
    internal suspend fun connectOnboarding(
        origin: String, login: String, password: CharArray, mode: Enrollment,
        confirmAlternate: suspend (PairingFlowSnapshot) -> Boolean,
    ): Boolean {
        val ready = command {
            credentials.requireNoPortableEnrollment()
            if (mode == Enrollment.CONNECT_LOCAL) {
                val current = settings.settings.first()
                require(!current.accountSignedOut && current.m5Binding == null && current.onboardingRegistrationOrigin != null) {
                    "ACCOUNT_CONTEXT_CHANGED"
                }
                require(store.verify(login, password)) { "ACCOUNT_SAVED_PASSWORD_INVALID" }
            }
        }
        if (!ready || !pairing.connectToServer(origin, confirmAlternate)) return false
        return enroll(login, password, mode)
    }

    suspend fun connect(login: String, password: CharArray, register: Boolean): Boolean =
        enroll(login, password, if (register) Enrollment.CONNECT_LOCAL else Enrollment.SIGN_IN)

    suspend fun registerNew(login: String, password: CharArray): Boolean =
        enroll(login, password, Enrollment.REGISTER_NEW)

    private suspend fun enroll(login: String, password: CharArray, mode: Enrollment): Boolean = command {
        require(!credentials.hasPortableAccountPendingEnrollment()) { "ACCOUNT_CONNECTION_OUTCOME_PENDING" }
        val current = settings.settings.first()
        val publicId = requireNotNull(normalizeSocialPublicId(login)) { "PUBLIC_ID_INVALID" }
        val creating = mode == Enrollment.REGISTER_NEW
        if (creating) {
            require(PortableAccountCrypto.validPassword(password)) { "ACCOUNT_PASSWORD_INVALID" }
            requireFreshInstallation(current)
        }
        require(current.activeServerProfileId == null && current.m5Binding == null)
        require(current.m5PendingExchangeCheckpoint == null && current.m5AdmissionCheckpoint == null &&
            !credentials.hasPublicAccessPendingRegistration() && !credentials.hasSelfDevicePairingPendingRecipient() &&
            !credentials.hasAccountRecoveryPendingRecipient()) { "FIRST_BIND_CEREMONY_BUSY" }
        val runtime = pairing.state.value
        val awaiting = runtime.pairing as? PairingState.AwaitingTrust ?: error("ACCOUNT_SERVER_TRUST_REQUIRED")
        require(runtime.trustConfirmed) { "ACCOUNT_SERVER_TRUST_REQUIRED" }
        require(gate.transfer(FirstBindCeremonyOwner.M5, FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) { "FIRST_BIND_CEREMONY_BUSY" }
        try {
        val snapshot = awaiting.snapshot
        val transport = port(snapshot.apiOrigin)
        var purpose = "LOGIN"
        var newRecovery: String? = null
        var response = try {
            val existing = transport.request("/portable-accounts/login-challenge", buildJsonObject { put("public_id", publicId) })
            require(!creating) { "PUBLIC_ID_UNAVAILABLE" }
            existing
        } catch (failure: PortableAccountServerException) {
            if (mode == Enrollment.SIGN_IN || failure.code != "account_authentication_failed") throw failure
            purpose = "REGISTER"
            if (creating) PortableAccountCrypto.create(publicId, password).use { created ->
                val challenge = transport.request("/portable-accounts/register-challenge", accountOnly(created.document))
                require(challenge["account"] == created.document.fields) { "ACCOUNT_IDENTITY_CONFLICT" }
                val recovery = PortableRecoveryFile.encode(created.document, created.recoveryCode)
                try { newRecovery = recovery.toString(Charsets.UTF_8) } finally { recovery.fill(0) }
                challenge
            } else {
                val local = requireNotNull(store.read()) { "ACCOUNT_SETUP_REQUIRED" }
                require(local.publicId == publicId) { "ACCOUNT_AUTHENTICATION_FAILED" }
                transport.request("/portable-accounts/register-challenge", accountOnly(local))
            }
        }
        val remote = PortableAccountDocument.parse(canonicalAccountRequest(response["account"]!!.jsonObject))
        val local = store.read()
        if (local != null && remote.keyThumbprint != local.keyThumbprint) {
            require(purpose == "LOGIN" && remote.accountId == local.accountId) { "ACCOUNT_IDENTITY_CONFLICT" }
            verifyChallenge(response, remote, snapshot.expectedServerInstanceId, snapshot.expectedIdentityEpoch,
                snapshot.expectedIdentityThumbprintSha256, snapshot.apiOrigin, snapshot.streamOrigin, "LOGIN")
            // The current password authorizes using a retained predecessor only for this trusted server.
            PortableAccountCrypto.unlock(local, password).use { successor ->
                requireNotNull(store.findPredecessor(remote)) { "ACCOUNT_ROOT_TRANSITION_UNAVAILABLE" }.use { predecessor ->
                    val challenge = transport.request("/portable-accounts/rotation-challenge", accountOnly(remote))
                    verifyChallenge(challenge, remote, snapshot.expectedServerInstanceId, snapshot.expectedIdentityEpoch,
                        snapshot.expectedIdentityThumbprintSha256, snapshot.apiOrigin, snapshot.streamOrigin, "ROTATE")
                    PortableAccountCrypto.recover(predecessor.document, predecessor.code).use { previous ->
                        persistAndRotate(previous, successor, challenge, null, current)
                    }
                }
            }
            require(gate.transfer(FirstBindCeremonyOwner.M5, FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) { "FIRST_BIND_CEREMONY_BUSY" }
            response = transport.request("/portable-accounts/login-challenge", buildJsonObject { put("public_id", local.publicId) })
        }
        val document = PortableAccountDocument.parse(canonicalAccountRequest(response["account"]!!.jsonObject))
        require(document.publicId == publicId) { "ACCOUNT_AUTHENTICATION_FAILED" }
        verifyChallenge(response, document, snapshot.expectedServerInstanceId, snapshot.expectedIdentityEpoch,
            snapshot.expectedIdentityThumbprintSha256, snapshot.apiOrigin, snapshot.streamOrigin, purpose)
        PortableAccountCrypto.unlock(document, password).use { unlocked ->
            if (!creating) store.adopt(document, password)
            val scope = signedInDeviceKeyScope(
                snapshot.expectedServerInstanceId, snapshot.expectedIdentityThumbprintSha256, UserId(document.accountId),
            )
            val alias = settings.settings.first().signedInDeviceKeys[scope]
                ?: "autplay-portable-device-${document.accountId}".also(keys::ensure)
            val refresh = ByteArray(32).also(SecureRandom()::nextBytes).let { raw ->
                try { Base64.getUrlEncoder().withoutPadding().encode(raw) } finally { raw.fill(0) }
            }
            try {
                val commit = UUID.randomUUID().toString()
                val body = buildJsonObject {
                    response.forEach { (name, value) -> put(name, value) }
                    put("device_public_key_spki_b64", Base64.getEncoder().encodeToString(keys.publicKeySpki(alias)))
                    put("device_name", deviceName.take(120)); put("app_version", appVersion.take(32))
                    put("next_refresh_token_sha256", hash(refresh)); put("binding_commit_id", commit)
                }
                val bound = snapshot.copy(bindingCommitId = commit, expectedUserId = UserId(document.accountId),
                    deviceKeyThumbprintSha256 = keys.publicKeyThumbprintSha256(alias))
                val spki = requireNotNull(runtime.identityPublicKeySpki)
                val envelope = buildJsonObject {
                    put("request", signed(unlocked, purpose.lowercase(java.util.Locale.ROOT), body))
                    put("refresh", refresh.toString(Charsets.US_ASCII)); put("alias", alias)
                    put("profile_id", snapshot.serverProfileId.value); put("generation_id", snapshot.generationId)
                    put("identity_spki", Base64.getEncoder().encodeToString(spki))
                    // This field lives only in the encrypted journal, outside the signed wire request.
                    if (creating) put("registration_recovery", requireNotNull(newRecovery))
                }
                if (!creating) store.markServerEnrollmentAttempted(document)
                BindingAuthorityWriteGate.serialized {
                    val latest = settings.settings.first()
                    require(latest.activeServerProfileId == null)
                    require(!credentials.hasPortableAccountPendingEnrollment())
                    if (creating) requireFreshInstallation(latest)
                    savePending(envelope)
                    if (creating) store.stageRegistrationLocked(document, envelope.string("registration_recovery"))
                    require(pairing.preparePortableEnrollment(bound, spki, recovering = false))
                }
                finish(envelope)
            } finally { refresh.fill(0) }
        }
        refreshState()
        } finally {
            withContext(NonCancellable) {
                if (!credentials.hasPortableAccountPendingEnrollment() && settings.settings.first().activeServerProfileId == null)
                    gate.transfer(FirstBindCeremonyOwner.PORTABLE_ACCOUNT, FirstBindCeremonyOwner.M5)
            }
        }
    }

    private suspend fun requireFreshInstallation(current: NonSecretSettings) {
        require(!current.accountSignedOut && current.activeUserId == null && current.deviceId == null &&
            current.m5Binding == null && current.portableAccountId == null && current.pendingPublicId == null &&
            store.read() == null) { "ACCOUNT_ALREADY_EXISTS" }
    }

    suspend fun resume(expected: PendingAccountConnection? = null): Boolean = command(waitForLock = true) {
        val pending = readPending()
        val target = pending?.connection()
        if (expected != null) require(target == expected) { "ACCOUNT_CONTEXT_CHANGED" }
        if (pending == null) return@command
        mutableState.value = mutableState.value.copy(pendingEnrollment = true, pendingConnection = target)
        val creating = "registration_recovery" in pending
        if (!creating) store.recoverIdentity()
        if ((pending["kind"] as? JsonPrimitive)?.content == "rotation") {
            finishRotation(pending)
            refreshState()
            return@command
        }
        val request = pending["request"]!!.jsonObject["request"]!!.jsonObject
        val challenge = request["challenge"]!!.jsonObject
        val document = PortableAccountDocument.parse(canonicalAccountRequest(request["account"]!!.jsonObject))
        val current = settings.settings.first()
        val binding = current.m5Binding
        if (binding != null && binding.bindingCommitId == request.string("binding_commit_id")) {
            // Older clients could leave the journal behind after publishing the binding.
            // Restore its verified session and device list without submitting another enrollment.
            val profile = ServerProfileId(pending.string("profile_id"))
            require(current.activeServerProfileId == profile &&
                current.activeUserId?.value == document.accountId && current.portableAccountId == document.accountId &&
                current.serverBaseUrl == challenge.string("api_origin") && current.streamBaseUrl == challenge.string("stream_origin") &&
                binding.serverInstanceId == challenge.string("server_instance_id") &&
                binding.identityEpoch == challenge.number("identity_epoch") &&
                binding.identityThumbprintSha256 == challenge.string("identity_thumbprint_sha256") &&
                binding.deviceKeyAlias == pending.string("alias")) { "ACCOUNT_CONTEXT_CHANGED" }
            require(gate.reserve(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) { "FIRST_BIND_CEREMONY_BUSY" }
            try {
                pairing.recoverAndRefresh()
                BindingAuthorityWriteGate.serialized {
                    val restored = settings.settings.first()
                    require(restored.activeServerProfileId == profile && restored.m5Binding?.bindingCommitId == binding.bindingCommitId &&
                        readPending() == pending) { "ACCOUNT_CONTEXT_CHANGED" }
                    val material = requireNotNull(credentials.read(profile)) { "ACCOUNT_BINDING_SAVE_FAILED" }
                    val session = try { SessionCredentialEnvelopeCodec.decode(material) } finally { material.fill(0) }
                    require(session.bindingCommitId == binding.bindingCommitId &&
                        session.sessionFamilyId == binding.sessionFamilyId) { "ACCOUNT_BINDING_SAVE_FAILED" }
                    finishEnrollmentLocked(restored)
                }
            } finally { gate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT) }
            refreshState()
            return@command
        }
        require(current.activeServerProfileId == null && (current.portableAccountId == document.accountId ||
            creating && current.portableAccountId == null)) { "ACCOUNT_CONTEXT_CHANGED" }
        val discovery = when (val result = pairingPort.discovery(challenge.string("api_origin"))) {
            is PairingNetworkResult.Success -> result.value
            is PairingNetworkResult.Failure -> error("ACCOUNT_SERVER_UNAVAILABLE")
        }
        val spki = Base64.getDecoder().decode(pending.string("identity_spki"))
        require(MessageDigest.isEqual(spki, discovery.identityPublicKeySpki) && discovery.apiOrigin == challenge.string("api_origin") &&
            discovery.streamOrigin == challenge.string("stream_origin") && discovery.identity.serverInstanceId == challenge.string("server_instance_id") &&
            discovery.identity.identityEpoch == challenge.number("identity_epoch")) { "ACCOUNT_SERVER_IDENTITY_CHANGED" }
        if (creating) BindingAuthorityWriteGate.serialized {
            require(readPending() == pending) { "ACCOUNT_CONTEXT_CHANGED" }
            store.stageRegistrationLocked(document, pending.string("registration_recovery"))
        }
        require(pairing.preparePortableEnrollment(snapshot(pending, request, document), spki, recovering = true))
        finish(pending)
        refreshState()
    }

    suspend fun confirmLifecycle(action: RuntimeLifecycleAction, login: String, password: CharArray): Boolean = command {
        // Legacy server accounts authenticate logout with their existing device session.
        // A missing marker never bypasses an encrypted portable root or pending enrollment.
        val current = settings.settings.first()
        if (action == RuntimeLifecycleAction.LOGOUT_CURRENT && current.portableAccountId == null &&
            credentials.encryptedPortableAccountDocument() == null) {
            require(!credentials.hasPortableAccountPendingEnrollment()) { "ACCOUNT_CONNECTION_OUTCOME_PENDING" }
            require(pairing.performConfirmedLifecycle(action, null, null)) { "ACCOUNT_EXIT_UNAVAILABLE" }
            refreshState()
        } else {
            confirmLifecycleInternal(action, login, password)
        }
    }

    suspend fun revokeOtherDevice(device: app.autplay.domain.DeviceId, login: String, password: CharArray): Boolean = command {
        require(device != settings.settings.first().deviceId)
        confirmLifecycleInternal(RuntimeLifecycleAction.REVOKE_CURRENT_DEVICE, login, password, device)
    }

    suspend fun switchServer(candidate: ServerChangeCandidate, login: String, password: CharArray): Boolean = command {
        confirmLifecycleInternal(RuntimeLifecycleAction.LOGOUT_CURRENT, login, password, serverChange = candidate)
    }

    suspend fun switchServerWithoutLogout(candidate: ServerChangeCandidate, login: String, password: CharArray): Boolean = command {
        deferLogout(login, password, candidate)
    }

    suspend fun signOutDeferred(login: String, password: CharArray): Boolean = command {
        deferLogout(login, password, null)
    }

    private suspend fun deferLogout(login: String, password: CharArray, candidate: ServerChangeCandidate?) {
        val current = settings.settings.first()
        val stale = if (candidate == null) "ACCOUNT_CONTEXT_CHANGED" else "ACCOUNT_SERVER_PREVIEW_EXPIRED"
        require(if (candidate == null) pairing.canDeferSignOut(current) else pairing.canSwitchWithoutLogout(candidate, current)) { stale }
        val document = requireNotNull(store.read())
        require(current.portableAccountId == document.accountId && current.activeUserId?.value == document.accountId &&
            normalizeSocialPublicId(login) == document.publicId) { "ACCOUNT_AUTHENTICATION_FAILED" }
        val logout = PortableAccountCrypto.unlock(document, password).use { DeferredLogout.sign(it, keys, current) }
        beforeDisconnect(requireNotNull(current.activeServerProfileId), requireNotNull(store.ownership()))
        require(pairing.finishDeferredLogout(candidate, current, document.keyThumbprint) {
            logout.stage(credentials, deferredLogouts::enqueue)
        }) { stale }
        mutableState.value = mutableState.value.copy(serverCopyReady = false)
        refreshState()
    }

    private suspend fun confirmLifecycleInternal(action: RuntimeLifecycleAction, login: String, password: CharArray,
        otherDevice: app.autplay.domain.DeviceId? = null, serverChange: ServerChangeCandidate? = null) {
        pairing.beginAccountExit()
        require(!credentials.hasPortableAccountPendingEnrollment()) { "ACCOUNT_CONNECTION_OUTCOME_PENDING" }
        require(store.verify(login, password)) { "ACCOUNT_AUTHENTICATION_FAILED" }
        val document = requireNotNull(store.read())
        val current = settings.settings.first()
        val binding = requireNotNull(current.m5Binding)
        val source = pairing.state.value.pairing
        if (serverChange != null) {
            require(pairing.beginServerLogout(serverChange, current)) { "ACCOUNT_SERVER_PREVIEW_EXPIRED" }
        }
        if (otherDevice == null) beforeDisconnect(requireNotNull(current.activeServerProfileId), requireNotNull(store.ownership()))
        val revoke = action == RuntimeLifecycleAction.REVOKE_CURRENT_DEVICE
        val target = if (revoke) otherDevice ?: requireNotNull(current.deviceId) else null
        val wireAction = if (revoke) "REVOKE_DEVICE" else action.name
        val previous = pairing.state.value.lastUnknownLifecycle?.takeIf {
            it.targetDeviceId == target && it.action.name == wireAction
        }
        val operation = previous?.operationId ?: UUID.randomUUID().toString()
        // A successful logout can revoke the session before the receipt reaches this phone.
        // On explicit retry, the old server can still return that exact operation's receipt.
        val retry = previous?.portableAuthorization?.takeIf { proof ->
            action == RuntimeLifecycleAction.LOGOUT_CURRENT && runCatching {
                verifyLifecycleAuthorization(document, current, action, operation, proof)
            }.isSuccess
        }
        val authorization = retry ?: PortableAccountCrypto.unlock(document, password).use { unlocked ->
            val origin = requireNotNull(current.serverBaseUrl)
            val body = buildJsonObject {
                put("action", wireAction)
                put("operation_id", operation)
                put("target_device_id", target?.let { JsonPrimitive(it.value) } ?: JsonNull)
            }
            val challenge = try {
                port(origin).request("/portable-accounts/reauth-challenge", body, requireNotNull(current.activeServerProfileId))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (action != RuntimeLifecycleAction.LOGOUT_CURRENT) throw failure
                if (failure is PortableAccountServerException && failure.status.isUnavailableStatus() ||
                    failure is java.io.IOException && failure.isServerUnreachable()) {
                    // A refresh inside the challenge request may already have rotated this session.
                    val latest = settings.settings.first()
                    if (serverChange == null) {
                        require(latest.m5Binding == binding) { "ACCOUNT_CONTEXT_CHANGED" }
                        pairing.noteSignOutUnavailable(source, current)
                        require(pairing.canDeferSignOut(latest)) { "ACCOUNT_CONTEXT_CHANGED" }
                        throw IllegalStateException("ACCOUNT_SIGN_OUT_SERVER_UNAVAILABLE", failure)
                    }
                    pairing.noteServerUnavailable(serverChange, latest)
                    require(pairing.canSwitchWithoutLogout(serverChange, latest)) { "ACCOUNT_SERVER_PREVIEW_EXPIRED" }
                    throw IllegalStateException("ACCOUNT_PREVIOUS_SERVER_UNAVAILABLE", failure)
                }
                if (serverChange == null) throw IllegalStateException("ACCOUNT_EXIT_UNAVAILABLE", failure)
                throw IllegalStateException("ACCOUNT_SERVER_LOGOUT_UNCONFIRMED", failure)
            }
            verifyChallenge(challenge, document, binding.serverInstanceId, binding.identityEpoch, binding.identityThumbprintSha256,
                origin, requireNotNull(current.streamBaseUrl), "REAUTH")
            signed(unlocked, "reauth", challenge).toString()
        }
        require(pairing.performConfirmedLifecycle(action, operation, authorization, otherDevice, serverChange)) {
            val latest = settings.settings.first()
            when {
                serverChange == null && action == RuntimeLifecycleAction.LOGOUT_CURRENT &&
                    pairing.canDeferSignOut(latest) -> "ACCOUNT_SIGN_OUT_SERVER_UNAVAILABLE"
                serverChange == null -> "ACCOUNT_EXIT_UNAVAILABLE"
                pairing.canSwitchWithoutLogout(serverChange, latest) -> "ACCOUNT_PREVIOUS_SERVER_UNAVAILABLE"
                pairing.state.value.lastUnknownLifecycle?.operationId == operation -> "ACCOUNT_SERVER_LOGOUT_UNCONFIRMED"
                else -> "ACCOUNT_EXIT_UNAVAILABLE"
            }
        }
        mutableState.value = mutableState.value.copy(serverCopyReady = false)
        refreshState()
    }

    /** Close this installation and retain the saved identity and its data for a later sign-in. */
    suspend fun signOut(): Boolean = command {
        require(gate.reserve(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) { "FIRST_BIND_CEREMONY_BUSY" }
        try {
            require(!credentials.hasPortableAccountPendingEnrollment() &&
                !credentials.hasPublicAccessPendingRegistration() && !credentials.hasSelfDevicePairingPendingRecipient() &&
                !credentials.hasAccountRecoveryPendingRecipient()) { "ACCOUNT_CONNECTION_OUTCOME_PENDING" }
            val current = settings.settings.first()
            val owner = store.ownership()
            if (current.activeServerProfileId != null && owner != null) {
                beforeDisconnect(current.activeServerProfileId, owner)
            }
            check(pairing.signOutOnDevice(current.activeServerProfileId, current.m5Binding?.bindingCommitId)) {
                "ACCOUNT_CONTEXT_CHANGED"
            }
        } finally {
            gate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
        }
    }

    suspend fun removeEmptyLocalAccount(login: String, password: CharArray): Boolean = command {
        store.removeEmptyLocalAccount(login, password)
        pairing.cancel()
        refreshState()
    }

    suspend fun signInLocal(login: String, password: CharArray): Boolean = command {
        credentials.requireNoPortableEnrollment()
        require(store.verify(login, password)) { "ACCOUNT_AUTHENTICATION_FAILED" }
        settings.mutate { it.copy(accountSignedOut = false) }
        refreshState()
    }

    /** File/code recovery rotates the selected server's root; it never merely rewraps the old key. */
    suspend fun recover(login: String, recoveryCode: CharArray, recoveryFile: ByteArray?, password: CharArray): Boolean = command {
        require(PortableAccountCrypto.validPassword(password)) { "ACCOUNT_PASSWORD_INVALID" }
        require(!credentials.hasPortableAccountPendingEnrollment()) { "ACCOUNT_CONNECTION_OUTCOME_PENDING" }
        val current = settings.settings.first()
        val trusted = (pairing.state.value.pairing as? PairingState.AwaitingTrust)?.snapshot
        val binding = current.m5Binding
        if (binding == null && (store.canRotateOffline() || trusted == null || !pairing.state.value.trustConfirmed)) {
            recoverOffline(login, recoveryCode, recoveryFile, password)
            refreshState()
            return@command
        }
        require(binding != null || trusted != null && pairing.state.value.trustConfirmed) { "ACCOUNT_SERVER_TRUST_REQUIRED" }
        val origin = if (binding != null) requireNotNull(current.serverBaseUrl) else requireNotNull(trusted).apiOrigin
        val stream = if (binding != null) requireNotNull(current.streamBaseUrl) else requireNotNull(trusted).streamOrigin
        val serverId = binding?.serverInstanceId ?: requireNotNull(trusted).expectedServerInstanceId
        val epoch = binding?.identityEpoch ?: requireNotNull(trusted).expectedIdentityEpoch
        val thumb = binding?.identityThumbprintSha256 ?: requireNotNull(trusted).expectedIdentityThumbprintSha256
        val transport = port(origin)
        val file = recoveryFile?.let(PortableRecoveryFile::parse)
        try {
            val response = if (file != null) transport.request("/portable-accounts/rotation-challenge", accountOnly(file.document))
                else transport.request("/portable-accounts/login-challenge", buildJsonObject { put("public_id", requireNotNull(normalizeSocialPublicId(login))) })
            val old = PortableAccountDocument.parse(canonicalAccountRequest(response["account"]!!.jsonObject))
            verifyChallenge(response, old, serverId, epoch, thumb, origin, stream, if (file != null) "ROTATE" else "LOGIN")
            require(file == null || file.document.fields == old.fields) { "ACCOUNT_RECOVERY_INVALID" }
            val local = store.read()
            require(local == null || local.accountId == old.accountId && local.keyThumbprint == old.keyThumbprint) { "ACCOUNT_IDENTITY_CONFLICT" }
            require(current.activeUserId == null || current.activeUserId.value == old.accountId) { "ACCOUNT_IDENTITY_CONFLICT" }
            val code = file?.code?.copyOf() ?: PortableRecoveryFile.decodeCode(recoveryCode)
            try {
                PortableAccountCrypto.recover(old, code).use { unlocked ->
                    val challenge = if (file != null) response else transport.request("/portable-accounts/rotation-challenge", accountOnly(old))
                    verifyChallenge(challenge, old, serverId, epoch, thumb, origin, stream, "ROTATE")
                    PortableAccountCrypto.rotate(unlocked, password).use { replacement ->
                        val source = file ?: recoveryFileOf(old, code)
                        try {
                            val recovery = store.buildRotatedRecovery(source, replacement)
                            try {
                                PortableAccountCrypto.unlock(replacement.document, password).use { next ->
                                    persistAndRotate(unlocked, next, challenge, recovery, current)
                                }
                            } finally { recovery.fill(0) }
                        } finally { if (file == null) source.close() }
                    }
                }
            } finally { code.fill(0) }
        } finally { file?.close() }
        refreshState()
    }

    private suspend fun recoverOffline(login: String, code: CharArray, bytes: ByteArray?, password: CharArray) {
        val file = bytes?.let(PortableRecoveryFile::parse)
        try {
            val old = file?.document ?: store.read() ?: error("ACCOUNT_SERVER_TRUST_REQUIRED")
            require(file != null || old.publicId == normalizeSocialPublicId(login)) { "ACCOUNT_AUTHENTICATION_FAILED" }
            val material = file?.code?.copyOf() ?: PortableRecoveryFile.decodeCode(code)
            try {
                PortableAccountCrypto.recover(old, material).use { unlocked ->
                    PortableAccountCrypto.rotate(unlocked, password).use { next ->
                        val source = file ?: recoveryFileOf(old, material)
                        val ownsDiscovery = gate.isReservedBy(FirstBindCeremonyOwner.M5)
                        try {
                            require(gate.reserve(FirstBindCeremonyOwner.PORTABLE_ACCOUNT) ||
                                gate.transfer(FirstBindCeremonyOwner.M5, FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) { "FIRST_BIND_CEREMONY_BUSY" }
                            try { store.offlineRotate(old, next, source) }
                            finally {
                                if (ownsDiscovery) gate.transfer(FirstBindCeremonyOwner.PORTABLE_ACCOUNT, FirstBindCeremonyOwner.M5)
                                else gate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
                            }
                        } finally { if (file == null) source.close() }
                    }
                }
            } finally { material.fill(0) }
        } finally { file?.close() }
    }

    private fun recoveryFileOf(document: PortableAccountDocument, code: ByteArray): PortableRecoveryFile {
        val bytes = PortableRecoveryFile.encode(document, code)
        return try { PortableRecoveryFile.parse(bytes) } finally { bytes.fill(0) }
    }

    private suspend fun persistAndRotate(previous: UnlockedPortableAccount, replacement: UnlockedPortableAccount,
        challenge: JsonObject, recovery: ByteArray?, current: NonSecretSettings) {
        val request = JsonObject(challenge + ("replacement_account" to replacement.document.fields))
        val authorization = JsonObject(signed(previous, "rotate", request) +
            ("replacement_proof" to signed(replacement, "rotate", request).getValue("proof")))
        val ownership = store.ownership()
        store.read()?.let { store.markServerEnrollmentAttempted(it) }
        val pending = buildJsonObject {
            put("kind", "rotation"); put("request", authorization)
            recovery?.let { put("recovery", it.toString(Charsets.UTF_8)) }
            put("ownership_since_ms", ownership?.standaloneSinceMs ?: System.currentTimeMillis())
            current.activeServerProfileId?.let { put("previous_profile", it.value) }
            current.m5Binding?.let { put("previous_commit", it.bindingCommitId) }
        }
        BindingAuthorityWriteGate.serialized {
            val latest = settings.settings.first()
            require(latest.activeServerProfileId == current.activeServerProfileId && latest.m5Binding?.bindingCommitId == current.m5Binding?.bindingCommitId)
            require(!credentials.hasPortableAccountPendingEnrollment())
            require(pairing.preparePortableRotation(previous.document.accountId)) { "FIRST_BIND_CEREMONY_BUSY" }
            try { savePending(pending) }
            catch (failure: Exception) {
                withContext(NonCancellable) {
                    if (!credentials.hasPortableAccountPendingEnrollment()) {
                        if (current.m5Binding != null) gate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
                        else gate.transfer(FirstBindCeremonyOwner.PORTABLE_ACCOUNT, FirstBindCeremonyOwner.M5)
                    }
                }
                throw failure
            }
        }
        finishRotation(pending)
    }

    private suspend fun finishRotation(pending: JsonObject) {
        val authorization = pending["request"]!!.jsonObject
        val request = authorization["request"]!!.jsonObject
        val challenge = request["challenge"]!!.jsonObject
        val old = PortableAccountDocument.parse(canonicalAccountRequest(request["account"]!!.jsonObject))
        val replacement = PortableAccountDocument.parse(canonicalAccountRequest(request["replacement_account"]!!.jsonObject))
        val origin = challenge.string("api_origin")
        val discovery = when (val result = pairingPort.discovery(origin)) {
            is PairingNetworkResult.Success -> result.value
            is PairingNetworkResult.Failure -> error("ACCOUNT_SERVER_UNAVAILABLE")
        }
        require(discovery.apiOrigin == origin && discovery.streamOrigin == challenge.string("stream_origin") &&
            discovery.identity.serverInstanceId == challenge.string("server_instance_id") &&
            discovery.identity.identityEpoch == challenge.number("identity_epoch") &&
            hash(discovery.identityPublicKeySpki) == challenge.string("identity_thumbprint_sha256")) { "ACCOUNT_SERVER_IDENTITY_CHANGED" }
        require(pairing.preparePortableRotation(old.accountId, recovering = true)) { "FIRST_BIND_CEREMONY_BUSY" }
        val previousProfile = (pending["previous_profile"] as? JsonPrimitive)?.content?.let(::ServerProfileId)
        val previousCommit = (pending["previous_commit"] as? JsonPrimitive)?.content
        val ownership = store.ownership() ?: PortableAccountOwnership(old.accountId,
            (pending["ownership_since_ms"] as? JsonPrimitive)?.longOrNull ?: System.currentTimeMillis())
        if (previousProfile != null) beforeDisconnect(previousProfile, ownership)
        val result = try { port(origin).request("/portable-accounts/complete", authorization) }
        catch (failure: PortableAccountServerException) {
            if (failure.code == "account_challenge_expired") {
                credentials.clear(CredentialJournalSlots.portableEnrollment)
                require(pairing.releaseExpiredPortableRotation(old.accountId)) { "ACCOUNT_CONTEXT_CHANGED" }
            }
            throw failure
        }
        require(result.string("account_id") == old.accountId && result["rotated"] == JsonPrimitive(true) &&
            result["account"] == replacement.fields && result.number("revision") > 0) { "ACCOUNT_RESPONSE_INVALID" }
        val recovery = (pending["recovery"] as? JsonPrimitive)?.content?.toByteArray(Charsets.UTF_8)
        try { store.commitRotation(old, replacement, recovery, importedSinceMs = ownership.standaloneSinceMs) }
        finally { recovery?.fill(0) }
        if (previousProfile != null) require(pairing.detachAfterPortableRootRotation(old.accountId, previousProfile, requireNotNull(previousCommit))) {
            "ACCOUNT_CONTEXT_CHANGED"
        }
        credentials.clear(CredentialJournalSlots.portableEnrollment)
        if (previousProfile == null) require(pairing.finishPortableRotationGate(old.accountId)) { "ACCOUNT_CONTEXT_CHANGED" }
        else gate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
        mutableState.value = mutableState.value.copy(serverCopyReady = false)
    }

    private suspend fun finish(pending: JsonObject) {
        val authorization = pending["request"]!!.jsonObject
        val request = authorization["request"]!!.jsonObject
        val document = PortableAccountDocument.parse(canonicalAccountRequest(request["account"]!!.jsonObject))
        val snapshot = snapshot(pending, request, document)
        val creating = "registration_recovery" in pending
        val result = try { port(snapshot.apiOrigin).request("/portable-accounts/complete", authorization) }
        catch (failure: PortableAccountServerException) {
            val rejected = failure.code in setOf("public_id_unavailable", "account_limit_reached")
            val terminal = rejected || failure.code in setOf("account_device_limit_reached", "registration_closed",
                "account_challenge_expired", "account_receipt_expired")
            if (terminal && failure.status in 400..499 && !failure.status.isUnavailableStatus()) {
                // Only a definitively rejected fresh registration owns a disposable root.
                // Expiry can follow a lost success. A later attempt always uses the retained root.
                val discardFresh = creating && rejected
                BindingAuthorityWriteGate.serialized {
                    require(readPending() == pending) { "ACCOUNT_CONTEXT_CHANGED" }
                    if (discardFresh) {
                        store.discardRejectedRegistrationLocked(document)
                    } else if (request.getValue("challenge").jsonObject.string("purpose") == "REGISTER") {
                        // An existing root can also have started an explicit first-run registration.
                        val current = settings.settings.first()
                        if (creating || (!current.accountSignedOut && current.onboardingRevision < CURRENT_ONBOARDING_REVISION &&
                                current.onboardingRegistrationOrigin == null)) {
                            store.retainRegistrationLocked(document, snapshot.apiOrigin)
                        }
                    }
                    credentials.clear(CredentialJournalSlots.portableEnrollment)
                }
                require(pairing.releaseExpiredPortableEnrollment(snapshot)) { "ACCOUNT_CONTEXT_CHANGED" }
                if (discardFresh && pending.string("alias") == "autplay-portable-device-${document.accountId}") {
                    runCatching { keys.delete(pending.string("alias")) }
                }
                refreshState()
            }
            throw failure
        }
        require(result.string("account_id") == document.accountId && result.string("binding_commit_id") == snapshot.bindingCommitId &&
            result.string("session_id") == result.string("session_family_id") && result.number("generation") == 0L)
        val device = DeviceId(result.string("device_id"))
        if (creating) {
            require(readPending() == pending) { "ACCOUNT_CONTEXT_CHANGED" }
            require(store.recoverIdentity()?.fields == document.fields) { "ACCOUNT_CONTEXT_CHANGED" }
        }
        val spki = Base64.getDecoder().decode(pending.string("identity_spki"))
        val session = EnrollmentSession(device, result.string("session_id"), result.string("session_family_id"), 0,
            result.string("access_token").toByteArray(Charsets.UTF_8), pending.string("refresh").toByteArray(Charsets.US_ASCII))
        require(pairing.completePortableEnrollment(
            snapshot.copy(expectedDeviceId = device), pending.string("alias"), session, spki,
            verifyEnrollmentLocked = { require(readPending() == pending) { "ACCOUNT_CONTEXT_CHANGED" } },
            finishEnrollmentLocked = ::finishEnrollmentLocked,
        )) { "ACCOUNT_BINDING_SAVE_FAILED" }
        mutableState.value = mutableState.value.copy(serverCopyReady = true)
    }

    private suspend fun finishEnrollmentLocked(current: NonSecretSettings) {
        DeferredLogout.discardSuperseded(deferredLogouts, credentials, current)
        credentials.clear(CredentialJournalSlots.portableEnrollment)
    }

    private fun snapshot(pending: JsonObject, request: JsonObject, document: PortableAccountDocument): PairingFlowSnapshot {
        val challenge = request["challenge"]!!.jsonObject
        return PairingFlowSnapshot(generationId = pending.string("generation_id"), apiOrigin = challenge.string("api_origin"),
            streamOrigin = challenge.string("stream_origin"), serverProfileId = ServerProfileId(pending.string("profile_id")),
            expectedServerInstanceId = challenge.string("server_instance_id"), expectedIdentityEpoch = challenge.number("identity_epoch"),
            expectedIdentityThumbprintSha256 = challenge.string("identity_thumbprint_sha256"), expectedUserId = UserId(document.accountId),
            expectedDeviceId = null, deviceKeyThumbprintSha256 = keys.publicKeyThumbprintSha256(pending.string("alias")),
            operationId = null, bindingCommitId = request.string("binding_commit_id"))
    }

    private suspend fun command(waitForLock: Boolean = false, block: suspend () -> Unit): Boolean = withContext(Dispatchers.IO) {
        // Startup also refreshes the account card. A pending journal must be read after that
        // refresh, while ordinary button presses must still reject overlapping commands.
        if (!commands.tryLock()) {
            if (!waitForLock || mutableState.value.busy) return@withContext false
            commands.lock()
        }
        mutableState.value = mutableState.value.copy(busy = true, error = null)
        try { block(); true }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) {
            val code = error.message.orEmpty().uppercase(java.util.Locale.ROOT)
            mutableState.value = mutableState.value.copy(error = code.takeIf { Regex("[A-Z][A-Z0-9_]{1,80}").matches(it) } ?: "ACCOUNT_OPERATION_FAILED")
            false
        } finally {
            try {
                withContext(NonCancellable) { publishEnrollmentState() }
            } finally {
                mutableState.value = mutableState.value.copy(busy = false)
                commands.unlock()
            }
        }
    }

    private fun JsonObject.connection(): PendingAccountConnection {
        val request = getValue("request").jsonObject.getValue("request").jsonObject
        val document = PortableAccountDocument.parse(canonicalAccountRequest(request.getValue("account").jsonObject))
        return PendingAccountConnection(request.getValue("challenge").jsonObject.string("api_origin"),
            document.publicId, (request["binding_commit_id"] as? JsonPrimitive)?.content)
    }

    private suspend fun publishEnrollmentState() {
        // A malformed journal still blocks every new enrollment.
        val bytes = credentials.read(CredentialJournalSlots.portableEnrollment)
        val target = bytes?.let {
            try { decodePending(it).connection() } catch (_: Exception) { null }
            finally { it.fill(0) }
        }
        mutableState.value = mutableState.value.copy(pendingEnrollment = bytes != null, pendingConnection = target)
    }

    private suspend fun savePending(pending: JsonObject) {
        val encoded = SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("portable-enrollment", null, 0,
            portableAccountPendingCommand = pending.toString()))
        try { credentials.write(CredentialJournalSlots.portableEnrollment, encoded) } finally { encoded.fill(0) }
    }
    private suspend fun readPending(): JsonObject? {
        val bytes = credentials.read(CredentialJournalSlots.portableEnrollment) ?: return null
        return try { decodePending(bytes) }
        finally { bytes.fill(0) }
    }
    private fun decodePending(bytes: ByteArray): JsonObject =
        Json.parseToJsonElement(requireNotNull(SessionCredentialEnvelopeCodec.decode(bytes).portableAccountPendingCommand)).jsonObject
}

suspend fun CredentialStore.hasPortableAccountPendingEnrollment(): Boolean {
    val bytes = read(CredentialJournalSlots.portableEnrollment) ?: return false
    bytes.fill(0)
    return true
}

internal fun accountOnly(document: PortableAccountDocument): JsonObject = buildJsonObject { put("account", document.fields) }
internal fun signed(account: UnlockedPortableAccount, purpose: String, request: JsonObject): JsonObject {
    val bytes = canonicalAccountRequest(request)
    val proof = try { account.sign(purpose, bytes) } finally { bytes.fill(0) }
    return try { buildJsonObject { put("request", request); put("proof", Base64.getEncoder().encodeToString(proof)) } } finally { proof.fill(0) }
}
internal fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
internal fun JsonObject.string(name: String): String = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("ACCOUNT_RESPONSE_INVALID")
internal fun JsonObject.number(name: String): Long = (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: error("ACCOUNT_RESPONSE_INVALID")

internal fun verifyChallenge(response: JsonObject, document: PortableAccountDocument, serverId: String, epoch: Long,
    thumbprint: String, apiOrigin: String, streamOrigin: String, purpose: String) {
    require(response.keys == setOf("challenge", "account") && response["account"] == document.fields)
    val challenge = response["challenge"]!!.jsonObject
    require(challenge.string("account_id") == document.accountId && challenge.string("purpose") == purpose &&
        challenge.string("server_instance_id") == serverId && challenge.number("identity_epoch") == epoch &&
        challenge.string("identity_thumbprint_sha256") == thumbprint && challenge.string("api_origin") == apiOrigin &&
        challenge.string("stream_origin") == streamOrigin && challenge.string("document_sha256") == hash(document.encode())) { "ACCOUNT_SERVER_IDENTITY_CHANGED" }
    // Sona v1 can return a numeric UTC offset, which Instant.parse rejects on older Android versions.
    val expiry = OffsetDateTime.parse(challenge.string("expires_at")).toInstant()
    val now = Instant.now()
    require(expiry.isAfter(now) && expiry.isBefore(now.plusSeconds(180))) { "ACCOUNT_CHALLENGE_EXPIRED" }
}
