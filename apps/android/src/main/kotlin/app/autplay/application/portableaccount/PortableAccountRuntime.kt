package app.autplay.application.portableaccount

import app.autplay.application.profilepairing.*
import app.autplay.application.accountrecovery.hasAccountRecoveryPendingRecipient
import app.autplay.application.selfpairing.hasSelfDevicePairingPendingRecipient
import app.autplay.application.social.normalizeSocialPublicId
import app.autplay.data.security.*
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.VerifiedProfileLogin
import app.autplay.data.settings.currentProfileLogin
import app.autplay.data.settings.profileBindingKey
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
    val offlineRecoveryAllowed: Boolean = false, val refreshing: Boolean = false, val pendingConnection: PendingAccountConnection? = null,
    val pendingRotation: PendingAccountRotation? = null,
    val profileFailure: ProfileLoadFailure? = null, internal val profileContext: String? = null,
    internal val verifiedLogin: String? = null) {
    /** A cached name never authorizes password setup, server changes or recovery export. */
    val displayPublicId: String? get() = publicId ?: serverPublicId ?: verifiedLogin
}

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
    @Volatile private var profileRevision = 0L
    val state = mutableState.asStateFlow()

    /** Startup route selection only. No discovery, request replay, identity publication or session restore. */
    suspend fun inspectPending(): PortableAccountStatus = withContext(Dispatchers.IO) {
        commands.withLock {
            publishEnrollmentState()
            mutableState.value
        }
    }

    suspend fun refresh() {
        val revision = profileRevision
        commands.withLock {
            // A concurrent read (including the final read after enrollment) already fulfilled this request.
            if (revision != profileRevision && mutableState.value.profileContext == settings.settings.first().profileContextKey()) {
                return@withLock
            }
            mutableState.value = mutableState.value.copy(refreshing = true)
            try {
                refreshState()
                publishEnrollmentState()
            }
            finally { mutableState.value = mutableState.value.copy(refreshing = false) }
        }
    }

    /** Only the read-only GET is retried. A new verification timestamp is not a reconnection. */
    internal suspend fun retryIncompleteProfile(online: Flow<Boolean>) {
        combine(online, pairing.state, state) { available, connection, account ->
            val connected = connection.pairing as? PairingState.Connected
            if (!available || connected == null || account.pendingEnrollment ||
                account.profileFailure != ProfileLoadFailure.TEMPORARY) null
            else connected.snapshot.bindingCommitId
        }.distinctUntilChanged().collectLatest { commit ->
            if (commit == null) return@collectLatest
            for (backoff in listOf(750L, 3_000L)) {
                delay(backoff)
                val latest = settings.settings.first()
                if (latest.m5Binding?.bindingCommitId != commit || latest.profileBindingKey() != state.value.profileContext ||
                    state.value.profileFailure != ProfileLoadFailure.TEMPORARY) break
                refresh()
            }
        }
    }

    private suspend fun refreshState() {
        val document = store.recoverIdentity()
        val current = settings.settings.first()
        val key = current.profileBindingKey()
        val pending = credentials.hasPortableAccountPendingEnrollment()
        val local = document?.takeIf { it.accountId == current.portableAccountId &&
            it.keyThumbprint == current.portableAccountKeyThumbprint && (current.activeServerProfileId == null || key != null) }
        val initial = mutableState.value.forSettings(current).copy(
            publicId = local?.publicId?.takeUnless { current.accountSignedOut },
            recoveryUnsaved = local != null && store.hasUnsavedRecovery(),
            offlineRecoveryAllowed = local != null && store.canRotateOffline())
        if (pending || key == null) {
            if (!publishProfile(current, initial.copy(serverCopyReady = false, serverPublicId = null))) return
        } else {
            if (!publishProfile(current, initial)) return
            val result = try {
                readCurrentProfile(current, key, initial)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                initial.copy(serverCopyReady = false, serverPublicId = null, profileFailure = failure.profileLoadFailure())
            }
            if (!publishProfile(current, result)) return
        }
        profileRevision++
    }

    private suspend fun publishProfile(expected: NonSecretSettings, value: PortableAccountStatus): Boolean =
        BindingAuthorityWriteGate.serialized {
            val latest = settings.settings.first()
            val matches = latest.profileContextKey() == expected.profileContextKey()
            mutableState.value = if (matches) value else mutableState.value.forSettings(latest)
            matches
        }

    private suspend fun readCurrentProfile(current: NonSecretSettings, key: String, initial: PortableAccountStatus): PortableAccountStatus {
        val profile = requireNotNull(current.activeServerProfileId)
        val response = port(requireNotNull(current.serverBaseUrl)).request("/portable-accounts/current", null, profile) {
            // A late rejection from the old session must not rotate a newly bound session.
            require(settings.settings.first().profileBindingKey() == key) { "ACCOUNT_CONTEXT_CHANGED" }
        }
        val remote = response.currentProfile(requireNotNull(current.activeUserId).value, initial.publicId ?: current.currentProfileLogin()?.publicId)
        val passport = remote.passport
        if (passport != null) {
            store.adoptFromAuthenticatedBinding(passport, profile, requireNotNull(current.m5Binding).bindingCommitId, key)
        } else {
            BindingAuthorityWriteGate.serialized {
                require(!credentials.hasPortableAccountPendingEnrollment()) { "ACCOUNT_CONNECTION_OUTCOME_PENDING" }
                settings.mutate { latest ->
                    require(latest.profileBindingKey() == key) { "ACCOUNT_CONTEXT_CHANGED" }
                    latest.copy(verifiedProfileLogin = VerifiedProfileLogin(remote.publicId, key))
                }
            }
        }
        return initial.copy(serverCopyReady = passport != null, serverPublicId = remote.publicId,
            publicId = passport?.publicId ?: initial.publicId, verifiedLogin = remote.publicId,
            recoveryUnsaved = if (passport == null) initial.recoveryUnsaved else store.hasUnsavedRecovery(),
            profileFailure = null)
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

    internal enum class Enrollment { SIGN_IN, CONNECT_LOCAL, REGISTER_NEW, REGISTER_PROFILE }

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

    suspend fun registerProfile(login: String, password: CharArray): Boolean =
        enroll(login, password, Enrollment.REGISTER_PROFILE)

    private suspend fun enroll(login: String, password: CharArray, mode: Enrollment): Boolean = command {
        require(!credentials.hasPortableAccountPendingEnrollment()) { "ACCOUNT_CONNECTION_OUTCOME_PENDING" }
        val current = settings.settings.first()
        val publicId = requireNotNull(normalizeSocialPublicId(login)) { "PUBLIC_ID_INVALID" }
        val upgrading = mode == Enrollment.REGISTER_PROFILE
        val creating = mode == Enrollment.REGISTER_NEW || upgrading
        if (creating) {
            require(PortableAccountCrypto.validPassword(password)) { "ACCOUNT_PASSWORD_INVALID" }
            if (upgrading) store.requireUnclaimedProfile(publicId) else requireFreshInstallation(current)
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
                        persistAndRotate(previous, successor, challenge, null, current, snapshot)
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
                    // These fields live only in the encrypted journal, outside the signed wire request.
                    if (creating) put("registration_recovery", requireNotNull(newRecovery))
                    if (upgrading) put("registration_profile", publicId)
                }
                if (!creating) store.markServerEnrollmentAttempted(document)
                BindingAuthorityWriteGate.serialized {
                    val latest = settings.settings.first()
                    require(latest.activeServerProfileId == null)
                    require(!credentials.hasPortableAccountPendingEnrollment())
                    if (upgrading) store.requireUnclaimedProfile(publicId)
                    else if (creating) requireFreshInstallation(latest)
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
        require(pending?.isRotation() != true) { "ACCOUNT_ROTATION_PENDING" }
        val target = pending?.connection()
        if (expected != null) require(target == expected) { "ACCOUNT_CONTEXT_CHANGED" }
        if (pending == null) return@command
        mutableState.value = mutableState.value.copy(pendingEnrollment = true, pendingConnection = target)
        val creating = "registration_recovery" in pending
        if (!creating) store.recoverIdentity()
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
        if ("registration_profile" in pending) require(creating &&
            pending.string("registration_profile") == document.publicId && current.pendingPublicId == document.publicId) {
            "ACCOUNT_CONTEXT_CHANGED"
        }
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
            mutableState.value = mutableState.value.forSettings(settings.settings.first())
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
        val document = requireNotNull(store.read()) { "ACCOUNT_SECRET_UNAVAILABLE" }
        require(store.verifyDocument(document, login, password)) { "ACCOUNT_AUTHENTICATION_FAILED" }
        BindingAuthorityWriteGate.serialized {
            credentials.requireNoPortableEnrollment()
            require(store.read()?.fields == document.fields) { "ACCOUNT_CONTEXT_CHANGED" }
            settings.mutate { current ->
                require(current.activeServerProfileId == null && current.m5Binding == null &&
                    current.portableAccountId == document.accountId && current.portableAccountKeyThumbprint == document.keyThumbprint &&
                    current.pendingPublicId == document.publicId) { "ACCOUNT_CONTEXT_CHANGED" }
                if (current.accountSignedOut) current.copy(accountSignedOut = false,
                    onboardingRevision = maxOf(current.onboardingRevision, CURRENT_ONBOARDING_REVISION),
                    onboardingRegistrationOrigin = null) else current
            }
        }
        refreshState()
    }

    internal suspend fun reviewRestoreServer(origin: String): PairingFlowSnapshot? =
        pairing.reviewPortableRotationServer(origin)

    internal fun leaveRestoreServer() = pairing.leaveSignInDiscovery()

    internal suspend fun acknowledgeRecoveryCopy(saved: ByteArray) = commands.withLock {
        store.acknowledgeRecoveryExport(saved)
        mutableState.value = mutableState.value.copy(recoveryUnsaved = false)
    }

    internal fun confirmRestoreServer(snapshot: PairingFlowSnapshot): Boolean {
        if ((pairing.state.value.pairing as? PairingState.AwaitingTrust)?.snapshot != snapshot) return false
        pairing.confirmTrust()
        return trustedSnapshot() == snapshot
    }

    private fun trustedSnapshot(): PairingFlowSnapshot? = pairing.state.value.let { state ->
        (state.pairing as? PairingState.AwaitingTrust)?.snapshot?.takeIf { state.trustConfirmed }
    }

    /** Existing callers may use a confirmed discovery, but never silently downgrade an attempted connection. */
    suspend fun recover(login: String, recoveryCode: CharArray, recoveryFile: ByteArray?, password: CharArray): Boolean =
        recover(login, recoveryCode, recoveryFile, password, destination = null)

    internal suspend fun recover(login: String, recoveryCode: CharArray, recoveryFile: ByteArray?, password: CharArray,
        destination: RestoreDestination?): Boolean = command {
        require(PortableAccountCrypto.validPassword(password)) { "ACCOUNT_PASSWORD_INVALID" }
        credentials.requireNoPortableEnrollment()
        val current = settings.settings.first()
        val local = store.read()
        val file = recoveryFile?.let(::parseRestoreFile)
        try {
            val publicId = file?.document?.publicId ?: requireNotNull(normalizeSocialPublicId(login)) { "PUBLIC_ID_INVALID" }
            require((login.isBlank() || normalizeSocialPublicId(login) == publicId) &&
                (local == null || local.publicId == publicId) && (current.pendingPublicId == null || current.pendingPublicId == publicId)) {
                "ACCOUNT_IDENTITY_CONFLICT"
            }
            file?.let { current.requireRestoreOwner(it.document, local) }
            val binding = current.m5Binding
            val trusted = trustedSnapshot()
            val selected = destination ?: when {
                binding != null -> RestoreDestination.Bound(requireNotNull(current.serverBaseUrl), binding.bindingCommitId)
                trusted != null -> RestoreDestination.Server(trusted)
                pairing.state.value.pairing is PairingState.NotConnected ||
                    pairing.state.value.pairing is PairingState.Cancelled -> RestoreDestination.Local
                else -> error("ACCOUNT_SERVER_TRUST_REQUIRED")
            }
            val old = when (selected) {
                RestoreDestination.Local -> {
                    require(current.activeServerProfileId == null && binding == null &&
                        (local == null || store.canRotateOffline())) { "ACCOUNT_SERVER_ROTATION_REQUIRED" }
                    file?.document ?: local ?: error("ACCOUNT_RECOVERY_DOCUMENT_REQUIRED")
                }
                is RestoreDestination.Bound -> {
                    require(binding != null && current.activeServerProfileId != null && !current.accountSignedOut &&
                        current.serverBaseUrl == selected.origin && binding.bindingCommitId == selected.commit) {
                        "ACCOUNT_CONTEXT_CHANGED"
                    }
                    null
                }
                is RestoreDestination.Server -> {
                    require(binding == null && current.activeServerProfileId == null && selected.snapshot == trusted) {
                        "ACCOUNT_SERVER_TRUST_REQUIRED"
                    }
                    null
                }
            }
            val origin = when (selected) {
                RestoreDestination.Local -> null
                is RestoreDestination.Bound -> selected.origin
                is RestoreDestination.Server -> selected.snapshot.apiOrigin
            }
            val transport = origin?.let(port)
            val code = file?.code?.copyOf() ?: decodeRestoreCode(recoveryCode)
            try {
                val previous = old ?: file?.document ?: run {
                    val response = requireNotNull(transport).request("/portable-accounts/login-challenge",
                        buildJsonObject { put("public_id", publicId) })
                    val fields = response["account"] as? JsonObject ?: error("ACCOUNT_RECOVERY_DOCUMENT_REQUIRED")
                    val remote = PortableAccountDocument.parse(canonicalAccountRequest(fields))
                    verifyRestoreChallenge(response, remote, current, trusted, "LOGIN")
                    remote
                }
                require(previous.publicId == publicId) { "ACCOUNT_IDENTITY_CONFLICT" }
                current.requireRestoreOwner(previous, local)
                val unlocked = try { PortableAccountCrypto.recover(previous, code) }
                catch (_: IllegalArgumentException) { error("ACCOUNT_RECOVERY_CODE_INVALID") }
                unlocked.use {
                    val challenge = transport?.request("/portable-accounts/rotation-challenge", accountOnly(previous))
                    if (challenge != null) verifyRestoreChallenge(challenge, previous, current, trusted, "ROTATE")
                    PortableAccountCrypto.rotate(unlocked, password).use { next ->
                        val source = file ?: PortableRecoveryFile.create(previous, code)
                        try {
                            if (challenge == null) {
                                require(gate.reserve(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) { "FIRST_BIND_CEREMONY_BUSY" }
                                try { withContext(NonCancellable) { store.offlineRotate(previous, next, source) } }
                                finally { gate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT) }
                            } else {
                                val recovery = store.buildRotatedRecovery(source, next)
                                try {
                                    PortableAccountCrypto.unlock(next.document, password).use { replacement ->
                                        persistAndRotate(unlocked, replacement, challenge, recovery, current, trusted)
                                    }
                                } finally { recovery.fill(0) }
                            }
                        } finally { if (file == null) source.close() }
                    }
                }
            } finally { code.fill(0) }
        } finally { file?.close() }
        refreshState()
    }

    private fun verifyRestoreChallenge(response: JsonObject, document: PortableAccountDocument, current: NonSecretSettings,
        trusted: PairingFlowSnapshot?, purpose: String) {
        require(response["account"] == document.fields) { "ACCOUNT_IDENTITY_CONFLICT" }
        val binding = current.m5Binding
        if (binding != null) {
            verifyChallenge(response, document, binding.serverInstanceId, binding.identityEpoch, binding.identityThumbprintSha256,
                requireNotNull(current.serverBaseUrl), requireNotNull(current.streamBaseUrl), purpose)
        } else {
            requireNotNull(trusted) { "ACCOUNT_SERVER_TRUST_REQUIRED" }
            verifyChallenge(response, document, trusted.expectedServerInstanceId, trusted.expectedIdentityEpoch,
                trusted.expectedIdentityThumbprintSha256, trusted.apiOrigin, trusted.streamOrigin, purpose)
        }
    }

    /** Only an explicit retry of the displayed operation may replay a password reset. */
    suspend fun resumeRotation(expected: PendingAccountRotation): Boolean = command {
        val pending = requireNotNull(readPending()) { "ACCOUNT_CONTEXT_CHANGED" }
        require(pending.rotationTarget() == expected) { "ACCOUNT_CONTEXT_CHANGED" }
        finishRotation(pending)
        refreshState()
    }

    private suspend fun persistAndRotate(previous: UnlockedPortableAccount, replacement: UnlockedPortableAccount,
        challenge: JsonObject, recovery: ByteArray?, current: NonSecretSettings, trusted: PairingFlowSnapshot?) {
        val request = JsonObject(challenge + ("replacement_account" to replacement.document.fields))
        val authorization = JsonObject(signed(previous, "rotate", request) +
            ("replacement_proof" to signed(replacement, "rotate", request).getValue("proof")))
        val ownership = store.ownership()
        val pending = buildJsonObject {
            put("kind", "rotation"); put("request", authorization)
            recovery?.let { put("recovery", it.toString(Charsets.UTF_8)) }
            put("ownership_since_ms", ownership?.standaloneSinceMs ?: System.currentTimeMillis())
            put("had_root", ownership != null)
            current.activeServerProfileId?.let { put("previous_profile", it.value) }
            current.m5Binding?.let {
                put("previous_commit", it.bindingCommitId)
                put("previous_family", it.sessionFamilyId)
                put("previous_device", requireNotNull(current.deviceId).value)
            }
        }
        BindingAuthorityWriteGate.serialized {
            val latest = settings.settings.first()
            val server = challenge.getValue("challenge").jsonObject
            require(latest.activeServerProfileId == current.activeServerProfileId &&
                latest.m5Binding?.bindingCommitId == current.m5Binding?.bindingCommitId &&
                latest.accountSignedOut == current.accountSignedOut && latest.activeUserId == current.activeUserId &&
                latest.portableAccountId == current.portableAccountId && latest.pendingPublicId == current.pendingPublicId &&
                latest.portableAccountKeyThumbprint == current.portableAccountKeyThumbprint) { "ACCOUNT_CONTEXT_CHANGED" }
            if (current.m5Binding != null) {
                require(latest.matchesRotationServer(server) && latest.deviceId == current.deviceId &&
                    latest.m5Binding?.sessionFamilyId == current.m5Binding.sessionFamilyId) { "ACCOUNT_SERVER_IDENTITY_CHANGED" }
            } else {
                require(trusted != null && trusted == trustedSnapshot() && trusted.matchesRotationServer(server)) {
                    "ACCOUNT_SERVER_TRUST_REQUIRED"
                }
            }
            credentials.requireNoPortableEnrollment()
            val local = store.read()
            require((local == null) == (ownership == null)) { "ACCOUNT_CONTEXT_CHANGED" }
            latest.requireRestoreOwner(if (recovery == null) replacement.document else previous.document, local)
            require(pairing.preparePortableRotation(previous.document.accountId)) { "FIRST_BIND_CEREMONY_BUSY" }
            try {
                if (local != null) store.markServerEnrollmentAttemptedLocked(local)
                savePending(pending)
            } catch (failure: Exception) {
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
        val target = pending.rotationTarget()
        val authorization = pending.getValue("request").jsonObject
        val request = authorization.getValue("request").jsonObject
        val challenge = request.getValue("challenge").jsonObject
        val old = PortableAccountDocument.parse(canonicalAccountRequest(request.getValue("account").jsonObject))
        val replacement = PortableAccountDocument.parse(canonicalAccountRequest(request.getValue("replacement_account").jsonObject))
        val previousProfile = (pending["previous_profile"] as? JsonPrimitive)?.content?.let(::ServerProfileId)
        val previousCommit = (pending["previous_commit"] as? JsonPrimitive)?.content
        require((previousProfile == null) == (previousCommit == null) && old.accountId == replacement.accountId &&
            old.publicId == replacement.publicId && old.keyThumbprint != replacement.keyThumbprint &&
            challenge.string("account_id") == old.accountId && challenge.string("document_sha256") == hash(old.encode())) {
            "ACCOUNT_CONTEXT_CHANGED"
        }

        // Called only inside the authority gate. A crash may have persisted the new root or even
        // detached the old binding. No other root, session or newer operation may be touched.
        suspend fun verifyLocked(): NonSecretSettings {
            require(readPending() == pending) { "ACCOUNT_CONTEXT_CHANGED" }
            val latest = settings.settings.first()
            val local = store.read()
            val committed = local?.fields == replacement.fields
            if (committed) {
                require((latest.portableAccountId == null || latest.portableAccountId == old.accountId) &&
                    (latest.pendingPublicId == null || latest.pendingPublicId == old.publicId) &&
                    latest.portableAccountKeyThumbprint in setOf(null, old.keyThumbprint, replacement.keyThumbprint)) {
                    "ACCOUNT_CONTEXT_CHANGED"
                }
            } else {
                require(!target.propagation && ("had_root" !in pending || pending["had_root"] == JsonPrimitive(local != null))) {
                    "ACCOUNT_CONTEXT_CHANGED"
                }
                latest.requireRestoreOwner(old, local)
            }
            if (latest.m5Binding != null) {
                require(previousProfile != null && latest.activeServerProfileId == previousProfile &&
                    latest.m5Binding.bindingCommitId == previousCommit && latest.activeUserId?.value == old.accountId &&
                    ("previous_family" !in pending || pending.string("previous_family") == latest.m5Binding.sessionFamilyId) &&
                    ("previous_device" !in pending || pending.string("previous_device") == latest.deviceId?.value) &&
                    latest.matchesRotationServer(challenge)) { "ACCOUNT_CONTEXT_CHANGED" }
            } else {
                require(latest.activeServerProfileId == null && latest.activeUserId == null && latest.deviceId == null &&
                    (previousProfile == null || committed)) { "ACCOUNT_CONTEXT_CHANGED" }
            }
            require(pairing.preparePortableRotation(old.accountId, recovering = true)) { "FIRST_BIND_CEREMONY_BUSY" }
            return latest
        }

        val origin = target.apiOrigin
        val discovery = when (val result = pairingPort.discovery(origin)) {
            is PairingNetworkResult.Success -> result.value
            is PairingNetworkResult.Failure -> error("ACCOUNT_SERVER_UNAVAILABLE")
        }
        require(discovery.expiresAt.isAfter(Instant.now()) && 1 in discovery.supportedApiMajors &&
            discovery.apiOrigin == origin && discovery.streamOrigin == challenge.string("stream_origin") &&
            discovery.identity.serverInstanceId == challenge.string("server_instance_id") &&
            discovery.identity.identityEpoch == challenge.number("identity_epoch") &&
            discovery.identity.identityThumbprintSha256 == challenge.string("identity_thumbprint_sha256") &&
            hash(discovery.identityPublicKeySpki) == challenge.string("identity_thumbprint_sha256")) { "ACCOUNT_SERVER_IDENTITY_CHANGED" }
        val ownership = store.ownership() ?: PortableAccountOwnership(old.accountId,
            (pending["ownership_since_ms"] as? JsonPrimitive)?.longOrNull ?: System.currentTimeMillis())
        BindingAuthorityWriteGate.serialized {
            val current = verifyLocked()
            if (previousProfile != null && current.m5Binding != null) beforeDisconnect(previousProfile, ownership)
        }
        val result = try { port(origin).request("/portable-accounts/complete", authorization) }
        catch (failure: PortableAccountServerException) {
            if (failure.code == "account_challenge_expired" && failure.status in 400..499 && !failure.status.isUnavailableStatus()) {
                withContext(NonCancellable) {
                    BindingAuthorityWriteGate.serialized {
                        verifyLocked()
                        require(target.propagation || store.read()?.fields != replacement.fields) { "ACCOUNT_CONTEXT_CHANGED" }
                        credentials.clear(CredentialJournalSlots.portableEnrollment)
                        require(pairing.releaseExpiredPortableRotationLocked(old.accountId)) { "ACCOUNT_CONTEXT_CHANGED" }
                    }
                }
            }
            throw failure
        }
        require(result.string("account_id") == old.accountId && result["rotated"] == JsonPrimitive(true) &&
            result["account"] == replacement.fields && result.number("revision") > 0) { "ACCOUNT_RESPONSE_INVALID" }
        withContext(NonCancellable) {
            BindingAuthorityWriteGate.serialized {
                verifyLocked()
                val recovery = if (target.propagation) null else pending.string("recovery").toByteArray(Charsets.UTF_8)
                try {
                    store.commitRotationLocked(old, replacement, recovery, everEnrolled = true,
                        importedSinceMs = ownership.standaloneSinceMs, requireSignIn = !target.propagation)
                } finally { recovery?.fill(0) }
                if (previousProfile != null) {
                    require(readPending() == pending && pairing.detachAfterPortableRootRotationLocked(
                        old.accountId, previousProfile, requireNotNull(previousCommit))) { "ACCOUNT_CONTEXT_CHANGED" }
                }
                require(readPending() == pending) { "ACCOUNT_CONTEXT_CHANGED" }
                credentials.clear(CredentialJournalSlots.portableEnrollment)
                require(pairing.finishPortableRotationGateLocked(old.accountId)) { "ACCOUNT_CONTEXT_CHANGED" }
                if (!target.propagation) pairing.leaveSignInDiscovery()
            }
        }
        mutableState.value = mutableState.value.copy(serverCopyReady = false)
    }

    private suspend fun finish(pending: JsonObject) {
        val authorization = pending["request"]!!.jsonObject
        val request = authorization["request"]!!.jsonObject
        val document = PortableAccountDocument.parse(canonicalAccountRequest(request["account"]!!.jsonObject))
        val snapshot = snapshot(pending, request, document)
        val creating = "registration_recovery" in pending
        val upgrading = "registration_profile" in pending
        val result = try { port(snapshot.apiOrigin).request("/portable-accounts/complete", authorization) }
        catch (failure: PortableAccountServerException) {
            val rejected = failure.code in setOf("public_id_unavailable", "account_limit_reached")
            val terminal = rejected || failure.code in setOf("account_device_limit_reached", "registration_closed",
                "account_challenge_expired", "account_receipt_expired")
            if (terminal && failure.status in 400..499 && !failure.status.isUnavailableStatus()) {
                // Legacy logins without a passport can collide only at /complete. A definite
                // collision must leave the original profile free to pair with that login by QR.
                // Expiry can follow a lost success, so it always retains the root.
                val discardFresh = creating && rejected && (!upgrading || failure.code == "public_id_unavailable")
                BindingAuthorityWriteGate.serialized {
                    require(readPending() == pending) { "ACCOUNT_CONTEXT_CHANGED" }
                    if (discardFresh) {
                        if (upgrading) {
                            val current = settings.settings.first()
                            require(current.portableAccountId == null && current.pendingPublicId == document.publicId &&
                                pending.string("registration_profile") == document.publicId) { "ACCOUNT_CONTEXT_CHANGED" }
                        }
                        store.discardRejectedRegistrationLocked(document)
                    } else if (upgrading) {
                        store.retainRegistrationLocked(document, null)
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
        if (upgrading) BindingAuthorityWriteGate.serialized {
            require(readPending() == pending) { "ACCOUNT_CONTEXT_CHANGED" }
            store.retainRegistrationLocked(document, null)
        } else if (creating) {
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
            val code = if (error is java.io.IOException && error.isServerUnreachable()) "ACCOUNT_SERVER_UNAVAILABLE"
                else error.message.orEmpty().uppercase(java.util.Locale.ROOT)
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
        val challenge = request.getValue("challenge").jsonObject
        require("kind" !in this && challenge.string("purpose") in setOf("LOGIN", "REGISTER"))
        return PendingAccountConnection(challenge.string("api_origin"), document.publicId, request.string("binding_commit_id"))
    }

    private suspend fun publishEnrollmentState() {
        // A malformed journal still blocks every new enrollment.
        val bytes = credentials.read(CredentialJournalSlots.portableEnrollment)
        var rotation: PendingAccountRotation? = null
        val target = bytes?.let {
            try {
                val pending = decodePending(it)
                if (pending.isRotation()) {
                    rotation = pending.rotationTarget()
                    null
                } else pending.connection()
            } catch (_: Exception) { null }
            finally { it.fill(0) }
        }
        mutableState.value = mutableState.value.copy(pendingEnrollment = bytes != null, pendingConnection = target, pendingRotation = rotation)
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
}

internal fun decodePending(bytes: ByteArray): JsonObject =
    Json.parseToJsonElement(requireNotNull(SessionCredentialEnvelopeCodec.decode(bytes).portableAccountPendingCommand)).jsonObject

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
