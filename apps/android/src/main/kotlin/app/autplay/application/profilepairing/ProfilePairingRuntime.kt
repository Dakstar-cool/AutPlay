package app.autplay.application.profilepairing

import app.autplay.domain.DeviceId
import app.autplay.application.accountrecovery.hasAccountRecoveryPendingRecipient
import app.autplay.application.accountrecovery.hasAccountDeletionPendingRecipient
import app.autplay.application.accountrecovery.hasOrdinaryAccountRecoveryPendingRecipient

import app.autplay.application.selfpairing.hasSelfDevicePairingPendingRecipient
import app.autplay.application.portableaccount.hasPortableAccountPendingEnrollment

import app.autplay.application.profilebinding.LocalDataBindingDecision
import app.autplay.application.profilebinding.M5BindingMaterializationCoordinator
import app.autplay.application.profilebinding.M5MaterializationConsent
import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.data.security.CredentialJournalSlots
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.isReservedCredentialProfile
import app.autplay.data.security.M5DeviceKeyStore
import app.autplay.data.security.M5SessionRotationClient
import app.autplay.data.security.RefreshingSessionCredentials
import app.autplay.data.security.SettingsM5RotationContextResolver
import app.autplay.data.security.SessionRequiredException
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.M5BindingCheckpoint
import app.autplay.data.settings.AccountRecoverySetupCheckpoint
import app.autplay.data.settings.M5TrustEvidence
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.profileBindingKey
import app.autplay.data.settings.signedInDeviceKeyScope
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.domain.LocalId
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Application-owned M5 ceremony and lifecycle runtime.  It deliberately keeps raw invitation and
 * token bytes out of UI state and follows the secret-store-before-settings crash ordering.
 */
class ProfilePairingRuntime(
    private val scope: CoroutineScope,
    private val settings: NonSecretSettingsStore,
    private val credentials: CredentialStore,
    private val deviceKeys: M5DeviceKeyStore,
    private val port: ProfilePairingPort,
    private val materialization: M5BindingMaterializationCoordinator,
    private val deviceName: String,
    private val reportSafeError: (String) -> Unit,
    private val registerOrigin: (ServerProfileId, String) -> Unit = { _, _ -> },
    private val purgeRecommendationContext: suspend (ServerProfileId) -> Unit = {},
    private val allowUnsafeDevelopmentHttp: Boolean = false,
    private val firstBindGate: FirstBindCeremonyGate = FirstBindCeremonyGate(),
    private val rotationClient: M5SessionRotationClient = M5SessionRotationClient(SettingsM5RotationContextResolver(settings), deviceKeys),
) {
    private val mutableState = MutableStateFlow(ProfilePairingRuntimeState())
    private var pendingEnrollment: PendingEnrollment? = null
    private val serverCheck = AtomicReference<ServerCheck?>(null)
    val state: StateFlow<ProfilePairingRuntimeState> = mutableState.asStateFlow()

    private class ServerCheck(
        val source: PairingState,
        val binding: PairingFlowSnapshot,
        val sessionId: String,
        val document: DiscoveryDocument? = null,
    ) {
        val candidate = document?.let { ServerChangeCandidate(it.apiOrigin, it.streamOrigin, it.labelHint) }
        @Volatile var oldServerUnavailable = source is PairingState.Blocked
    }

    fun startDiscovery(rawOrigin: String) = scope.launch { discover(rawOrigin, connectToEnteredHost = false) }

    private fun enteredOrigin(raw: String) = raw.trim().let { if ("://" in it) it else "https://$it" }

    /** The user chose this HTTPS origin in the Connect or Sign in form. */
    suspend fun connectToServer(
        rawOrigin: String,
        confirmAlternate: suspend (PairingFlowSnapshot) -> Boolean = { false },
    ): Boolean {
        return discover(enteredOrigin(rawOrigin), connectToEnteredHost = true, confirmAlternate = confirmAlternate)
    }

    /** Public discovery only. Do not disturb the current binding or register an origin for its credentials. */
    suspend fun prepareServerChange(rawOrigin: String): ServerChangeCandidate? {
        if (firstBindGate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) return null
        val state = mutableState.value
        val source = state.pairing
        val binding = when (source) {
            is PairingState.Connected -> source.snapshot
            is PairingState.Blocked -> state.unreachableBinding ?: return null
            else -> return null
        }
        val sessionId = settings.settings.first().m5Binding?.sessionId ?: return null
        val pending = ServerCheck(source, binding, sessionId)
        serverCheck.set(pending)
        val origin = runCatching { OriginNormalizer.normalize(enteredOrigin(rawOrigin), allowUnsafeDevelopmentHttp) }
            .getOrNull() ?: return null
        if (origin == binding.apiOrigin) return null
        val document = (port.discovery(origin) as? PairingNetworkResult.Success)?.value ?: return null
        if (!document.isUsable() || document.apiOrigin == binding.apiOrigin ||
            mutableState.value.pairing !== source) return null
        val checked = ServerCheck(source, binding, sessionId, document)
        return if (serverCheck.compareAndSet(pending, checked)) checked.candidate else null
    }

    private fun DiscoveryDocument.isUsable() = expiresAt.isAfter(Instant.now()) && 1 in supportedApiMajors

    /** Check the preview before requesting a challenge, then again before ending the session. */
    internal fun beginServerLogout(candidate: ServerChangeCandidate, current: NonSecretSettings): Boolean {
        val checked = checkedDestination(candidate, current) ?: return false
        if (checked.source !is PairingState.Connected) return false
        // A retry replaces the prior failure. A later auth rejection must not leave the fallback enabled.
        checked.oldServerUnavailable = false
        return true
    }

    internal fun noteServerUnavailable(candidate: ServerChangeCandidate, current: NonSecretSettings) {
        checkedDestination(candidate, current)?.oldServerUnavailable = true
    }

    internal fun canSwitchWithoutLogout(candidate: ServerChangeCandidate, current: NonSecretSettings): Boolean =
        checkedDestination(candidate, current)?.oldServerUnavailable == true

    /** A new online attempt invalidates the previous offer, even when authentication now fails. */
    internal fun beginAccountExit() {
        mutableState.update { state ->
            if (state.pairing is PairingState.Connected && state.unreachableBinding != null) {
                state.copy(unreachableBinding = null, unreachableSessionId = null)
            } else state
        }
    }

    internal fun noteSignOutUnavailable(source: PairingState, current: NonSecretSettings) {
        if (source !is PairingState.Connected) return
        val session = current.m5Binding?.sessionId ?: return
        if (!current.matchesSession(source.snapshot, session)) return
        mutableState.update { state ->
            if (state.pairing !== source) state
            else state.copy(unreachableBinding = source.snapshot, unreachableSessionId = session)
        }
    }

    internal fun canDeferSignOut(current: NonSecretSettings): Boolean {
        val state = mutableState.value
        val source = state.unreachableBinding ?: return false
        val session = state.unreachableSessionId ?: return false
        val eligible = when (val pairing = state.pairing) {
            is PairingState.Blocked -> pairing.code == PairingFailure.SERVER_UNAVAILABLE
            is PairingState.Connected -> pairing.snapshot == source
            else -> false
        }
        return eligible && state.pendingLifecycle == null && current.matchesSession(source, session)
    }

    private fun NonSecretSettings.matchesSession(source: PairingFlowSnapshot, session: String): Boolean =
        m5Binding?.sessionId == session && matchesBinding(source)

    private fun NonSecretSettings.matchesBinding(source: PairingFlowSnapshot): Boolean {
        val checkpoint = m5Binding ?: return false
        return !accountSignedOut && activeServerProfileId == source.serverProfileId &&
            checkpoint.bindingCommitId == source.bindingCommitId && streamBaseUrl == source.streamOrigin &&
            checkpoint.serverInstanceId == source.expectedServerInstanceId &&
            checkpoint.identityEpoch == source.expectedIdentityEpoch &&
            checkpoint.identityThumbprintSha256 == source.expectedIdentityThumbprintSha256 &&
            serverBaseUrl == source.apiOrigin && activeUserId == source.expectedUserId && deviceId == source.expectedDeviceId
    }

    private fun checkedDestination(candidate: ServerChangeCandidate, current: NonSecretSettings): ServerCheck? {
        val checked = serverCheck.get() ?: return null
        if (checked.candidate !== candidate || mutableState.value.pairing !== checked.source ||
            !current.matchesSession(checked.binding, checked.sessionId)) return null
        return checked.takeIf { it.document?.isUsable() == true }
    }

    private fun awaitingTrust(pending: PairingFlowSnapshot, document: DiscoveryDocument) = ProfilePairingRuntimeState(
        pairing = PairingState.AwaitingTrust(pending.copy(
            apiOrigin = document.apiOrigin,
            streamOrigin = document.streamOrigin,
            expectedServerInstanceId = document.identity.serverInstanceId,
            expectedIdentityEpoch = document.identity.identityEpoch,
            expectedIdentityThumbprintSha256 = document.identity.identityThumbprintSha256,
        )),
        serverLabel = document.labelHint,
        identityPublicKeySpki = document.identityPublicKeySpki,
    )

    private suspend fun discover(
        rawOrigin: String, connectToEnteredHost: Boolean,
        confirmAlternate: suspend (PairingFlowSnapshot) -> Boolean = { false },
    ): Boolean {
        if (!reserveM5FirstBind()) return false
        val origin = runCatching { OriginNormalizer.normalize(rawOrigin, allowUnsafeDevelopmentHttp) }.getOrElse {
            blocked(PairingFailure.SERVER_UNAVAILABLE); return false
        }
        val pending = pendingSnapshot(origin)
        mutableState.value = ProfilePairingRuntimeState(pairing = PairingState.CheckingDiscovery(pending))
        return when (val result = port.discovery(origin)) {
            is PairingNetworkResult.Failure -> {
                if (isCurrentDiscovery(pending)) blocked(result.code.failure(), result.connectionIssue)
                false
            }
            is PairingNetworkResult.Success -> {
                if (!isCurrentDiscovery(pending)) {
                    result.value.identityPublicKeySpki.fill(0)
                    return false
                }
                val document = result.value
                if (!document.isUsable()) {
                    document.identityPublicKeySpki.fill(0)
                    blocked(PairingFailure.SERVER_UNAVAILABLE)
                    return false
                }
                val next = awaitingTrust(pending, document)
                val snapshot = (next.pairing as PairingState.AwaitingTrust).snapshot
                mutableState.value = next
                if (connectToEnteredHost) {
                    val sameHttpsHost = origin.startsWith("https://") && document.apiOrigin == origin &&
                        document.streamOrigin.startsWith("https://")
                    if (sameHttpsHost || confirmAlternate(snapshot)) {
                        if ((mutableState.value.pairing as? PairingState.AwaitingTrust)?.snapshot != snapshot) return false
                        confirmTrust()
                    }
                }
                mutableState.value.trustConfirmed
            }
        }
    }

    /** Leaving the first-run login form releases discovery without touching any durable enrollment. */
    fun leaveSignInDiscovery() {
        val current = mutableState.value
        if ((current.pairing is PairingState.AwaitingTrust || current.pairing is PairingState.Blocked) &&
            pendingEnrollment == null && firstBindGate.isReservedBy(FirstBindCeremonyOwner.M5)) {
            firstBindGate.release(FirstBindCeremonyOwner.M5)
            mutableState.value = ProfilePairingRuntimeState(pairing = PairingState.Cancelled)
        }
    }

    /** Trust confirmation only advances the ceremony; the invitation is parsed at exchange time. */
    fun confirmTrust() {
        if (!firstBindGate.isReservedBy(FirstBindCeremonyOwner.M5)) return
        val current = mutableState.value.pairing as? PairingState.AwaitingTrust ?: return
        registerOrigin(current.snapshot.serverProfileId, current.snapshot.apiOrigin)
        mutableState.value = mutableState.value.copy(pairing = current, trustConfirmed = true)
    }

    /**
     * Re-establishes the explicitly accepted server identity for an interrupted first admission.
     * The checkpoint exists only after the user confirmed M5 discovery; a fresh signed discovery
     * still has to match every persisted identity/origin field before admission recovery continues.
     */
    suspend fun recoverAdmissionTrust(checkpoint: AdmissionCheckpoint): Boolean {
        if (!reserveM5FirstBind()) return false
        val pending = PairingFlowSnapshot(
            generationId = checkpoint.generationId,
            apiOrigin = checkpoint.apiOrigin,
            streamOrigin = checkpoint.streamOrigin,
            serverProfileId = checkpoint.serverProfileId,
            expectedServerInstanceId = checkpoint.serverInstanceId,
            expectedIdentityEpoch = checkpoint.identityEpoch,
            expectedIdentityThumbprintSha256 = checkpoint.identityThumbprintSha256,
            expectedUserId = null,
            expectedDeviceId = null,
            deviceKeyThumbprintSha256 = checkpoint.deviceKeyThumbprintSha256,
            operationId = null,
            bindingCommitId = null,
        )
        mutableState.value = ProfilePairingRuntimeState(
            pairing = PairingState.CheckingDiscovery(pending),
        )
        val document = when (val result = port.discovery(checkpoint.apiOrigin)) {
            is PairingNetworkResult.Failure -> {
                if (isCurrentDiscovery(pending)) blocked(result.code.failure(), result.connectionIssue)
                return false
            }
            is PairingNetworkResult.Success -> result.value
        }
        if (!isCurrentDiscovery(pending)) {
            document.identityPublicKeySpki.fill(0)
            return false
        }
        if (
            document.apiOrigin != checkpoint.apiOrigin ||
            document.streamOrigin != checkpoint.streamOrigin ||
            document.identity.serverInstanceId != checkpoint.serverInstanceId ||
            document.identity.identityEpoch != checkpoint.identityEpoch ||
            document.identity.identityThumbprintSha256 != checkpoint.identityThumbprintSha256
        ) {
            document.identityPublicKeySpki.fill(0)
            blocked(PairingFailure.SERVER_IDENTITY_CHANGED)
            return false
        }
        if (runCatching {
                port.seedTrustedIdentity(document.identity, document.identityPublicKeySpki.copyOf())
            }.isFailure
        ) {
            document.identityPublicKeySpki.fill(0)
            blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
            return false
        }
        registerOrigin(checkpoint.serverProfileId, checkpoint.apiOrigin)
        mutableState.value = ProfilePairingRuntimeState(
            pairing = PairingState.AwaitingTrust(pending),
            serverLabel = document.labelHint,
            identityPublicKeySpki = document.identityPublicKeySpki,
            trustConfirmed = true,
        )
        return true
    }

    /**
     * Stores a session minted by the S1B exact-key admission exchange through the ordinary M5
     * credential/binding path.  The caller has already shown and confirmed the Web account.
     */
    suspend fun completeAdmissionEnrollment(
        checkpoint: AdmissionCheckpoint,
        account: AdmissionAccount,
        bindingCommitId: String,
        session: EnrollmentSession,
    ): Boolean {
        if (!firstBindGate.isReservedBy(FirstBindCeremonyOwner.M5)) return false
        val awaiting = mutableState.value.pairing as? PairingState.AwaitingTrust ?: return false
        if (!mutableState.value.trustConfirmed || awaiting.snapshot.serverProfileId != checkpoint.serverProfileId ||
            awaiting.snapshot.expectedServerInstanceId != checkpoint.serverInstanceId ||
            awaiting.snapshot.expectedIdentityEpoch != checkpoint.identityEpoch ||
            awaiting.snapshot.expectedIdentityThumbprintSha256 != checkpoint.identityThumbprintSha256
        ) return false
        val snapshot = awaiting.snapshot.copy(
            generationId = checkpoint.generationId,
            expectedUserId = account.userId,
            expectedDeviceId = session.deviceId,
            deviceKeyThumbprintSha256 = checkpoint.deviceKeyThumbprintSha256,
            operationId = UUID.randomUUID().toString(),
            bindingCommitId = bindingCommitId,
            expectedDeviceName = deviceName.take(120),
        )
        mutableState.value = mutableState.value.copy(pairing = PairingState.ExchangingInvitation(snapshot))
        val sessionId = session.sessionId
        val stored = persistBinding(
            snapshot,
            keyAlias(checkpoint.serverProfileId),
            session,
            mutableState.value.identityPublicKeySpki,
            "KEEP_LOCAL",
        )
        if (stored) refreshCapabilities(snapshot, sessionId, false)
        return stored
    }

    /** Replaces a local trusted-key session using the same account and existing M5 binding. */
    suspend fun completeTrustedReenrollment(
        checkpoint: AdmissionCheckpoint,
        account: AdmissionAccount,
        bindingCommitId: String,
        session: EnrollmentSession,
    ): Boolean {
        val connected = mutableState.value.pairing as? PairingState.Connected ?: return false
        val current = connected.snapshot
        if (current.serverProfileId != checkpoint.serverProfileId || current.expectedUserId != account.userId ||
            current.expectedServerInstanceId != checkpoint.serverInstanceId || current.expectedIdentityEpoch != checkpoint.identityEpoch ||
            current.expectedIdentityThumbprintSha256 != checkpoint.identityThumbprintSha256) return false
        val snapshot = current.copy(generationId = UUID.randomUUID().toString(), expectedDeviceId = session.deviceId, bindingCommitId = bindingCommitId)
        val evidence = mutableState.value.identityPublicKeySpki ?: settings.settings.first().m5TrustEvidence?.identityPublicKeySpkiB64?.let {
            runCatching { Base64.getDecoder().decode(it) }.getOrNull()
        } ?: return false
        mutableState.value = mutableState.value.copy(pairing = PairingState.ExchangingInvitation(snapshot))
        val sessionId = session.sessionId
        val stored = persistBinding(
            snapshot,
            keyAlias(checkpoint.serverProfileId),
            session,
            evidence,
            "KEEP_LOCAL",
        )
        if (stored) refreshCapabilities(snapshot, sessionId, false)
        return stored
    }

    fun exchangeInvitation(rawEnvelope: String) = scope.launch {
        if (!firstBindGate.isReservedBy(FirstBindCeremonyOwner.M5)) return@launch
        val awaiting = mutableState.value.pairing as? PairingState.AwaitingTrust ?: return@launch
        if (!mutableState.value.trustConfirmed) return@launch
        val invitation = runCatching { parseInvitation(rawEnvelope) }.getOrElse {
            blocked(PairingFailure.AUTH_ATTENTION_REQUIRED); return@launch
        }
        try {
            credentials.requirePortableAccountCompatible(invitation.userId.value)
        } catch (cancelled: CancellationException) {
            invitation.secret.fill(0)
            throw cancelled
        } catch (_: Exception) {
            invitation.secret.fill(0)
            reportSafeError("ACCOUNT_IDENTITY_CONFLICT")
            blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
            return@launch
        }
        val prior = awaiting.snapshot
        if (invitation.apiOrigin != prior.apiOrigin || invitation.streamOrigin != prior.streamOrigin ||
            invitation.instanceId != prior.expectedServerInstanceId || invitation.identityEpoch != prior.expectedIdentityEpoch ||
            invitation.thumbprint != prior.expectedIdentityThumbprintSha256
        ) {
            blocked(PairingFailure.SERVER_IDENTITY_CHANGED)
            invitation.secret.fill(0)
            return@launch
        }
        val profile = prior.serverProfileId
        val alias = keyAlias(profile)
        val snapshot = prior.copy(
            expectedUserId = invitation.userId,
            operationId = uuid(),
            bindingCommitId = uuid(),
            expectedDeviceName = deviceName.take(120),
        )
        pendingEnrollment?.invitation?.secret?.fill(0)
        pendingEnrollment = PendingEnrollment(snapshot, alias, invitation)
        mutableState.value = mutableState.value.copy(
            pairing = PairingState.AwaitingConfirmation(snapshot),
            accountLabel = invitation.accountDisplayName,
            deviceLabel = deviceName.take(120),
            localDataChoiceRequired = true,
        )
    }

    private suspend fun executePendingEnrollment(
        localDecision: String,
        selectedLocalChangeIds: List<String>,
    ) {
        val pending = pendingEnrollment ?: return
        val confirmation = mutableState.value.pairing as? PairingState.AwaitingConfirmation ?: return
        if (confirmation.snapshot != pending.snapshot) return
        try {
            credentials.requirePortableAccountCompatible(pending.snapshot.expectedUserId?.value)
            credentials.markPortableServerEnrollmentAttempt(requireNotNull(pending.snapshot.expectedUserId).value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            reportSafeError("ACCOUNT_IDENTITY_CONFLICT")
            blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
            return
        }
        val snapshot = pending.snapshot.copy(
            localDataDecision = localDecision,
            selectedLocalChangeIds = selectedLocalChangeIds,
        )
        val invitation = pending.invitation
        mutableState.value = mutableState.value.copy(
            pairing = PairingState.ExchangingInvitation(snapshot),
            localDataChoiceRequired = false,
            applyingLocalReview = selectedLocalChangeIds.isNotEmpty(),
        )
        val refresh = newM5RefreshToken()
        val refreshHash = sha256(refresh)
        val nonce = ByteArray(16).also(SecureRandom()::nextBytes)
        val command = EnrollmentExchangeCommand(
            snapshot = snapshot,
            invitationId = invitation.id,
            invitationSecret = invitation.secret,
            deviceName = deviceName.take(120),
            nextRefreshToken = refresh,
            nextRefreshTokenSha256 = refreshHash,
            clientNonceB64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),
        )
        nonce.fill(0)
        if (!persistPendingExchange(
                snapshot,
                pending.alias,
                invitation,
                command,
                localDecision,
                selectedLocalChangeIds,
            )
        ) {
            invitation.secret.fill(0)
            refresh.fill(0)
            pendingEnrollment = null
            return
        }
        when (val response = port.exchange(command)) {
            is PairingNetworkResult.Failure -> if (isCurrentExchange(snapshot)) blocked(response.code.failure(), response.connectionIssue)
            is PairingNetworkResult.Success -> {
                if (!isCurrentExchange(snapshot)) {
                    response.value.accessToken.fill(0); response.value.refreshToken.fill(0)
                    return
                }
                val session = response.value
                val bound = snapshot.copy(
                    expectedDeviceId = session.deviceId,
                    deviceKeyThumbprintSha256 = deviceKeys.publicKeyThumbprintSha256(pending.alias),
                )
                mutableState.value = mutableState.value.copy(
                    pairing = PairingState.ExchangingInvitation(bound),
                )
                if (!persistBinding(
                        bound,
                        pending.alias,
                        session,
                        mutableState.value.identityPublicKeySpki,
                        localDecision,
                    )
                ) return
                refreshCapabilities(bound, session.sessionId, false)
                if (selectedLocalChangeIds.isNotEmpty()) {
                    applyMaterialization(bound, selectedLocalChangeIds)
                }
            }
        }
        pendingEnrollment = null
    }

    fun retry() = scope.launch { recoverAndRefresh() }

    /** A connectivity change must never replay a pending enrollment or an exchange. */
    internal suspend fun recoverUnavailableBinding(expectedCommit: String) {
        val previous = mutableState.value
        val source = previous.recheckBinding ?: return
        if (previous.pairing != PairingState.Blocked(PairingFailure.SERVER_UNAVAILABLE) ||
            source.bindingCommitId != expectedCommit || previous.pendingLifecycle != null) return
        val snapshot = source.copy(generationId = uuid())
        val checking = ProfilePairingRuntimeState(
            pairing = PairingState.ExchangingInvitation(snapshot, recheckingBinding = true), serverLabel = previous.serverLabel,
        )
        val session = BindingAuthorityWriteGate.serialized {
            val current = settings.settings.first()
            if (!current.matchesBinding(source) || current.profileBindingKey() == null ||
                current.m5PendingExchangeCheckpoint != null || current.m5AdmissionCheckpoint != null ||
                credentials.hasPortableAccountPendingEnrollment() || !mutableState.compareAndSet(previous, checking)) {
                return@serialized null
            }
            requireNotNull(current.m5Binding).sessionId
        } ?: return
        try {
            refreshCapabilities(snapshot, session, requireLocalDataChoice = false)
        } finally {
            // A lifecycle cancellation should leave a stalled probe eligible for a later retry.
            if (mutableState.value === checking) withContext(NonCancellable) {
                val latest = settings.settings.first()
                mutableState.compareAndSet(checking, if (latest.matchesBinding(source)) previous else ProfilePairingRuntimeState())
            }
        }
    }

    suspend fun recoverAndRefresh() {
        var current = settings.settings.first()
        if (!clearPublicPendingAfterDurableBinding(current)) return
        current = settings.settings.first()
        if (
            current.m5PendingExchangeCheckpoint != null &&
            !reserveM5FirstBind()
        ) return
        current.m5PendingExchangeCheckpoint?.let { checkpoint ->
            if (recoverPendingExchange(current, checkpoint)) return
        }
        val profile = current.activeServerProfileId ?: run {
            mutableState.value = ProfilePairingRuntimeState(); return
        }
        when (
            val recovery = BindingRecovery(
                settings,
                credentials,
                purgeRecommendationContext,
            ).recover(profile)
        ) {
            is BindingRecoveryResult.Ready -> {
                val user = current.activeUserId ?: return blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
                val device = current.deviceId ?: return blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
                val checkpoint = recovery.checkpoint
                val evidence = current.m5TrustEvidence ?: return blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
                if (current.m5LocalDataDecision == null) {
                    return blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
                }
                val spki = runCatching { Base64.getDecoder().decode(evidence.identityPublicKeySpkiB64) }.getOrElse {
                    return blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
                }
                val identity = TrustedServerIdentity(checkpoint.serverInstanceId, checkpoint.identityEpoch, checkpoint.identityThumbprintSha256)
                if (runCatching { port.seedTrustedIdentity(identity, spki) }.isFailure) {
                    return blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
                }
                val snapshot = PairingFlowSnapshot(
                    generationId = uuid(), apiOrigin = current.serverBaseUrl ?: return blocked(PairingFailure.AUTH_ATTENTION_REQUIRED),
                    streamOrigin = current.streamBaseUrl ?: return blocked(PairingFailure.AUTH_ATTENTION_REQUIRED), serverProfileId = profile,
                    expectedServerInstanceId = checkpoint.serverInstanceId, expectedIdentityEpoch = checkpoint.identityEpoch,
                    expectedIdentityThumbprintSha256 = checkpoint.identityThumbprintSha256, expectedUserId = user,
                    expectedDeviceId = device, deviceKeyThumbprintSha256 = deviceKeys.publicKeyThumbprintSha256(checkpoint.deviceKeyAlias),
                    operationId = null, bindingCommitId = checkpoint.bindingCommitId,
                )
                val bindingKey = current.profileBindingKey() ?: return blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
                val latest = settings.settings.first()
                if (!latest.matchesBinding(snapshot) || latest.profileBindingKey() != bindingKey) return
                mutableState.value = ProfilePairingRuntimeState(
                    pairing = PairingState.ExchangingInvitation(snapshot, recheckingBinding = true), serverLabel = evidence.serverLabelHint,
                )
                if (!prepareSession(snapshot, checkpoint.sessionId, bindingKey)) return
                val renewedCheckpoint = settings.settings.first().m5Binding
                    ?: return
                if (renewedCheckpoint.bindingCommitId != checkpoint.bindingCommitId ||
                    renewedCheckpoint.sessionFamilyId != checkpoint.sessionFamilyId
                ) return
                val pendingMaterialization = runCatching {
                    loadPendingMaterialization(snapshot, renewedCheckpoint)
                }.getOrElse { failure ->
                    if (failure is CancellationException) throw failure
                    return blockExchange(snapshot, bindingKey, PairingFailure.AUTH_ATTENTION_REQUIRED)
                }
                val activeSnapshot = pendingMaterialization?.snapshot ?: snapshot
                if (!stillRecoveringBinding(snapshot, bindingKey)) return
                mutableState.value = ProfilePairingRuntimeState(
                    pairing = PairingState.ExchangingInvitation(activeSnapshot, recheckingBinding = true),
                    serverLabel = evidence.serverLabelHint,
                )
                refreshCapabilities(activeSnapshot, renewedCheckpoint.sessionId, false, retryEstablishedTransport = true)
                if (
                    pendingMaterialization != null &&
                    (mutableState.value.pairing as? PairingState.Connected)?.snapshot == activeSnapshot
                ) {
                    applyMaterialization(
                        activeSnapshot,
                        pendingMaterialization.selectedLocalChangeIds,
                    )
                }
            }
            BindingRecoveryResult.NoM5Binding, BindingRecoveryResult.ClearedPartialBinding -> {
                if (settings.settings.first().m5Binding != null) return
                firstBindGate.release(FirstBindCeremonyOwner.M5)
                mutableState.value = ProfilePairingRuntimeState()
            }
        }
    }

    fun chooseLocalData(review: Boolean) = scope.launch {
        if (mutableState.value.pairing !is PairingState.AwaitingConfirmation) return@launch
        if (review) reviewLocalData() else executePendingEnrollment("KEEP_LOCAL", emptyList())
    }

    fun reviewLocalData() = scope.launch {
        val pending = materialization.review(M5MaterializationConsent.MAX_SELECTION)
        mutableState.value = mutableState.value.copy(
            localReview = pending.map { RuntimeLocalDataSummary(it.localChangeId.value, it.eventType, it.occurredAtMs) },
            applyingLocalReview = false,
        )
    }

    fun cancelLocalDataReview() {
        mutableState.value = mutableState.value.copy(localReview = null, applyingLocalReview = false)
    }

    /** Cancelling the first-binding decision returns to local mode and removes only new M5 state. */
    fun cancelFirstBinding() = scope.launch {
        when (val pairing = mutableState.value.pairing) {
            is PairingState.AwaitingConfirmation -> cancel()
            is PairingState.Connected -> {
                val current = settings.settings.first()
                if (current.portableAccountId != null || credentials.encryptedPortableAccountDocument() != null) {
                    reportSafeError("ACCOUNT_REAUTHENTICATION_REQUIRED")
                    return@launch
                }
                val checkpoint = current.m5Binding
                if (!clearLocal(pairing.snapshot.serverProfileId, checkpoint?.bindingCommitId)) return@launch
                checkpoint?.deviceKeyAlias?.let { alias -> runCatching { deviceKeys.delete(alias) } }
                mutableState.value = ProfilePairingRuntimeState(pairing = PairingState.Cancelled)
            }
            else -> Unit
        }
    }

    fun applyLocalDataSelection(localChangeIds: List<String>) = scope.launch {
        val review = mutableState.value.localReview ?: return@launch
        val selected = localChangeIds.distinct().take(M5MaterializationConsent.MAX_SELECTION)
        if (selected.isEmpty() || selected.size != localChangeIds.size || selected.any { id -> review.none { it.localChangeId == id } }) {
            reportSafeError("MATERIALIZATION_SELECTION_INVALID")
            return@launch
        }
        val confirmation = mutableState.value.pairing as? PairingState.AwaitingConfirmation
        if (confirmation != null) {
            executePendingEnrollment("REVIEW_SELECTED", selected)
            return@launch
        }
        val connected = mutableState.value.pairing as? PairingState.Connected ?: return@launch
        applyMaterialization(connected.snapshot, selected)
    }

    private suspend fun applyMaterialization(snapshot: PairingFlowSnapshot, selected: List<String>) {
        mutableState.value = mutableState.value.copy(applyingLocalReview = true)
        runCatching {
            // Consent belongs to the same account/device/binding. Ordinary session rotation
            // does not change the reviewed selection; use its current active session fence.
            val active = settings.settings.first()
            val checkpoint = requireNotNull(active.m5Binding)
            require(active.activeServerProfileId == snapshot.serverProfileId &&
                active.activeUserId == snapshot.expectedUserId && active.deviceId == snapshot.expectedDeviceId &&
                checkpoint.bindingCommitId == snapshot.bindingCommitId)
            val consent = M5MaterializationConsent(snapshot, checkpoint.sessionId,
                LocalDataBindingDecision.REVIEW_SELECTED, selected.map(::LocalId))
            materialization.apply(consent, System.currentTimeMillis())
            clearPendingMaterialization(snapshot, checkpoint.sessionId)
        }.onSuccess {
            mutableState.value = mutableState.value.copy(localDataChoiceRequired = false, localReview = null, applyingLocalReview = false)
        }.onFailure {
            mutableState.value = mutableState.value.copy(applyingLocalReview = false)
            reportSafeError((it as? app.autplay.application.profilebinding.M5MaterializationException)?.code?.name ?: "MATERIALIZATION_UNAVAILABLE")
        }
    }

    fun performLifecycle(action: RuntimeLifecycleAction) = scope.launch { performConfirmedLifecycle(action, null, null) }

    suspend fun performConfirmedLifecycle(
        action: RuntimeLifecycleAction, operationId: String?, authorization: String?, otherDevice: DeviceId? = null,
        serverChange: ServerChangeCandidate? = null,
    ): Boolean {
        if (serverChange != null && action != RuntimeLifecycleAction.LOGOUT_CURRENT) return false
        if (firstBindGate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) {
            reportSafeError("ACCOUNT_CONNECTION_OUTCOME_PENDING")
            return false
        }
        if (action != RuntimeLifecycleAction.LOGOUT_CURRENT) {
            return applyLifecycle(action, operationId, authorization, otherDevice)
        }
        val owner = mutableState.value.pairing as? PairingState.Connected ?: return false
        if (owner.snapshot.bindingCommitId == null) return false
        // Check the same first-bind exclusions as offline sign-out before ending the server session.
        if (!firstBindGate.reserve(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) return false
        try {
            if (signOutBlocked(settings.settings.first())) {
                reportSafeError("ACCOUNT_CONNECTION_OUTCOME_PENDING")
                return false
            }
            if (mutableState.value.pairing !== owner) return false
            return applyLifecycle(action, operationId, authorization, otherDevice, serverChange)
        } finally {
            mutableState.update { state ->
                if (state.pairing === owner && state.pendingLifecycle == action) state.copy(pendingLifecycle = null) else state
            }
            firstBindGate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
        }
    }

    private suspend fun signOutBlocked(current: NonSecretSettings): Boolean =
        current.m5AdmissionCheckpoint != null || current.m5PendingExchangeCheckpoint != null ||
            credentials.hasPortableAccountPendingEnrollment() || credentials.hasPublicAccessPendingRegistration() ||
            credentials.hasSelfDevicePairingPendingRecipient() || credentials.hasAccountRecoveryPendingRecipient()

    private suspend fun applyLifecycle(
        action: RuntimeLifecycleAction, operationId: String?, authorization: String?, otherDevice: DeviceId?,
        serverChange: ServerChangeCandidate? = null,
    ): Boolean {
        val connected = mutableState.value.pairing as? PairingState.Connected ?: return false
        if (otherDevice != null && (action != RuntimeLifecycleAction.REVOKE_CURRENT_DEVICE ||
            otherDevice == connected.snapshot.expectedDeviceId || mutableState.value.devices.none { it.deviceId == otherDevice })) return false
        val current = settings.settings.first()
        val capturedCommit = current.m5Binding?.bindingCommitId
        if (current.activeServerProfileId != connected.snapshot.serverProfileId || capturedCommit != connected.snapshot.bindingCommitId) return false
        val root = try { credentials.encryptedPortableAccountDocument() } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            reportSafeError("ACCOUNT_REAUTHENTICATION_REQUIRED")
            return false
        }
        if (current.portableAccountId != null || root != null) {
            if (authorization == null || operationId == null) { reportSafeError("ACCOUNT_REAUTHENTICATION_REQUIRED"); return false }
            val document = root ?: return false
            try {
                app.autplay.application.portableaccount.verifyLifecycleAuthorization(document, current, action, operationId, authorization, otherDevice)
            } catch (_: Exception) {
                reportSafeError("ACCOUNT_REAUTHENTICATION_REQUIRED")
                return false
            }
        }
        val destination = serverChange?.let {
            if (root == null) return false
            checkedDestination(it, current) ?: return false
        }
        currentCoroutineContext().ensureActive()
        if (mutableState.value.pairing !== connected) return false
        mutableState.value = mutableState.value.copy(pendingLifecycle = action)
        val requestedAction = when (action) {
                RuntimeLifecycleAction.LOGOUT_CURRENT -> LifecycleAction.LOGOUT_CURRENT
                RuntimeLifecycleAction.LOGOUT_ALL -> LifecycleAction.LOGOUT_ALL
                RuntimeLifecycleAction.REVOKE_CURRENT_DEVICE -> LifecycleAction.REVOKE_DEVICE
            }
        val target = if (action == RuntimeLifecycleAction.REVOKE_CURRENT_DEVICE) otherDevice ?: connected.snapshot.expectedDeviceId else null
        val command = (mutableState.value.lastUnknownLifecycle
            ?.takeIf { it.action == requestedAction && it.targetDeviceId == target }
            ?: LifecycleCommand(
                action = requestedAction,
                operationId = operationId ?: uuid(),
                targetDeviceId = target,
            )).let { if (authorization != null) it.copy(portableAuthorization = authorization) else it }
        val result = try {
            port.lifecycle(connected.snapshot.serverProfileId, command)
        } catch (cancelled: CancellationException) {
            // A cancelled request may already have reached the server. Keep its operation ID for an explicit retry.
            if (destination != null) rememberUnconfirmed(connected, command)
            throw cancelled
        }
        when (result) {
            is PairingNetworkResult.Success -> {
                if (otherDevice != null) {
                    val active = mutableState.value.pairing as? PairingState.Connected ?: return false
                    if (active.snapshot != connected.snapshot) return false
                    mutableState.update { state ->
                        if (state.pairing !== active) state else state.copy(
                            pendingLifecycle = null, lastUnknownLifecycle = null,
                            devices = state.devices.filterNot { it.deviceId == otherDevice },
                        )
                    }
                    refreshDeviceList(active)
                    return true
                }
                if (action == RuntimeLifecycleAction.LOGOUT_CURRENT) {
                    // Clearing the binding disposes the form. Finish the confirmed local transition
                    // without extending NonCancellable to either of the network requests.
                    return withContext(NonCancellable) {
                        if (destination != null) {
                            return@withContext commitServerChange(destination, requireNotNull(root).keyThumbprint)
                        }
                        val cleared = clearLocal(
                            connected.snapshot.serverProfileId, capturedCommit, root?.keyThumbprint, signOut = true,
                        )
                        if (!cleared) return@withContext false
                        mutableState.value = ProfilePairingRuntimeState()
                        true
                    }
                }
                if (!clearLocal(connected.snapshot.serverProfileId, capturedCommit, root?.keyThumbprint)) return false
                mutableState.value = ProfilePairingRuntimeState()
                return true
            }
            is PairingNetworkResult.Failure -> {
                if (destination != null) destination.oldServerUnavailable = result.isServerUnavailable()
                else if (action == RuntimeLifecycleAction.LOGOUT_CURRENT && root != null && result.isServerUnavailable()) {
                    noteSignOutUnavailable(connected, current)
                }
                rememberUnconfirmed(connected, command)
                // Timeout/network ambiguity must remain visible as ambiguity, not a local logout.
                reportSafeError(if (result.code == "server_unavailable") "REMOTE_OUTCOME_UNKNOWN" else result.code.uppercase())
                return false
            }
        }
    }

    private fun rememberUnconfirmed(connected: PairingState.Connected, command: LifecycleCommand) {
        mutableState.update { state ->
            if (state.pairing !== connected) state
            else state.copy(pendingLifecycle = null, lastUnknownLifecycle = command)
        }
    }

    /** Queue only a separately authorized exit. Do not retry the original interactive request. */
    internal suspend fun finishDeferredLogout(
        candidate: ServerChangeCandidate?, expected: NonSecretSettings, rootThumbprint: String,
        stageLogout: suspend () -> Unit,
    ): Boolean {
        if (firstBindGate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT) ||
            !firstBindGate.reserve(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) return false
        try {
            val checked = candidate?.let {
                checkedDestination(it, expected)?.takeIf { check -> check.oldServerUnavailable } ?: return false
            }
            currentCoroutineContext().ensureActive()
            return withContext(NonCancellable) {
                if (checked != null) return@withContext commitServerChange(checked, rootThumbprint, stageLogout)
                BindingAuthorityWriteGate.serialized {
                    val current = settings.settings.first()
                    val profile = current.activeServerProfileId ?: return@serialized false
                    val binding = current.m5Binding ?: return@serialized false
                    if (binding != expected.m5Binding || !canDeferSignOut(current) || signOutBlocked(current) ||
                        current.portableAccountId != current.activeUserId?.value ||
                        credentials.encryptedPortableAccountDocument()?.keyThumbprint != rootThumbprint
                    ) return@serialized false
                    stageLogout()
                    if (!clearLocalLocked(profile, binding.bindingCommitId, signOut = true)) return@serialized false
                    serverCheck.set(null)
                    mutableState.value = ProfilePairingRuntimeState()
                    true
                }
            }
        } finally {
            firstBindGate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
        }
    }

    private suspend fun commitServerChange(
        checked: ServerCheck, rootThumbprint: String, stageLogout: (suspend () -> Unit)? = null,
    ): Boolean = BindingAuthorityWriteGate.serialized {
        val document = checked.document ?: return@serialized false
        val source = checked.binding
        val commit = source.bindingCommitId ?: return@serialized false
        val current = settings.settings.first()
        if (!current.matchesSession(source, checked.sessionId) ||
            credentials.encryptedPortableAccountDocument()?.keyThumbprint != rootThumbprint || signOutBlocked(current)
        ) return@serialized false
        if (stageLogout != null && (serverCheck.get() !== checked || !checked.oldServerUnavailable || !document.isUsable())) {
            return@serialized false
        }
        if (mutableState.value.pairing !== checked.source) return@serialized false
        stageLogout?.invoke()
        if (!clearLocalLocked(source.serverProfileId, commit)) return@serialized false
        serverCheck.set(null)
        check(firstBindGate.transfer(FirstBindCeremonyOwner.PORTABLE_ACCOUNT, FirstBindCeremonyOwner.M5))
        val pending = pendingSnapshot(document.apiOrigin)
        if (document.isUsable()) {
            mutableState.value = awaitingTrust(pending, document)
        } else {
            // Recheck an expired preview before displaying its trust prompt.
            mutableState.value = ProfilePairingRuntimeState(pairing = PairingState.CheckingDiscovery(pending))
            startDiscovery(document.apiOrigin)
        }
        true
    }

    fun createInvitation(expiryMinutes: Int) = scope.launch {
        val connected = mutableState.value.pairing as? PairingState.Connected ?: return@launch
        if (!mutableState.value.canCreateInvitation || expiryMinutes !in 1..30) return@launch
        mutableState.value = mutableState.value.copy(invitationPending = true)
        when (val result = port.createInvitation(connected.snapshot.serverProfileId, uuid(), expiryMinutes * 60)) {
            is PairingNetworkResult.Failure -> {
                mutableState.value = mutableState.value.copy(invitationPending = false)
                reportSafeError(result.code.uppercase())
            }
            is PairingNetworkResult.Success -> {
                val invitation = result.value
                // This string is an intentionally volatile display-once envelope. It is not
                // DataStore/Room/saved-state material and no error contains it.
                val envelope = invitation.envelopeJson
                invitation.secret.fill(0)
                mutableState.value = mutableState.value.copy(invitationPending = false, createdInvitationId = invitation.invitationId, createdInvitationEnvelope = envelope)
            }
        }
    }

    fun cancelCreatedInvitation() = scope.launch {
        val connected = mutableState.value.pairing as? PairingState.Connected ?: return@launch
        val invitation = mutableState.value.createdInvitationId ?: return@launch
        mutableState.value = mutableState.value.copy(invitationPending = true)
        when (val result = port.cancelInvitation(connected.snapshot.serverProfileId, invitation, uuid())) {
            is PairingNetworkResult.Success -> dismissCreatedInvitation()
            is PairingNetworkResult.Failure -> {
                mutableState.value = mutableState.value.copy(invitationPending = false)
                reportSafeError(result.code.uppercase())
            }
        }
    }

    fun dismissCreatedInvitation() {
        mutableState.value = mutableState.value.copy(createdInvitationId = null, createdInvitationEnvelope = null, invitationPending = false)
    }

    fun cancel() {
        val priorState = mutableState.value
        if ((priorState.pairing as? PairingState.ExchangingInvitation)?.recheckingBinding == true) return
        if (firstBindGate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) {
            reportSafeError("ACCOUNT_CONNECTION_OUTCOME_PENDING")
            return
        }
        firstBindGate.release(FirstBindCeremonyOwner.M5)
        val cancellingSnapshot = when (val pairing = priorState.pairing) {
            is PairingState.CheckingDiscovery -> pairing.snapshot
            is PairingState.AwaitingTrust -> pairing.snapshot
            is PairingState.AwaitingConfirmation -> pairing.snapshot
            is PairingState.ExchangingInvitation -> pairing.snapshot
            else -> null
        }
        val generation = cancellingSnapshot?.generationId
        val inMemoryPending = pendingEnrollment
        pendingEnrollment = null
        inMemoryPending?.invitation?.secret?.fill(0)
        // Invalidate the in-memory generation synchronously so a delayed response cannot promote.
        mutableState.value = ProfilePairingRuntimeState(pairing = PairingState.Cancelled)
        scope.launch {
            BindingAuthorityWriteGate.serialized {
                val current = settings.settings.first()
                val pending = current.m5PendingExchangeCheckpoint
                val admissionCheckpoint = current.m5AdmissionCheckpoint?.let {
                    runCatching { AdmissionCheckpointCodec.decode(it) }.getOrNull()
                }
                val parts = pending?.split('|').orEmpty()
                val effectiveGeneration = generation ?: parts.getOrNull(2)
                    ?: admissionCheckpoint?.generationId
                val profile = inMemoryPending?.snapshot?.serverProfileId
                    ?: cancellingSnapshot?.serverProfileId
                    ?: parts.getOrNull(1)?.let { runCatching { ServerProfileId(it) }.getOrNull() }
                    ?: admissionCheckpoint?.serverProfileId
                val committed = current.m5Binding?.takeIf {
                    cancellingSnapshot?.bindingCommitId != null &&
                        it.bindingCommitId == cancellingSnapshot.bindingCommitId
                }
                val alias = inMemoryPending?.alias ?: parts.getOrNull(9) ?: committed?.deviceKeyAlias
                if (committed != null && profile != null) purgeRecommendationContext(profile)
                // DataStore serializes this tombstone with any racing checkpoint publication.
                settings.mutate { latest ->
                    val latestPending = latest.m5PendingExchangeCheckpoint
                    val latestGeneration = latestPending?.split('|')?.getOrNull(2)
                    val clearPending = effectiveGeneration != null && latestGeneration == effectiveGeneration
                    val cleared = latest.clearBinding(cancellingSnapshot)
                    cleared.copy(
                        m5CancelledPairingGenerationId = effectiveGeneration ?: latest.m5CancelledPairingGenerationId,
                        m5PendingExchangeCheckpoint = if (clearPending) null else latestPending,
                        m5AdmissionCheckpoint = null,
                        m5TrustEvidence = if (clearPending && cleared.m5Binding == null) null else cleared.m5TrustEvidence,
                    )
                }
                profile?.let { runCatching { clearProfileCredentials(it) } }
                (alias ?: profile?.let(::keyAlias))?.let { runCatching { deviceKeys.delete(it) } }
            }
        }
    }

    /**
     * PA2's only binding seam. It reuses this class's credential-first commit and never creates
     * an S1 trust record or an M5 enrollment invitation.
     */
    suspend fun completePublicAccountRegistration(
        snapshot: PairingFlowSnapshot,
        keyAlias: String,
        session: EnrollmentSession,
        verifiedIdentitySpki: ByteArray,
    ): Boolean {
        requireNotNull(snapshot.expectedUserId); requireNotNull(snapshot.expectedDeviceId); requireNotNull(snapshot.bindingCommitId)
        if (!firstBindGate.isReservedBy(FirstBindCeremonyOwner.PUBLIC_ACCESS)) return false
        registerOrigin(snapshot.serverProfileId, snapshot.apiOrigin)
        mutableState.value = ProfilePairingRuntimeState(pairing = PairingState.ExchangingInvitation(snapshot))
        val sessionId = session.sessionId
        val stored = persistBinding(
            snapshot,
            keyAlias,
            session,
            verifiedIdentitySpki,
            "KEEP_LOCAL",
            preservePublicRegistration = true,
        )
        if (stored) refreshCapabilities(snapshot, sessionId, false)
        val bindingIsDurable = settings.settings.first().m5Binding?.bindingCommitId == snapshot.bindingCommitId
        if (bindingIsDurable) firstBindGate.release(FirstBindCeremonyOwner.PUBLIC_ACCESS)
        return stored
    }

    /** Self-service has its own encrypted journal and reuses the one ordinary binding commit. */
    suspend fun completeSelfDevicePairing(
        snapshot: PairingFlowSnapshot,
        keyAlias: String,
        session: EnrollmentSession,
        verifiedIdentitySpki: ByteArray,
    ): Boolean {
        requireNotNull(snapshot.expectedUserId); requireNotNull(snapshot.expectedDeviceId); requireNotNull(snapshot.bindingCommitId)
        if (!firstBindGate.isReservedBy(FirstBindCeremonyOwner.SELF_DEVICE_PAIRING)) {
            session.accessToken.fill(0); session.refreshToken.fill(0)
            return false
        }
        registerOrigin(snapshot.serverProfileId, snapshot.apiOrigin)
        mutableState.value = ProfilePairingRuntimeState(pairing = PairingState.ExchangingInvitation(snapshot))
        val stored = persistBinding(snapshot, keyAlias, session, verifiedIdentitySpki, "KEEP_LOCAL", externalCeremony = FirstBindCeremonyOwner.SELF_DEVICE_PAIRING)
        if (stored) refreshCapabilities(snapshot, session.sessionId, false)
        return stored
    }

    /** S1B uses this before contacting the server and again before minting the approved grant. */
    suspend fun authorizeAdmissionAccount(account: UserId?): Boolean = try {
        credentials.requirePortableAccountCompatible(account?.value, allowUnknownAccount = account == null)
        val allowed = !credentials.hasPublicAccessPendingRegistration() && !credentials.hasSelfDevicePairingPendingRecipient() &&
            !credentials.hasAccountRecoveryPendingRecipient() &&
            !firstBindGate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT) &&
            (firstBindGate.isReservedBy(FirstBindCeremonyOwner.M5) ||
                (account != null && settings.settings.first().activeUserId == account))
        if (allowed && account != null) credentials.markPortableServerEnrollmentAttempt(account.value)
        allowed
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { false }

    /** Unlike ordinary HTTPS sign-in, a reset always stops for an explicit identity review. */
    internal suspend fun reviewPortableRotationServer(rawOrigin: String): PairingFlowSnapshot? {
        val current = settings.settings.first()
        if (current.activeServerProfileId != null || current.m5Binding != null ||
            current.m5PendingExchangeCheckpoint != null || current.m5AdmissionCheckpoint != null ||
            pendingEnrollment != null || mutableState.value.pendingLifecycle != null) return null
        val origin = runCatching { OriginNormalizer.normalize(enteredOrigin(rawOrigin), allowUnsafeDevelopmentHttp) }
            .getOrNull() ?: error("ACCOUNT_SERVER_ADDRESS_INVALID")
        if (!reserveM5FirstBind()) return null
        val pending = pendingSnapshot(origin)
        mutableState.value = ProfilePairingRuntimeState(pairing = PairingState.CheckingDiscovery(pending))
        try {
            val document = (port.discovery(origin) as? PairingNetworkResult.Success)?.value ?: return null
            if (!isCurrentDiscovery(pending) || !document.isUsable()) {
                document.identityPublicKeySpki.fill(0)
                return null
            }
            val review = awaitingTrust(pending, document)
            mutableState.value = review
            return (review.pairing as PairingState.AwaitingTrust).snapshot
        } finally {
            if (isCurrentDiscovery(pending)) {
                firstBindGate.release(FirstBindCeremonyOwner.M5)
                mutableState.value = ProfilePairingRuntimeState()
            }
        }
    }

    /** A rotation journal may exist, but no unrelated first-bind ceremony may own the session. */
    suspend fun preparePortableRotation(accountId: String, recovering: Boolean = false): Boolean {
        val root = credentials.encryptedPortableAccountDocument()
        if ((root != null && root.accountId != accountId) || credentials.hasPublicAccessPendingRegistration() ||
            credentials.hasSelfDevicePairingPendingRecipient() || credentials.hasAccountRecoveryPendingRecipient()) return false
        val current = settings.settings.first()
        if ((current.portableAccountId != null && current.portableAccountId != accountId) ||
            (current.activeUserId != null && current.activeUserId.value != accountId)) return false
        if (current.m5PendingExchangeCheckpoint != null || current.m5AdmissionCheckpoint != null ||
            mutableState.value.pendingLifecycle != null || pendingEnrollment != null) return false
        if (current.m5Binding != null) {
            if (current.activeUserId?.value != accountId || current.activeServerProfileId == null) return false
            return firstBindGate.reserve(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
        }
        if (recovering) {
            if (!credentials.hasPortableAccountPendingEnrollment()) return false
            return firstBindGate.reserve(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
        }
        val awaiting = mutableState.value.pairing as? PairingState.AwaitingTrust ?: return false
        if (!mutableState.value.trustConfirmed || awaiting.snapshot.expectedUserId?.value?.let { it != accountId } == true) return false
        return firstBindGate.transfer(FirstBindCeremonyOwner.M5, FirstBindCeremonyOwner.PORTABLE_ACCOUNT) ||
            firstBindGate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
    }

    /** Only the caller's authoritative expired outcome permits deleting its rotation journal. */
    suspend fun releaseExpiredPortableRotation(accountId: String): Boolean =
        BindingAuthorityWriteGate.serialized { releaseExpiredPortableRotationLocked(accountId) }

    internal suspend fun releaseExpiredPortableRotationLocked(accountId: String): Boolean {
        credentials.requireNoPortableEnrollment()
        val root = credentials.encryptedPortableAccountDocument()
        val current = settings.settings.first()
        if ((root != null && root.accountId != accountId) ||
            (current.portableAccountId != null && current.portableAccountId != accountId) ||
            (current.activeUserId != null && current.activeUserId.value != accountId)) return false
        if (!firstBindGate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) return false
        firstBindGate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
        if (current.m5Binding == null) mutableState.value = ProfilePairingRuntimeState()
        return true
    }

    /** Finish a confirmed rotation or an unsent journal write, retaining only live trusted discovery. */
    suspend fun finishPortableRotationGate(accountId: String): Boolean =
        BindingAuthorityWriteGate.serialized { finishPortableRotationGateLocked(accountId) }

    internal suspend fun finishPortableRotationGateLocked(accountId: String): Boolean {
        credentials.requireNoPortableEnrollment()
        val root = credentials.encryptedPortableAccountDocument()
        val current = settings.settings.first()
        if ((root != null && root.accountId != accountId) ||
            (current.portableAccountId != null && current.portableAccountId != accountId) ||
            (current.activeUserId != null && current.activeUserId.value != accountId)) return false
        if (!firstBindGate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) return false
        val awaiting = mutableState.value.pairing as? PairingState.AwaitingTrust
        if (current.m5Binding == null && awaiting != null && mutableState.value.trustConfirmed &&
            (awaiting.snapshot.expectedUserId == null || awaiting.snapshot.expectedUserId.value == accountId)) {
            return firstBindGate.transfer(FirstBindCeremonyOwner.PORTABLE_ACCOUNT, FirstBindCeremonyOwner.M5)
        }
        firstBindGate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
        if (current.m5Binding == null) mutableState.value = ProfilePairingRuntimeState()
        return true
    }

    /** A verified, encrypted portable enrollment journal owns this ordinary binding commit. */
    suspend fun preparePortableEnrollment(snapshot: PairingFlowSnapshot, identitySpki: ByteArray, recovering: Boolean): Boolean {
        val current = settings.settings.first()
        if (current.m5PendingExchangeCheckpoint != null || current.m5AdmissionCheckpoint != null ||
            credentials.hasPublicAccessPendingRegistration() || credentials.hasSelfDevicePairingPendingRecipient() ||
            credentials.hasAccountRecoveryPendingRecipient()) return false
        if (current.m5Binding != null && current.m5Binding.bindingCommitId != snapshot.bindingCommitId) return false
        val root = credentials.encryptedPortableAccountDocument() ?: return false
        if (root.accountId != snapshot.expectedUserId?.value ||
            (current.portableAccountId != null && current.portableAccountId != root.accountId)) return false
        if (!recovering) {
            val awaiting = mutableState.value.pairing as? PairingState.AwaitingTrust ?: return false
            if (!mutableState.value.trustConfirmed || awaiting.snapshot.generationId != snapshot.generationId) return false
            if (!firstBindGate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT) &&
                !firstBindGate.transfer(FirstBindCeremonyOwner.M5, FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) return false
        }
        if (!firstBindGate.reserve(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) return false
        port.seedTrustedIdentity(TrustedServerIdentity(snapshot.expectedServerInstanceId, snapshot.expectedIdentityEpoch,
            snapshot.expectedIdentityThumbprintSha256), identitySpki.copyOf())
        registerOrigin(snapshot.serverProfileId, snapshot.apiOrigin)
        mutableState.value = mutableState.value.copy(pairing = PairingState.ExchangingInvitation(snapshot), identityPublicKeySpki = identitySpki.copyOf())
        return true
    }

    /** Caller erased the exact journal only after a pinned server declared its outcome expired. */
    suspend fun releaseExpiredPortableEnrollment(snapshot: PairingFlowSnapshot): Boolean = BindingAuthorityWriteGate.serialized {
        credentials.requireNoPortableEnrollment()
        if (settings.settings.first().m5Binding != null) return@serialized false
        val exchanging = mutableState.value.pairing as? PairingState.ExchangingInvitation
        if (exchanging != null && (exchanging.snapshot.generationId != snapshot.generationId ||
                exchanging.snapshot.bindingCommitId != snapshot.bindingCommitId)) return@serialized false
        if (!firstBindGate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) return@serialized false
        firstBindGate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
        mutableState.value.identityPublicKeySpki?.fill(0)
        mutableState.value = ProfilePairingRuntimeState()
        true
    }

    /** Successful server root rotation retires the captured old session, keeping account and data. */
    suspend fun detachAfterPortableRootRotation(
        accountId: String,
        expectedProfile: ServerProfileId,
        expectedCommit: String,
    ): Boolean = BindingAuthorityWriteGate.serialized {
        if (!detachAfterPortableRootRotationLocked(accountId, expectedProfile, expectedCommit)) return@serialized false
        firstBindGate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
        true
    }

    internal suspend fun detachAfterPortableRootRotationLocked(
        accountId: String, expectedProfile: ServerProfileId, expectedCommit: String,
    ): Boolean {
        val root = credentials.encryptedPortableAccountDocument() ?: return false
        if (root.accountId != accountId) return false
        val current = settings.settings.first()
        if (current.m5Binding == null && current.activeServerProfileId == null && current.activeUserId == null) {
            mutableState.value = ProfilePairingRuntimeState()
            return true
        }
        if (current.activeUserId?.value != accountId) return false
        if (!clearLocalLocked(expectedProfile, expectedCommit, signOut = true)) return false
        mutableState.value = ProfilePairingRuntimeState()
        return true
    }

    suspend fun completePortableEnrollment(
        snapshot: PairingFlowSnapshot, alias: String, session: EnrollmentSession, identitySpki: ByteArray,
        verifyEnrollmentLocked: suspend () -> Unit,
        finishEnrollmentLocked: suspend (NonSecretSettings) -> Unit,
    ): Boolean {
        // Publishing the binding replaces the Compose subtree that submitted the password.
        // Finish only the local commit under NonCancellable, never the network requests.
        val stored = try {
            withContext(NonCancellable) {
                BindingAuthorityWriteGate.serialized {
                    if (!firstBindGate.isReservedBy(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)) return@serialized false
                    // A recreated activity can already own a different request for this same account.
                    verifyEnrollmentLocked()
                    mutableState.value = mutableState.value.copy(pairing = PairingState.ExchangingInvitation(snapshot))
                    val committed = persistBindingLocked(snapshot, alias, session, identitySpki, "KEEP_LOCAL",
                        preservePublicRegistration = false, externalCeremony = FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
                    if (committed) finishEnrollmentLocked(settings.settings.first())
                    committed
                }
            }
        } finally {
            // Stale replies never reach persistBindingLocked, which normally clears these buffers.
            session.accessToken.fill(0)
            session.refreshToken.fill(0)
        }
        if (!stored) return false
        // The pairing owner outlives the old account form. Its cancellation still stops I/O.
        scope.launch(Dispatchers.IO) {
            try {
                refreshCapabilities(snapshot, session.sessionId, false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrentExchange(snapshot)) blocked(PairingFailure.SERVER_UNAVAILABLE)
            } finally {
                firstBindGate.release(FirstBindCeremonyOwner.PORTABLE_ACCOUNT)
            }
        }.join()
        return true
    }

    suspend fun completeAccountRecovery(
        snapshot: PairingFlowSnapshot, keyAlias: String, session: EnrollmentSession,
        verifiedIdentitySpki: ByteArray,
        ceremony: FirstBindCeremonyOwner = FirstBindCeremonyOwner.ACCOUNT_RECOVERY,
    ): Boolean {
        require(ceremony in setOf(FirstBindCeremonyOwner.ACCOUNT_RECOVERY, FirstBindCeremonyOwner.ACCOUNT_DELETE_CANCEL))
        requireNotNull(snapshot.expectedUserId); requireNotNull(snapshot.expectedDeviceId); requireNotNull(snapshot.bindingCommitId)
        if (!firstBindGate.isReservedBy(ceremony)) {
            session.accessToken.fill(0); session.refreshToken.fill(0)
            return false
        }
        registerOrigin(snapshot.serverProfileId, snapshot.apiOrigin)
        mutableState.value = ProfilePairingRuntimeState(pairing = PairingState.ExchangingInvitation(snapshot))
        val stored = persistBinding(snapshot, keyAlias, session, verifiedIdentitySpki, "KEEP_LOCAL",
            externalCeremony = ceremony)
        if (stored) refreshCapabilities(snapshot, session.sessionId, false)
        return stored
    }

    private suspend fun persistBinding(
        snapshot: PairingFlowSnapshot,
        alias: String,
        session: EnrollmentSession,
        identitySpki: ByteArray?,
        localDecision: String,
        preservePublicRegistration: Boolean = false,
        externalCeremony: FirstBindCeremonyOwner? = null,
    ): Boolean = BindingAuthorityWriteGate.serialized {
        persistBindingLocked(
            snapshot,
            alias,
            session,
            identitySpki,
            localDecision,
            preservePublicRegistration,
            externalCeremony,
        )
    }

    private suspend fun persistBindingLocked(
        snapshot: PairingFlowSnapshot,
        alias: String,
        session: EnrollmentSession,
        identitySpki: ByteArray?,
        localDecision: String,
        preservePublicRegistration: Boolean,
        externalCeremony: FirstBindCeremonyOwner?,
    ): Boolean {
        val commit = requireNotNull(snapshot.bindingCommitId)
        val preserveReplay = preservePublicRegistration || externalCeremony != null
        return try {
            require(!snapshot.serverProfileId.isReservedCredentialProfile()) { "RESERVED_CREDENTIAL_PROFILE" }
            if (externalCeremony != null) {
                if (!firstBindGate.isReservedBy(externalCeremony)) return false
                val current = settings.settings.first()
                val binding = current.m5Binding
                val sameBinding = binding?.bindingCommitId == commit &&
                    current.activeServerProfileId == snapshot.serverProfileId &&
                    current.activeUserId == snapshot.expectedUserId && current.deviceId == snapshot.expectedDeviceId &&
                    binding.deviceKeyAlias == alias
                val empty = binding == null && current.activeServerProfileId == null &&
                    current.activeUserId == null && current.deviceId == null &&
                    current.m5PendingExchangeCheckpoint == null && current.m5AdmissionCheckpoint == null
                if (!empty && !sameBinding) return false
                val pending = when (externalCeremony) {
                    FirstBindCeremonyOwner.PORTABLE_ACCOUNT -> credentials.hasPortableAccountPendingEnrollment()
                    FirstBindCeremonyOwner.SELF_DEVICE_PAIRING -> credentials.hasSelfDevicePairingPendingRecipient()
                    FirstBindCeremonyOwner.ACCOUNT_RECOVERY -> credentials.hasOrdinaryAccountRecoveryPendingRecipient()
                    FirstBindCeremonyOwner.ACCOUNT_DELETE_CANCEL -> credentials.hasAccountDeletionPendingRecipient()
                    else -> false
                }
                if (!pending) return false
            }
            val before = settings.settings.first()
            if (externalCeremony != FirstBindCeremonyOwner.PORTABLE_ACCOUNT) credentials.requireNoPortableEnrollment()
            val root = credentials.encryptedPortableAccountDocument()
            if ((root != null && root.accountId != snapshot.expectedUserId?.value) ||
                (before.portableAccountId != null && before.portableAccountId != snapshot.expectedUserId?.value)) {
                reportSafeError("ACCOUNT_IDENTITY_CONFLICT")
                return false
            }
            val publicPending = if (preservePublicRegistration) {
                val encrypted = requireNotNull(credentials.read(snapshot.serverProfileId)) {
                    "ACCOUNT_REGISTRATION_PENDING_MISSING"
                }
                try {
                    SessionCredentialEnvelopeCodec.decode(encrypted).also { pending ->
                        require(pending.refreshPending)
                        requireNotNull(pending.publicAccessPendingRegistrationId)
                        requireNotNull(pending.publicAccessPendingCanonicalRequest)
                        requireNotNull(pending.publicAccessPendingSuccessorRefreshToken)
                    }
                } finally {
                    encrypted.fill(0)
                }
            } else {
                null
            }
            val envelope = SessionCredentialEnvelope(
                accessToken = session.accessToken.toString(StandardCharsets.UTF_8),
                refreshToken = session.refreshToken.toString(StandardCharsets.UTF_8),
                generation = session.sessionGeneration,
                refreshPending = publicPending != null,
                bindingCommitId = commit,
                sessionId = session.sessionId,
                sessionFamilyId = session.sessionFamilyId,
                sessionGeneration = session.sessionGeneration,
                m5PendingMaterializationRequest = if (localDecision == "REVIEW_SELECTED") {
                    materializationRequest(snapshot, session)
                } else {
                    null
                },
                publicAccessPendingRegistrationId = publicPending?.publicAccessPendingRegistrationId,
                publicAccessPendingCanonicalRequest = publicPending?.publicAccessPendingCanonicalRequest,
                publicAccessPendingSuccessorRefreshToken = publicPending?.publicAccessPendingSuccessorRefreshToken,
            )
            if (!isCurrentExchange(snapshot)) return false
            // Secret/session state is durable first. PA2 replay evidence stays in the same envelope
            // until the non-secret binding is durably committed below.
            val encodedEnvelope = SessionCredentialEnvelopeCodec.encode(envelope)
            try {
                writeProfileCredentials(snapshot.serverProfileId, encodedEnvelope)
            } finally {
                encodedEnvelope.fill(0)
            }
            if (!isCurrentExchange(snapshot)) {
                if (!preserveReplay) clearProfileCredentials(snapshot.serverProfileId)
                return false
            }
            val spki = requireNotNull(identitySpki) { "M5_IDENTITY_EVIDENCE_MISSING" }
            var stored = false
            settings.mutate { current ->
                if (
                    current.m5CancelledPairingGenerationId == snapshot.generationId ||
                    !isCurrentExchange(snapshot)
                ) {
                    current
                } else {
                    stored = true
                    current.copy(
                        activeServerProfileId = snapshot.serverProfileId,
                        activeUserId = requireNotNull(snapshot.expectedUserId),
                        deviceId = requireNotNull(snapshot.expectedDeviceId),
                        accountSignedOut = false,
                        signedInDeviceKeys = current.signedInDeviceKeys + (signedInDeviceKeyScope(
                            snapshot.expectedServerInstanceId, snapshot.expectedIdentityThumbprintSha256,
                            requireNotNull(snapshot.expectedUserId),
                        ) to alias),
                        serverBaseUrl = snapshot.apiOrigin,
                        streamBaseUrl = snapshot.streamOrigin,
                        m5Binding = M5BindingCheckpoint(
                            commit,
                            snapshot.expectedServerInstanceId,
                            snapshot.expectedIdentityEpoch,
                            snapshot.expectedIdentityThumbprintSha256,
                            alias,
                            session.sessionId,
                            session.sessionFamilyId,
                            session.sessionGeneration,
                        ),
                        m5TrustEvidence = current.m5TrustEvidence?.let { existing -> existing.copy(
                            identityPublicKeySpkiB64 = Base64.getEncoder().encodeToString(spki),
                            serverLabelHint = mutableState.value.serverLabel ?: existing.serverLabelHint,
                        ) } ?: M5TrustEvidence(
                            identityPublicKeySpkiB64 = Base64.getEncoder().encodeToString(spki),
                            serverLabelHint = mutableState.value.serverLabel,
                        ),
                        m5LocalDataDecision = localDecision,
                        accountRecoverySetup = current.accountRecoverySetup?.takeIf {
                            it.serverInstanceId == snapshot.expectedServerInstanceId &&
                                it.accountId == requireNotNull(snapshot.expectedUserId).value && it.bindingCommitId == commit
                        } ?: if (preservePublicRegistration) AccountRecoverySetupCheckpoint(
                            snapshot.expectedServerInstanceId, requireNotNull(snapshot.expectedUserId).value, commit,
                        ) else null,
                        m5PendingExchangeCheckpoint = null,
                    )
                }
            }
            if (!stored && !preserveReplay) clearProfileCredentials(snapshot.serverProfileId)
            if (stored && !isCurrentExchange(snapshot)) {
                if (preserveReplay) return false
                settings.mutate { current -> current.clearBinding(snapshot) }
                clearProfileCredentials(snapshot.serverProfileId)
                runCatching { deviceKeys.delete(alias) }
                return false
            }
            if (stored && preservePublicRegistration) {
                val cleanEnvelope = envelope.copy(
                    refreshPending = false,
                    publicAccessPendingRegistrationId = null,
                    publicAccessPendingCanonicalRequest = null,
                    publicAccessPendingSuccessorRefreshToken = null,
                )
                val encodedClean = SessionCredentialEnvelopeCodec.encode(cleanEnvelope)
                try {
                    writeProfileCredentials(snapshot.serverProfileId, encodedClean)
                } finally {
                    encodedClean.fill(0)
                }
            }
            stored
        } catch (failure: Exception) {
            // A cancelled or failed settings write may already have committed. Journal-backed
            // ceremonies reconcile the credential-first pair locally before any server replay.
            if (failure is CancellationException) throw failure
            if (!preserveReplay) {
                runCatching { clearProfileCredentials(snapshot.serverProfileId) }
            }
            blocked(PairingFailure.SERVER_UNAVAILABLE)
            false
        } finally {
            session.accessToken.fill(0)
            session.refreshToken.fill(0)
        }
    }

    private fun NonSecretSettings.clearBinding(snapshot: PairingFlowSnapshot?): NonSecretSettings {
        val commit = snapshot?.bindingCommitId ?: return this
        if (m5Binding?.bindingCommitId != commit) return this
        return copy(
            activeServerProfileId = null,
            activeUserId = null,
            deviceId = null,
            serverBaseUrl = null,
            streamBaseUrl = null,
            m5Binding = null,
            m5TrustEvidence = null,
            m5LocalDataDecision = null,
        )
    }

    private suspend fun refreshCapabilities(
        snapshot: PairingFlowSnapshot,
        sessionId: String,
        requireLocalDataChoice: Boolean = true,
        allowRejectedSessionRotation: Boolean = true,
        retryEstablishedTransport: Boolean = false,
    ) {
        val current = settings.settings.first()
        val key = current.profileBindingKey() ?: return
        if (!isCurrentExchange(snapshot) || !current.matchesBinding(snapshot)) return
        registerOrigin(snapshot.serverProfileId, snapshot.apiOrigin)
        if (!prepareSession(snapshot, sessionId, key)) return
        var response = port.capabilities(snapshot.serverProfileId, snapshot)
        if (retryEstablishedTransport && response is PairingNetworkResult.Failure &&
            response.code == "server_unavailable" && (response.retryAfterMs ?: 0) <= 2_000 &&
            (response.connectionIssue == null || response.isServerUnavailable())) {
            kotlinx.coroutines.delay(maxOf(500, response.retryAfterMs ?: 0))
            if (!stillRecoveringBinding(snapshot, key)) return
            response = port.capabilities(snapshot.serverProfileId, snapshot)
        }
        when (response) {
            is PairingNetworkResult.Failure -> {
                if (!stillRecoveringBinding(snapshot, key)) return
                if (response.code == "authentication_required" && allowRejectedSessionRotation) {
                    rotateRejectedSession(snapshot, sessionId, key)?.let { rotated ->
                        refreshCapabilities(
                            rotated.snapshot,
                            rotated.sessionId,
                            requireLocalDataChoice,
                            allowRejectedSessionRotation = false,
                        )
                    }
                } else {
                    val failure = response.code.failure()
                    blockExchange(snapshot, key, failure, response.connectionIssue,
                        sessionId.takeIf { failure == PairingFailure.SERVER_UNAVAILABLE && response.isServerUnavailable() })
                }
            }
            is PairingNetworkResult.Success -> {
                val next = try {
                    commitCapabilities(snapshot, key, response.value, requireLocalDataChoice)
                } finally {
                    response.value.signedPayload.fill(0)
                }
                if (next == null) return
                firstBindGate.release(FirstBindCeremonyOwner.M5)
                firstBindGate.release(FirstBindCeremonyOwner.PUBLIC_ACCESS)
                refreshDeviceList(next)
            }
        }
    }

    /** Recheck both the durable owner and this attempt. A newer attempt may use the same binding. */
    private suspend fun commitCapabilities(
        snapshot: PairingFlowSnapshot,
        key: String,
        document: CapabilityDocument,
        requireLocalDataChoice: Boolean,
    ): PairingState.Connected? = BindingAuthorityWriteGate.serialized {
        if (!stillRecoveringBinding(snapshot, key)) return@serialized null
        var reduced: PairingState? = null
        settings.mutate { latest ->
            val evidence = latest.m5TrustEvidence ?: return@mutate latest
            if (!isCurrentExchange(snapshot) || latest.profileBindingKey() != key) return@mutate latest
            val result = PairingReducer.applyCapabilities(
                mutableState.value.pairing, snapshot, document.state, evidence.capabilityRevisionHighWater,
                System.currentTimeMillis(),
            )
            reduced = result
            if (result !is PairingState.Connected) return@mutate latest
            latest.copy(m5TrustEvidence = evidence.copy(
                capabilitySignedPayloadB64 = Base64.getEncoder().encodeToString(document.signedPayload),
                capabilityPayloadSha256 = document.payloadSha256,
                capabilityRevisionHighWater = document.state.revision,
            ))
        }
        val next = reduced ?: return@serialized null
        val saved = settings.settings.first()
        val previous = mutableState.value
        if (saved.profileBindingKey() != key ||
            (previous.pairing as? PairingState.ExchangingInvitation)?.snapshot != snapshot) return@serialized null
        if (next !is PairingState.Connected) {
            mutableState.compareAndSet(previous, previous.copy(pairing = next))
            return@serialized null
        }
        val connected = ProfilePairingRuntimeState(
            pairing = next,
            localDataChoiceRequired = requireLocalDataChoice,
            canCreateInvitation = "createEnrollmentInvitation" in document.state.supportedOperations,
            canReenrollTrustedDevice = "reenrollTrustedDevice" in document.state.supportedOperations,
            serverLabel = saved.m5TrustEvidence?.serverLabelHint,
            accountLabel = previous.accountLabel,
        )
        next.takeIf { mutableState.compareAndSet(previous, connected) }
    }

    private fun refreshDeviceList(connected: PairingState.Connected) {
        val previous = mutableState.value.devices
        scope.launch {
            if (mutableState.value.pairing !== connected) return@launch
            try { loadDeviceList(connected, previous) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { reportSafeError("PAIRING_DEVICE_LIST_UNAVAILABLE") }
        }
    }

    private suspend fun loadDeviceList(connected: PairingState.Connected, previous: List<DeviceSummary>) {
        val snapshot = connected.snapshot
        val devices = (port.devices(snapshot.serverProfileId) as? PairingNetworkResult.Success)?.value?.take(100) ?: return
        if (mutableState.value.pairing !== connected) return
        // A device registration can outlive a session. Two registrations can share a name.
        val counts = (port.sessions(snapshot.serverProfileId) as? PairingNetworkResult.Success)?.value?.let { sessions ->
            sessions.distinctBy { it.sessionId }.groupingBy { it.deviceId }.eachCount()
        }
        val installations = devices.distinctBy { it.deviceId }.map {
            it.copy(
                current = it.deviceId == snapshot.expectedDeviceId,
                authorizationCount = counts?.getOrDefault(it.deviceId, 0),
            )
        }
        mutableState.update { state ->
            // A later revocation can replace the list while this same profile stays connected.
            if (state.pairing !== connected || state.devices !== previous) state else state.copy(
                devices = installations,
                deviceLabel = installations.firstOrNull { it.current }?.label ?: state.deviceLabel,
            )
        }
    }

    /** A process-local owner is insufficient: uncertain PA2 evidence must exclude M5 after restart. */
    private suspend fun reserveM5FirstBind(): Boolean {
        if (!firstBindGate.reserve(FirstBindCeremonyOwner.M5)) return false
        val publicPending = runCatching {
            credentials.requirePortableAccountCompatible(allowUnknownAccount = true)
            credentials.hasPublicAccessPendingRegistration() || credentials.hasSelfDevicePairingPendingRecipient() || credentials.hasAccountRecoveryPendingRecipient() || credentials.hasPortableAccountPendingEnrollment()
        }.getOrElse {
            firstBindGate.release(FirstBindCeremonyOwner.M5)
            blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
            return false
        }
        if (publicPending) {
            firstBindGate.release(FirstBindCeremonyOwner.M5)
            blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
            return false
        }
        return true
    }

    /** Retry the secret-erasure write when PA2 binding committed before the prior process died. */
    private suspend fun clearPublicPendingAfterDurableBinding(current: NonSecretSettings): Boolean =
        BindingAuthorityWriteGate.serialized {
            val binding = current.m5Binding ?: return@serialized true
            val profile = current.activeServerProfileId ?: run {
                blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
                return@serialized false
            }
            val active = settings.settings.first()
            if (active.activeServerProfileId != profile || active.m5Binding != binding) {
                return@serialized true
            }
            val material = runCatching { credentials.read(profile) }.getOrElse {
                blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
                return@serialized false
            } ?: return@serialized true
            try {
                val envelope = SessionCredentialEnvelopeCodec.decode(material)
                if (envelope.publicAccessPendingRegistrationId == null) return@serialized true
                if (
                    envelope.bindingCommitId != binding.bindingCommitId ||
                    envelope.sessionId != binding.sessionId ||
                    envelope.sessionFamilyId != binding.sessionFamilyId ||
                    envelope.sessionGeneration != binding.sessionGeneration ||
                    envelope.refreshToken == null
                ) {
                    blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
                    return@serialized false
                }
                val clean = envelope.copy(
                    refreshPending = false,
                    publicAccessPendingRegistrationId = null,
                    publicAccessPendingCanonicalRequest = null,
                    publicAccessPendingSuccessorRefreshToken = null,
                )
                val encoded = SessionCredentialEnvelopeCodec.encode(clean)
                try {
                    writeProfileCredentials(profile, encoded)
                    true
                } finally {
                    encoded.fill(0)
                }
            } catch (_: Exception) {
                // Corrupt active authority is an unbinding boundary, not merely a UI error.
                purgeRecommendationContext(profile)
                clearProfileCredentials(profile)
                settings.mutate { latest ->
                    if (latest.activeServerProfileId == profile && latest.m5Binding == binding) {
                        latest.copy(
                            activeServerProfileId = null,
                            activeUserId = null,
                            deviceId = null,
                            m5Binding = null,
                            m5TrustEvidence = null,
                            m5LocalDataDecision = null,
                            m5PendingExchangeCheckpoint = null,
                        )
                    } else {
                        latest
                    }
                }
                blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
                false
            } finally {
                material.fill(0)
            }
        }

    private suspend fun stillRecoveringBinding(snapshot: PairingFlowSnapshot, key: String): Boolean {
        val current = settings.settings.first()
        return isCurrentExchange(snapshot) && current.matchesBinding(snapshot) && current.profileBindingKey() == key
    }

    private suspend fun blockExchange(
        snapshot: PairingFlowSnapshot, key: String, failure: PairingFailure, issue: PairingConnectionIssue? = null,
        unreachableSessionId: String? = null,
    ) = BindingAuthorityWriteGate.serialized {
        if (!stillRecoveringBinding(snapshot, key)) return@serialized
        mutableState.update { previous ->
            if ((previous.pairing as? PairingState.ExchangingInvitation)?.snapshot != snapshot) previous
            else previous.copy(
                pairing = PairingState.Blocked(failure), pendingLifecycle = null, connectionIssue = issue,
                recheckBinding = snapshot.takeIf {
                    failure == PairingFailure.SERVER_UNAVAILABLE && issue?.canRecheckBinding() != false
                },
                unreachableBinding = snapshot.takeIf { unreachableSessionId != null },
                unreachableSessionId = unreachableSessionId,
            )
        }
    }

    private suspend fun prepareSession(snapshot: PairingFlowSnapshot, sessionId: String, key: String): Boolean = try {
        sessionCredentials(snapshot).access(snapshot.serverProfileId).close()
        stillRecoveringBinding(snapshot, key)
    } catch (failure: kotlinx.coroutines.CancellationException) { throw failure }
    catch (failure: java.io.IOException) {
        blockExchange(snapshot, key, PairingFailure.SERVER_UNAVAILABLE, failure.rotationIssue(),
            unreachableSessionId = sessionId.takeIf { failure.isServerUnreachable() })
        false
    }
    catch (_: Exception) { blockExchange(snapshot, key, PairingFailure.AUTH_ATTENTION_REQUIRED); false }

    private fun sessionCredentials(snapshot: PairingFlowSnapshot) = RefreshingSessionCredentials(
        snapshot.apiOrigin.trimEnd('/') + "/api/v1", credentials, m5Rotation = rotationClient,
    )

    private suspend fun rotateRejectedSession(
        snapshot: PairingFlowSnapshot,
        rejectedSessionId: String,
        key: String,
    ): RotatedSession? = try {
        val rejectedGeneration = BindingAuthorityWriteGate.serialized {
            val current = settings.settings.first()
            val checkpoint = current.m5Binding ?: throw SessionRequiredException()
            if (!isCurrentExchange(snapshot) || !current.matchesBinding(snapshot) || current.profileBindingKey() != key
            ) throw SessionRequiredException()
            val bytes = credentials.read(snapshot.serverProfileId) ?: throw SessionRequiredException()
            try {
                val envelope = SessionCredentialEnvelopeCodec.decode(bytes)
                if (envelope.bindingCommitId != checkpoint.bindingCommitId ||
                    envelope.sessionFamilyId != checkpoint.sessionFamilyId
                ) throw SessionRequiredException()
                // Another caller may already have replaced the rejected bearer.
                if (envelope.sessionId == rejectedSessionId) envelope.generation else null
            } finally { bytes.fill(0) }
        }
        val provider = sessionCredentials(snapshot)
        if (rejectedGeneration == null) provider.access(snapshot.serverProfileId).close()
        else provider.refreshAfterRejection(snapshot.serverProfileId, rejectedGeneration).close()
        val latest = settings.settings.first()
        val checkpoint = latest.m5Binding ?: throw SessionRequiredException()
        if (!isCurrentExchange(snapshot) || !latest.matchesBinding(snapshot) || latest.profileBindingKey() != key
        ) throw SessionRequiredException()
        RotatedSession(snapshot, checkpoint.sessionId)
    } catch (failure: kotlinx.coroutines.CancellationException) { throw failure }
    catch (failure: java.io.IOException) {
        blockExchange(snapshot, key, PairingFailure.SERVER_UNAVAILABLE, failure.rotationIssue(),
            unreachableSessionId = rejectedSessionId.takeIf { failure.isServerUnreachable() })
        null
    }
    catch (_: Exception) { blockExchange(snapshot, key, PairingFailure.AUTH_ATTENTION_REQUIRED); null }

    private data class RotatedSession(
        val snapshot: PairingFlowSnapshot,
        val sessionId: String,
    )

    private suspend fun clearLocal(
        profile: ServerProfileId,
        expectedCommit: String? = null,
        verifiedRootThumbprint: String? = null,
        signOut: Boolean = false,
    ): Boolean =
        BindingAuthorityWriteGate.serialized {
            // A root created/rotated while a lifecycle response was in flight needs a fresh proof.
            if (credentials.encryptedPortableAccountDocument()?.keyThumbprint != verifiedRootThumbprint) return@serialized false
            if (signOut && signOutBlocked(settings.settings.first())) return@serialized false
            clearLocalLocked(profile, expectedCommit, signOut)
        }

    /** Local logout is available offline and never signs out any other device. */
    internal suspend fun signOutOnDevice(profile: ServerProfileId?, expectedCommit: String?): Boolean =
        BindingAuthorityWriteGate.serialized {
            val current = settings.settings.first()
            if (current.activeServerProfileId != profile || current.m5Binding?.bindingCommitId != expectedCommit ||
                current.m5AdmissionCheckpoint != null || current.m5PendingExchangeCheckpoint != null) return@serialized false
            // A stale local-only dialog must not bypass a newly restored portable session.
            val state = mutableState.value
            if (current.m5Binding != null && (state.pairing is PairingState.Connected || state.unreachableServerOrigin != null) &&
                (current.portableAccountId != null || credentials.encryptedPortableAccountDocument() != null)
            ) return@serialized false
            if (profile == null) {
                settings.mutate { it.copy(accountSignedOut = true) }
            } else if (!clearLocalLocked(profile, expectedCommit, signOut = true)) {
                return@serialized false
            }
            mutableState.value = ProfilePairingRuntimeState()
            true
        }

    private suspend fun clearLocalLocked(
        profile: ServerProfileId,
        expectedCommit: String?,
        signOut: Boolean = false,
    ): Boolean {
        val captured = settings.settings.first()
        if (expectedCommit != null && (captured.activeServerProfileId != profile || captured.m5Binding?.bindingCommitId != expectedCommit)) return false
        // Purge while the old binding is still known. The shared gate prevents an in-flight
        // pack fetch from committing until settings have become inactive below.
        purgeRecommendationContext(profile)
        clearProfileCredentials(profile)
        settings.mutate { current ->
            if (current.activeServerProfileId == profile) {
                val rememberedKey = current.m5Binding?.let { binding ->
                    current.activeUserId?.let { account ->
                        signedInDeviceKeyScope(binding.serverInstanceId, binding.identityThumbprintSha256, account) to binding.deviceKeyAlias
                    }
                }
                current.copy(
                    signedInDeviceKeys = rememberedKey?.let { current.signedInDeviceKeys + it } ?: current.signedInDeviceKeys,
                    activeServerProfileId = null,
                    activeUserId = null,
                    deviceId = null,
                    m5Binding = null,
                    m5TrustEvidence = null,
                    m5LocalDataDecision = null,
                    m5PendingExchangeCheckpoint = null,
                    accountSignedOut = current.accountSignedOut || signOut,
                )
            } else {
                current.copy(m5PendingExchangeCheckpoint = null)
            }
        }
        return true
    }

    private suspend fun persistPendingExchange(
        snapshot: PairingFlowSnapshot,
        alias: String,
        invitation: Invitation,
        command: EnrollmentExchangeCommand,
        localDecision: String,
        selectedLocalChangeIds: List<String>,
    ): Boolean = try {
        require(!snapshot.serverProfileId.isReservedCredentialProfile()) { "RESERVED_CREDENTIAL_PROFILE" }
        if (!isCurrentExchange(snapshot)) return false
        val request = buildJsonObject {
            put("invitation_id", invitation.id)
            put(
                "invitation_secret",
                Base64.getUrlEncoder().withoutPadding().encodeToString(invitation.secret),
            )
            put("binding_commit_id", requireNotNull(snapshot.bindingCommitId))
            put("exchange_id", requireNotNull(snapshot.operationId))
            put("generation_id", snapshot.generationId)
            put("client_nonce_b64url", command.clientNonceB64Url)
            put("device_name", command.deviceName)
            put("next_refresh_token_sha256", command.nextRefreshTokenSha256)
            put("local_data_decision", localDecision)
            put("selected_local_change_ids", buildJsonArray {
                selectedLocalChangeIds.forEach { id ->
                    add(kotlinx.serialization.json.JsonPrimitive(id))
                }
            })
        }.toString()
        val encrypted = SessionCredentialEnvelope(
            accessToken = "pending", refreshToken = null, generation = 0, refreshPending = true,
            m5PendingExchangeId = requireNotNull(snapshot.operationId), m5PendingExchangeRequest = request,
            m5PendingExchangeSuccessorRefreshToken = command.nextRefreshToken.toString(StandardCharsets.US_ASCII),
        )
        val encoded = SessionCredentialEnvelopeCodec.encode(encrypted)
        try { writeProfileCredentials(snapshot.serverProfileId, encoded) } finally { encoded.fill(0) }
        if (!isCurrentExchange(snapshot)) {
            clearProfileCredentials(snapshot.serverProfileId)
            return false
        }
        val checkpoint = "v1|${snapshot.serverProfileId.value}|${snapshot.generationId}|${snapshot.apiOrigin}|${snapshot.streamOrigin}|${snapshot.expectedServerInstanceId}|${snapshot.expectedIdentityEpoch}|${snapshot.expectedIdentityThumbprintSha256}|${snapshot.expectedUserId?.value}|$alias|${snapshot.bindingCommitId}|${snapshot.operationId}"
        val spki = requireNotNull(mutableState.value.identityPublicKeySpki) {
            "M5_IDENTITY_EVIDENCE_MISSING"
        }
        var stored = false
        settings.mutate { current ->
            if (
                current.m5CancelledPairingGenerationId == snapshot.generationId ||
                !isCurrentExchange(snapshot)
            ) {
                current
            } else {
                stored = true
                current.copy(
                    m5PendingExchangeCheckpoint = checkpoint,
                    m5TrustEvidence = M5TrustEvidence(
                        identityPublicKeySpkiB64 = Base64.getEncoder().encodeToString(spki),
                        serverLabelHint = mutableState.value.serverLabel,
                    ),
                )
            }
        }
        if (!stored) clearProfileCredentials(snapshot.serverProfileId)
        stored
    } catch (_: Exception) {
        runCatching { clearProfileCredentials(snapshot.serverProfileId) }
        settings.mutate { current ->
            val currentGeneration = current.m5PendingExchangeCheckpoint?.split('|')?.getOrNull(2)
            if (currentGeneration == snapshot.generationId) {
                current.copy(
                    m5PendingExchangeCheckpoint = null,
                    m5TrustEvidence = if (current.m5Binding == null) null else current.m5TrustEvidence,
                )
            } else {
                current
            }
        }
        if (isCurrentExchange(snapshot)) blocked(PairingFailure.SERVER_UNAVAILABLE)
        false
    }

    private suspend fun recoverPendingExchange(current: app.autplay.data.settings.NonSecretSettings, checkpoint: String): Boolean {
        var pendingProfile: ServerProfileId? = null
        return try {
        val p = checkpoint.split('|'); require(p.size == 12 && p[0] == "v1")
        val profile = ServerProfileId(p[1]); pendingProfile = profile
        require(!profile.isReservedCredentialProfile()) { "RESERVED_CREDENTIAL_PROFILE" }
        if (current.m5CancelledPairingGenerationId == p[2]) return clearPending(profile)
        val material = credentials.read(profile) ?: return clearPending(profile)
        val pending = try { SessionCredentialEnvelopeCodec.decode(material) } finally { material.fill(0) }
        require(pending.refreshPending && pending.m5PendingExchangeId == p[11])
        val request = Json.parseToJsonElement(requireNotNull(pending.m5PendingExchangeRequest)).jsonObject
        fun value(name: String) = requireNotNull(request[name]).jsonPrimitive.content
        val localDecision = value("local_data_decision")
        require(localDecision in setOf("KEEP_LOCAL", "REVIEW_SELECTED"))
        val selected = requireNotNull(request["selected_local_change_ids"]).jsonArray
            .map { element -> element.jsonPrimitive.content.also(::LocalId) }
        require(selected.size <= M5MaterializationConsent.MAX_SELECTION)
        require(selected.distinct().size == selected.size)
        require((localDecision == "KEEP_LOCAL" && selected.isEmpty()) || (localDecision == "REVIEW_SELECTED" && selected.isNotEmpty()))
        val snapshot = PairingFlowSnapshot(
            generationId = p[2],
            apiOrigin = p[3],
            streamOrigin = p[4],
            serverProfileId = profile,
            expectedServerInstanceId = p[5],
            expectedIdentityEpoch = p[6].toLong(),
            expectedIdentityThumbprintSha256 = p[7],
            expectedUserId = UserId(p[8]),
            expectedDeviceId = null,
            deviceKeyThumbprintSha256 = null,
            operationId = p[11],
            bindingCommitId = p[10],
            expectedDeviceName = value("device_name"),
            localDataDecision = localDecision,
            selectedLocalChangeIds = selected,
        )
        val alias = p[9]; require(deviceKeys.publicKeyThumbprintSha256(alias).isNotBlank())
        try {
            credentials.requirePortableAccountCompatible(snapshot.expectedUserId?.value)
            credentials.markPortableServerEnrollmentAttempt(requireNotNull(snapshot.expectedUserId).value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Preserve the exact uncertain exchange on an authority conflict; never silently enroll anew.
            blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
            return true
        }
        require(value("binding_commit_id") == p[10] && value("exchange_id") == p[11])
        val evidence = requireNotNull(current.m5TrustEvidence)
        val identitySpki = Base64.getDecoder().decode(evidence.identityPublicKeySpkiB64)
        port.seedTrustedIdentity(
            TrustedServerIdentity(p[5], p[6].toLong(), p[7]),
            identitySpki.copyOf(),
        )
        val command = EnrollmentExchangeCommand(snapshot, value("invitation_id"), Base64.getUrlDecoder().decode(value("invitation_secret")), value("device_name"), requireNotNull(pending.m5PendingExchangeSuccessorRefreshToken).toByteArray(StandardCharsets.US_ASCII), value("next_refresh_token_sha256"), value("client_nonce_b64url"))
        mutableState.value = ProfilePairingRuntimeState(
            pairing = PairingState.ExchangingInvitation(snapshot),
            serverLabel = evidence.serverLabelHint,
        )
        when (val result = port.exchange(command)) {
            is PairingNetworkResult.Success -> {
                val session = result.value
                val bound = snapshot.copy(expectedDeviceId = session.deviceId, deviceKeyThumbprintSha256 = deviceKeys.publicKeyThumbprintSha256(alias))
                mutableState.value = mutableState.value.copy(
                    pairing = PairingState.ExchangingInvitation(bound),
                )
                if (!persistBinding(bound, alias, session, identitySpki, localDecision)) return true
                refreshCapabilities(bound, session.sessionId, false)
                if (selected.isNotEmpty()) applyMaterialization(bound, selected)
                true
            }
            is PairingNetworkResult.Failure -> { blocked(result.code.failure(), result.connectionIssue); true }
        }
        } catch (_: Exception) {
            clearPending(pendingProfile)
        }
    }

    private suspend fun writeProfileCredentials(profile: ServerProfileId, material: ByteArray) {
        require(!profile.isReservedCredentialProfile()) { "RESERVED_CREDENTIAL_PROFILE" }
        credentials.write(profile, material)
    }

    fun acknowledgeAccountDeletionDetach(bindingCommitId: String) {
        val connected = mutableState.value.pairing as? PairingState.Connected
        if (connected?.snapshot?.bindingCommitId == bindingCommitId) mutableState.value = ProfilePairingRuntimeState()
    }

    private suspend fun clearProfileCredentials(profile: ServerProfileId) {
        if (!profile.isReservedCredentialProfile()) credentials.clear(profile)
    }

    private suspend fun clearPending(profile: ServerProfileId?): Boolean {
        profile?.let { runCatching { clearProfileCredentials(it) } }
        settings.mutate {
            it.copy(
                m5PendingExchangeCheckpoint = null,
                m5TrustEvidence = if (it.m5Binding == null) null else it.m5TrustEvidence,
            )
        }
        blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)
        return true
    }

    private fun materializationRequest(
        snapshot: PairingFlowSnapshot,
        session: EnrollmentSession,
    ): String {
        require(snapshot.localDataDecision == "REVIEW_SELECTED")
        require(snapshot.selectedLocalChangeIds.isNotEmpty())
        return buildJsonObject {
            put("marker_version", 1)
            put("generation_id", snapshot.generationId)
            put("api_origin", snapshot.apiOrigin)
            put("stream_origin", snapshot.streamOrigin)
            put("server_profile_id", snapshot.serverProfileId.value)
            put("server_instance_id", snapshot.expectedServerInstanceId)
            put("identity_epoch", snapshot.expectedIdentityEpoch)
            put("identity_thumbprint_sha256", snapshot.expectedIdentityThumbprintSha256)
            put("user_id", requireNotNull(snapshot.expectedUserId).value)
            put("device_id", requireNotNull(snapshot.expectedDeviceId).value)
            put("device_key_thumbprint_sha256", requireNotNull(snapshot.deviceKeyThumbprintSha256))
            put("device_name", requireNotNull(snapshot.expectedDeviceName))
            put("exchange_id", requireNotNull(snapshot.operationId))
            put("binding_commit_id", requireNotNull(snapshot.bindingCommitId))
            put("session_id", session.sessionId)
            put("session_family_id", session.sessionFamilyId)
            put("session_generation", session.sessionGeneration)
            put("local_data_decision", snapshot.localDataDecision)
            put("selected_local_change_ids", buildJsonArray {
                snapshot.selectedLocalChangeIds.forEach { id ->
                    add(kotlinx.serialization.json.JsonPrimitive(id))
                }
            })
        }.toString()
    }

    private suspend fun loadPendingMaterialization(
        base: PairingFlowSnapshot,
        checkpoint: M5BindingCheckpoint,
    ): PendingMaterialization? {
        val material = credentials.read(base.serverProfileId)
            ?: throw IllegalStateException("M5_CREDENTIAL_MISSING")
        val secret = try {
            SessionCredentialEnvelopeCodec.decode(material)
        } finally {
            material.fill(0)
        }
        val request = secret.m5PendingMaterializationRequest ?: return null
        require(!secret.refreshPending)
        require(secret.bindingCommitId == checkpoint.bindingCommitId)
        require(secret.sessionId == checkpoint.sessionId)
        require(secret.sessionFamilyId == checkpoint.sessionFamilyId)
        require(secret.sessionGeneration == checkpoint.sessionGeneration)
        val root = Json.parseToJsonElement(request).jsonObject
        fun value(name: String) = requireNotNull(root[name]).jsonPrimitive.content
        require(value("marker_version") == "1")
        require(value("api_origin") == base.apiOrigin)
        require(value("stream_origin") == base.streamOrigin)
        require(value("server_profile_id") == base.serverProfileId.value)
        require(value("server_instance_id") == base.expectedServerInstanceId)
        require(value("identity_epoch").toLong() == base.expectedIdentityEpoch)
        require(value("identity_thumbprint_sha256") == base.expectedIdentityThumbprintSha256)
        require(value("user_id") == requireNotNull(base.expectedUserId).value)
        require(value("device_id") == requireNotNull(base.expectedDeviceId).value)
        require(value("binding_commit_id") == checkpoint.bindingCommitId)
        requireCanonicalUuid(value("session_id"))
        require(value("session_family_id") == checkpoint.sessionFamilyId)
        val consentGeneration = value("session_generation").toLong()
        require(consentGeneration in 0..checkpoint.sessionGeneration)
        if (consentGeneration == checkpoint.sessionGeneration) require(value("session_id") == checkpoint.sessionId)
        require(value("local_data_decision") == "REVIEW_SELECTED")
        val selected = requireNotNull(root["selected_local_change_ids"]).jsonArray.map { element ->
            element.jsonPrimitive.content.also(::LocalId)
        }
        val recovered = base.copy(
            generationId = value("generation_id"),
            operationId = value("exchange_id"),
            expectedDeviceName = value("device_name"),
            deviceKeyThumbprintSha256 = value("device_key_thumbprint_sha256"),
            localDataDecision = "REVIEW_SELECTED",
            selectedLocalChangeIds = selected,
        )
        require(deviceKeys.publicKeyThumbprintSha256(checkpoint.deviceKeyAlias) == recovered.deviceKeyThumbprintSha256)
        return PendingMaterialization(recovered, selected)
    }

    private suspend fun clearPendingMaterialization(
        snapshot: PairingFlowSnapshot,
        sessionId: String,
    ) = BindingAuthorityWriteGate.serialized {
        val active = settings.settings.first()
        require(
            active.activeServerProfileId == snapshot.serverProfileId &&
                active.m5Binding?.bindingCommitId == snapshot.bindingCommitId &&
                active.m5Binding?.sessionId == sessionId,
        ) { "M5_BINDING_NOT_ACTIVE" }
        val material = credentials.read(snapshot.serverProfileId)
            ?: throw IllegalStateException("M5_CREDENTIAL_MISSING")
        try {
            val current = SessionCredentialEnvelopeCodec.decode(material)
            if (current.m5PendingMaterializationRequest == null) return@serialized
            require(current.bindingCommitId == snapshot.bindingCommitId)
            require(current.sessionId == sessionId)
            val encoded = SessionCredentialEnvelopeCodec.encode(
                current.copy(m5PendingMaterializationRequest = null),
            )
            try {
                writeProfileCredentials(snapshot.serverProfileId, encoded)
            } finally {
                encoded.fill(0)
            }
        } finally {
            material.fill(0)
        }
    }

    private fun isCurrentDiscovery(snapshot: PairingFlowSnapshot): Boolean =
        (mutableState.value.pairing as? PairingState.CheckingDiscovery)?.snapshot?.generationId == snapshot.generationId

    private fun isCurrentExchange(snapshot: PairingFlowSnapshot): Boolean =
        (mutableState.value.pairing as? PairingState.ExchangingInvitation)?.snapshot == snapshot

    private fun blocked(failure: PairingFailure, issue: PairingConnectionIssue? = null) {
        mutableState.value = mutableState.value.copy(
            pairing = PairingState.Blocked(failure), pendingLifecycle = null, connectionIssue = issue,
            recheckBinding = null, unreachableBinding = null, unreachableSessionId = null,
        )
    }
    private fun pendingSnapshot(origin: String) = PairingFlowSnapshot(uuid(), origin, origin, ServerProfileId(uuid()), uuid(), 1, "0".repeat(64), null, null, null, null, null)
    private fun keyAlias(profile: ServerProfileId) = "autplay.m5.${profile.value}"
    private fun uuid() = UUID.randomUUID().toString()
    private fun sha256(value: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun String.failure() = when (this) {
        "server_identity_changed" -> PairingFailure.SERVER_IDENTITY_CHANGED
        "incompatible_api_major" -> PairingFailure.INCOMPATIBLE_API_MAJOR
        "capability_rollback_detected" -> PairingFailure.CAPABILITY_ROLLBACK_DETECTED
        "authentication_required", "auth_attention_required", "device_revoked", "session_revoked" -> PairingFailure.AUTH_ATTENTION_REQUIRED
        else -> PairingFailure.SERVER_UNAVAILABLE
    }

    private fun parseInvitation(raw: String): Invitation {
        require(raw.length <= 4096) { "INVITATION_TOO_LARGE" }
        val root = Json.parseToJsonElement(raw).jsonObject
        fun string(name: String) = requireNotNull(root[name]) { "INVITATION_INVALID" }.jsonPrimitive.content
        require(string("contract_version") == "v1" && string("schema_version") == "1")
        require(string("account_display_name").length in 1..120)
        require(string("secret_handling") == "DISPLAY_ONCE_NO_CLIPBOARD_NO_LOG_NO_EXPORT")
        require(Instant.parse(string("expires_at")).isAfter(Instant.now())) { "INVITATION_EXPIRED" }
        val secret = Base64.getUrlDecoder().decode(string("invitation_secret"))
        require(secret.size == 32) { "INVITATION_INVALID" }
        return Invitation(
            id = string("invitation_id").also(::requireCanonicalUuid), userId = UserId(string("user_id")),
            accountDisplayName = string("account_display_name"),
            apiOrigin = OriginNormalizer.normalize(string("api_origin"), allowUnsafeDevelopmentHttp), streamOrigin = OriginNormalizer.normalize(string("stream_origin"), allowUnsafeDevelopmentHttp),
            instanceId = string("server_instance_id").also(::requireCanonicalUuid), identityEpoch = string("identity_epoch").toLong().also { require(it >= 1) },
            thumbprint = string("identity_thumbprint_sha256").also(::requireSha256), secret = secret,
        )
    }

    private data class PendingEnrollment(
        val snapshot: PairingFlowSnapshot,
        val alias: String,
        val invitation: Invitation,
    )

    private data class PendingMaterialization(
        val snapshot: PairingFlowSnapshot,
        val selectedLocalChangeIds: List<String>,
    )

    private data class Invitation(
        val id: String,
        val userId: UserId,
        val accountDisplayName: String,
        val apiOrigin: String,
        val streamOrigin: String,
        val instanceId: String,
        val identityEpoch: Long,
        val thumbprint: String,
        val secret: ByteArray,
    )
}

data class ProfilePairingRuntimeState(
    val pairing: PairingState = PairingState.NotConnected,
    val devices: List<DeviceSummary> = emptyList(),
    val localDataChoiceRequired: Boolean = false,
    val pendingLifecycle: RuntimeLifecycleAction? = null,
    val serverLabel: String? = null,
    val accountLabel: String? = null,
    val deviceLabel: String? = null,
    val trustConfirmed: Boolean = false,
    val localReview: List<RuntimeLocalDataSummary>? = null,
    val applyingLocalReview: Boolean = false,
    val canCreateInvitation: Boolean = false,
    val canReenrollTrustedDevice: Boolean = false,
    val invitationPending: Boolean = false,
    val createdInvitationId: String? = null,
    /** Volatile display-once secret envelope; never persist, log, or save. */
    val createdInvitationEnvelope: String? = null,
    val lastUnknownLifecycle: LifecycleCommand? = null,
    val connectionIssue: PairingConnectionIssue? = null,
    /** In-memory discovery evidence, never sent to presentation. */
    val identityPublicKeySpki: ByteArray? = null,
    internal val unreachableBinding: PairingFlowSnapshot? = null,
    internal val unreachableSessionId: String? = null,
    /** A probe is safe after a temporary error, even when deferred logout is forbidden. */
    internal val recheckBinding: PairingFlowSnapshot? = null,
) {
    val unreachableServerOrigin: String?
        get() = if (pairing is PairingState.Blocked) unreachableBinding?.apiOrigin else null
}

data class RuntimeLocalDataSummary(val localChangeId: String, val eventType: String, val occurredAtMs: Long)

enum class RuntimeLifecycleAction { LOGOUT_CURRENT, LOGOUT_ALL, REVOKE_CURRENT_DEVICE }

/** Generates the exact 43-byte ASCII bearer whose SHA-256 is sent to the server. */
internal fun newM5RefreshToken(random: SecureRandom = SecureRandom()): ByteArray {
    val entropy = ByteArray(32).also(random::nextBytes)
    return try {
        java.util.Base64.getUrlEncoder().withoutPadding().encode(entropy)
    } finally {
        entropy.fill(0)
    }
}
