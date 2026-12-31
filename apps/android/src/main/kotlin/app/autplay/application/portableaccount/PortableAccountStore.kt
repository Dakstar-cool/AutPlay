package app.autplay.application.portableaccount

import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.data.security.CredentialJournalSlots
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.data.settings.VerifiedProfileLogin
import app.autplay.data.settings.profileBindingKey
import app.autplay.application.accountrecovery.hasAccountRecoveryPendingRecipient
import app.autplay.application.selfpairing.hasSelfDevicePairingPendingRecipient
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

data class PortableAccountOwnership(val accountId: String, val standaloneSinceMs: Long)

/** A local account survives disconnecting a server; no account replacement is implicit. */
class PortableAccountStore(private val credentials: CredentialStore, private val settings: NonSecretSettingsStore,
    private val removeEmptyData: suspend (String) -> Unit = { error("ACCOUNT_REMOVAL_UNAVAILABLE") }) {
    private val slot = CredentialJournalSlots.portableAccount

    suspend fun read(): PortableAccountDocument? {
        val envelope = readEnvelope() ?: return null
        return document(envelope)
    }

    // A provisional profile UUID must not claim local history during startup or background sync.
    // A rotation keeps the existing data owner, but its replacement key cannot be published yet.
    private suspend fun identityProvisional(includingRotation: Boolean): Boolean {
        val pending = credentials.read(CredentialJournalSlots.portableEnrollment) ?: return false
        return try {
            runCatching {
                val request = decodePending(pending)
                "registration_profile" in request || includingRotation && request.isRotation()
            }.getOrDefault(true)
        } finally { pending.fill(0) }
    }

    suspend fun recoverIdentity(): PortableAccountDocument? = BindingAuthorityWriteGate.serialized {
        finishRemovalLocked()
        persistMissingOwnershipCutoff()
        val document = read() ?: return@serialized null
        if (identityProvisional(includingRotation = true)) return@serialized document
        val marker = settings.settings.first()
        if (marker.activeUserId != null && marker.activeUserId.value != document.accountId) return@serialized null
        if (marker.portableAccountId != null) {
            if (marker.portableAccountId != document.accountId ||
                marker.pendingPublicId != null && marker.pendingPublicId != document.publicId) return@serialized null
            if (marker.portableAccountKeyThumbprint != document.keyThumbprint) {
                // Offline reset can crash after writing the new root and before updating its marker.
                // Only a verified predecessor can explain this mismatch.
                val interrupted = marker.accountSignedOut && lineage()?.use { history ->
                    history.predecessors.any { it.document.keyThumbprint == marker.portableAccountKeyThumbprint }
                } == true
                if (!interrupted) return@serialized null
            }
        }
        publishIdentity(document)
        document
    }

    /** Explicitly forget only a never-enrolled, empty account. The journal survives process death. */
    suspend fun removeEmptyLocalAccount(login: String, password: CharArray) = BindingAuthorityWriteGate.serialized {
        require(verify(login, password)) { "ACCOUNT_AUTHENTICATION_FAILED" }
        requireNoCompetingEnrollment()
        val current = settings.settings.first()
        require(current.activeServerProfileId == null && current.m5Binding == null && current.activeUserId == null) { "ACCOUNT_EXIT_UNAVAILABLE" }
        val envelope = requireNotNull(readEnvelope())
        val document = document(envelope)
        PortableAccountLineage.parse(document, envelope.portableAccountLineage).use {
            require(!it.everEnrolled) { "ACCOUNT_SERVER_ROTATION_REQUIRED" }
        }
        // Verify emptiness before recording any destructive intent.
        removeEmptyData(document.accountId)
        val marker = document.accountId.toByteArray(Charsets.US_ASCII)
        try { credentials.write(CredentialJournalSlots.portableAccountRemoval, marker) } finally { marker.fill(0) }
        finishRemovalLocked()
    }

    private suspend fun finishRemovalLocked() {
        val marker = credentials.read(CredentialJournalSlots.portableAccountRemoval) ?: return
        val account = try { marker.toString(Charsets.US_ASCII) } finally { marker.fill(0) }
        app.autplay.application.profilepairing.requireCanonicalUuid(account)
        require(read()?.accountId.let { it == null || it == account }) { "ACCOUNT_CONTEXT_CHANGED" }
        val current = settings.settings.first()
        require(current.activeServerProfileId == null && current.m5Binding == null) { "ACCOUNT_CONTEXT_CHANGED" }
        removeEmptyData(account)
        credentials.clear(slot)
        settings.mutate { latest ->
            require(latest.portableAccountId == null || latest.portableAccountId == account) { "ACCOUNT_CONTEXT_CHANGED" }
            latest.copy(portableAccountId = null, portableAccountKeyThumbprint = null, pendingPublicId = null,
                onboardingRegistrationOrigin = null, accountSignedOut = false)
        }
        credentials.clear(CredentialJournalSlots.portableAccountRemoval)
    }

    suspend fun standaloneOwnershipStart(): Long? = ownership()?.standaloneSinceMs

    suspend fun lineage(): PortableAccountLineage? {
        val envelope = readEnvelope() ?: return null
        return PortableAccountLineage.parse(document(envelope), envelope.portableAccountLineage)
    }

    suspend fun canRotateOffline(): Boolean = BindingAuthorityWriteGate.serialized {
        val envelope = readEnvelope() ?: return@serialized false
        val current = settings.settings.first()
        if (current.activeServerProfileId != null || current.m5Binding != null || current.activeUserId != null ||
            current.deviceId != null || current.signedInDeviceKeys.isNotEmpty() || current.onboardingRegistrationOrigin != null ||
            current.m5PendingExchangeCheckpoint != null || current.m5AdmissionCheckpoint != null ||
            credentials.hasPortableAccountPendingEnrollment() || credentials.hasPublicAccessPendingRegistration() ||
            credentials.hasSelfDevicePairingPendingRecipient() || credentials.hasAccountRecoveryPendingRecipient()) return@serialized false
        PortableAccountLineage.parse(document(envelope), envelope.portableAccountLineage).use { !it.everEnrolled }
    }

    /** Persist before contacting a server: an unknown result must never permit an offline reset. */
    suspend fun markServerEnrollmentAttempted(expectedDocument: PortableAccountDocument? = null) = BindingAuthorityWriteGate.serialized {
        markServerEnrollmentAttemptedLocked(expectedDocument)
    }

    internal suspend fun markServerEnrollmentAttemptedLocked(expectedDocument: PortableAccountDocument?) {
        val envelope = requireNotNull(readEnvelope()) { "ACCOUNT_SECRET_UNAVAILABLE" }
        val current = document(envelope)
        require(expectedDocument == null || current.fields == expectedDocument.fields) { "ACCOUNT_CONTEXT_CHANGED" }
        PortableAccountLineage.parse(current, envelope.portableAccountLineage).use { lineage ->
            writeEnvelope(envelope.copy(portableAccountLineage = PortableAccountLineage(true, lineage.predecessors).encode(current)))
        }
    }

    /** The exact historical document and its recovery key authorize propagation to an old server. */
    suspend fun findPredecessor(remoteDocument: PortableAccountDocument): PortableRecoveryFile? {
        val envelope = readEnvelope() ?: return null
        val current = document(envelope)
        if (current.accountId != remoteDocument.accountId || current.publicId != remoteDocument.publicId) return null
        return PortableAccountLineage.parse(current, envelope.portableAccountLineage).use { lineage ->
            lineage.predecessors.firstOrNull { it.document.fields == remoteDocument.fields }
                ?.let { PortableRecoveryFile.create(it.document, it.code) }
        }
    }

    suspend fun buildRotatedRecovery(previous: PortableRecoveryFile, replacement: CreatedPortableAccount): ByteArray =
        BindingAuthorityWriteGate.serialized { buildRotatedRecoveryLocked(previous, replacement) }

    private suspend fun buildRotatedRecoveryLocked(previous: PortableRecoveryFile, replacement: CreatedPortableAccount): ByteArray {
        require(previous.document.accountId == replacement.document.accountId && previous.document.publicId == replacement.document.publicId &&
            previous.document.keyThumbprint != replacement.document.keyThumbprint) { "ACCOUNT_IDENTITY_CONFLICT" }
        val envelope = readEnvelope()
        val current = envelope?.let(::document)
        require(current == null || current.fields == previous.document.fields) { "ACCOUNT_IDENTITY_CONFLICT" }
        val lineage = current?.let { PortableAccountLineage.parse(it, envelope.portableAccountLineage) }
        return try {
            val entries = mergePredecessors(previous.predecessors + lineage?.predecessors.orEmpty() +
                listOf(PortableRecoveryPredecessor(previous.document, previous.code)))
            PortableRecoveryFile.encode(replacement.document, replacement.recoveryCode, entries)
        } finally { lineage?.close() }
    }

    suspend fun offlineRotate(previous: PortableAccountDocument, replacement: CreatedPortableAccount,
        inputRecoveryFile: PortableRecoveryFile? = null) = BindingAuthorityWriteGate.serialized {
        val fallbackBytes = if (inputRecoveryFile == null) recoveryExport() else null
        var ownedFile: PortableRecoveryFile? = null
        try {
            val file = inputRecoveryFile ?: fallbackBytes?.let { PortableRecoveryFile.parse(it).also { parsed -> ownedFile = parsed } }
                ?: error("ACCOUNT_RECOVERY_INVALID")
            require(file.document.fields == previous.fields) { "ACCOUNT_RECOVERY_INVALID" }
            val recovery = buildRotatedRecoveryLocked(file, replacement)
            try { commitOfflineRotationLocked(previous, replacement.document, recovery) } finally { recovery.fill(0) }
        } finally { ownedFile?.close(); fallbackBytes?.fill(0) }
    }

    suspend fun commitOfflineRotation(previous: PortableAccountDocument, replacement: PortableAccountDocument, recovery: ByteArray) =
        BindingAuthorityWriteGate.serialized { commitOfflineRotationLocked(previous, replacement, recovery) }

    private suspend fun commitOfflineRotationLocked(previous: PortableAccountDocument, replacement: PortableAccountDocument, recovery: ByteArray) {
        requireNoCompetingEnrollment()
        val current = settings.settings.first()
        require(current.activeServerProfileId == null && current.m5Binding == null && current.activeUserId == null &&
            current.deviceId == null && current.signedInDeviceKeys.isEmpty() && current.onboardingRegistrationOrigin == null) {
            "ACCOUNT_SERVER_ROTATION_REQUIRED"
        }
        val envelope = readEnvelope()
        val existing = envelope?.let(::document)
        current.requireRestoreOwner(previous, existing)
        if (existing != null) PortableAccountLineage.parse(existing, envelope.portableAccountLineage).use {
            require(!it.everEnrolled) { "ACCOUNT_SERVER_ROTATION_REQUIRED" }
        }
        commitRotationLocked(previous, replacement, recovery, existing == null, importedSinceMs = null, requireSignIn = true)
    }

    /** Read identity and cutoff together from the encrypted authority, never from UI markers. */
    suspend fun ownership(): PortableAccountOwnership? = BindingAuthorityWriteGate.serialized {
        val envelope = persistMissingOwnershipCutoff() ?: return@serialized null
        if (identityProvisional(includingRotation = false)) return@serialized null
        val document = document(envelope)
        PortableAccountOwnership(document.accountId, requireNotNull(envelope.portableAccountStandaloneSinceMs))
    }

    /** A QR-authorized, pinned server binding may supply the encrypted passport without the password. */
    suspend fun adoptFromAuthenticatedBinding(document: PortableAccountDocument, profile: app.autplay.domain.ServerProfileId,
        commit: String, bindingKey: String) =
        BindingAuthorityWriteGate.serialized {
            val current = settings.settings.first()
            require(current.activeServerProfileId == profile && current.m5Binding?.bindingCommitId == commit &&
                current.activeUserId?.value == document.accountId && current.profileBindingKey() == bindingKey) { "ACCOUNT_CONTEXT_CHANGED" }
            val previous = read()
            require(!credentials.hasPortableAccountPendingEnrollment()) { "ACCOUNT_CONNECTION_OUTCOME_PENDING" }
            require(previous == null || previous.accountId == document.accountId && previous.publicId == document.publicId) {
                "ACCOUNT_IDENTITY_CONFLICT"
            }
            if (previous == null || !java.security.MessageDigest.isEqual(previous.encode(), document.encode())) {
                val old = readEnvelope()
                val ancestry = previous?.let { PortableAccountLineage.parse(it, old?.portableAccountLineage) }
                val encoded = document.encode()
                try {
                    require(ancestry?.predecessors?.none { it.document.keyThumbprint == document.keyThumbprint } != false) { "ACCOUNT_SERVER_ROOT_OUTDATED" }
                    writeEnvelope(SessionCredentialEnvelope("portable-account", null, 0,
                    portableAccountDocument = encoded.toString(Charsets.UTF_8),
                    portableAccountRecoveryDocument = old?.portableAccountRecoveryDocument?.takeIf { previous?.keyThumbprint == document.keyThumbprint },
                    portableAccountStandaloneSinceMs = old?.portableAccountStandaloneSinceMs ?: System.currentTimeMillis(),
                    portableAccountLineage = PortableAccountLineage(true, ancestry?.predecessors.orEmpty()).encode(document)))
                } finally { encoded.fill(0); ancestry?.close() }
            } else {
                val old = requireNotNull(readEnvelope())
                PortableAccountLineage.parse(document, old.portableAccountLineage).use {
                    writeEnvelope(old.copy(portableAccountLineage = PortableAccountLineage(true, it.predecessors).encode(document)))
                }
            }
            publishIdentity(document, bindingKey = bindingKey)
        }

    /** Downloaded documents become local authority only after the password proves the key. */
    suspend fun adopt(document: PortableAccountDocument, password: CharArray) = withContext(Dispatchers.Default) {
        PortableAccountCrypto.unlock(document, password).use {
            BindingAuthorityWriteGate.serialized {
                requireNoCompetingEnrollment()
                val current = read()
                require(current == null || (current.accountId == document.accountId && current.keyThumbprint == document.keyThumbprint)) { "ACCOUNT_IDENTITY_CONFLICT" }
                val settingsNow = settings.settings.first()
                require(settingsNow.activeUserId == null || settingsNow.activeUserId.value == document.accountId) { "ACCOUNT_IDENTITY_CONFLICT" }
                require(settingsNow.portableAccountId == null || settingsNow.portableAccountId == document.accountId) { "ACCOUNT_IDENTITY_CONFLICT" }
                if (current == null) {
                    val encoded = document.encode()
                    try { writeEnvelope(SessionCredentialEnvelope("portable-account", null, 0,
                        portableAccountDocument = encoded.toString(Charsets.UTF_8), portableAccountStandaloneSinceMs = System.currentTimeMillis(),
                        portableAccountLineage = PortableAccountLineage(true, emptyList()).encode(document))) }
                    finally { encoded.fill(0) }
                } else {
                    val envelope = requireNotNull(readEnvelope())
                    PortableAccountLineage.parse(current, envelope.portableAccountLineage).use {
                        writeEnvelope(envelope.copy(portableAccountLineage = PortableAccountLineage(true, it.predecessors).encode(current)))
                    }
                }
                publishIdentity(document)
            }
        }
    }

    private suspend fun publishIdentity(document: PortableAccountDocument, registrationOrigin: String? = null,
        bindingKey: String? = null) {
        settings.mutate { latest ->
            if (bindingKey != null) require(latest.profileBindingKey() == bindingKey) { "ACCOUNT_CONTEXT_CHANGED" }
            require(latest.portableAccountId == null || latest.portableAccountId == document.accountId) { "ACCOUNT_IDENTITY_CONFLICT" }
            require(latest.activeUserId == null || latest.activeUserId.value == document.accountId) { "ACCOUNT_IDENTITY_CONFLICT" }
            if (registrationOrigin != null) {
                require(!latest.accountSignedOut && latest.activeServerProfileId == null && latest.m5Binding == null) { "ACCOUNT_CONTEXT_CHANGED" }
            }
            latest.copy(portableAccountId = document.accountId, portableAccountKeyThumbprint = document.keyThumbprint,
                verifiedProfileLogin = bindingKey?.let { VerifiedProfileLogin(document.publicId, it) } ?: latest.verifiedProfileLogin,
                pendingPublicId = document.publicId, onboardingRegistrationOrigin = registrationOrigin ?: latest.onboardingRegistrationOrigin)
        }
    }

    suspend fun create(publicId: String, password: CharArray): PortableAccountDocument = withContext(Dispatchers.Default) {
        BindingAuthorityWriteGate.serialized {
            requireNoCompetingEnrollment()
            read()?.let { existing ->
                require(existing.publicId == publicId) { "ACCOUNT_ALREADY_EXISTS" }
                PortableAccountCrypto.unlock(existing, password).close()
                publishIdentity(existing)
                return@serialized existing
            }
            val current = settings.settings.first()
            require(current.portableAccountId == null) { "ACCOUNT_SECRET_UNAVAILABLE" }
            // An existing account keeps its account ID. A new installation generates one offline.
            PortableAccountCrypto.create(publicId, password, current.activeUserId?.value).use { created ->
                val document = created.document
                val encoded = document.encode()
                try {
                    val recovery = PortableRecoveryFile.encode(document, created.recoveryCode)
                    try { writeEnvelope(SessionCredentialEnvelope("portable-account", null, 0,
                        portableAccountDocument = encoded.toString(Charsets.UTF_8), portableAccountRecoveryDocument = recovery.toString(Charsets.UTF_8),
                        portableAccountStandaloneSinceMs = 0,
                        portableAccountLineage = PortableAccountLineage(current.activeServerProfileId != null || current.m5Binding != null ||
                            current.activeUserId != null, emptyList()).encode(document))) }
                    finally { recovery.fill(0) }
                    // Secrets are durable before any non-secret marker is published.
                    check(read()?.keyThumbprint == document.keyThumbprint) { "ACCOUNT_SAVE_FAILED" }
                    settings.mutate { latest ->
                        check(latest.activeUserId == current.activeUserId && latest.portableAccountId == null) { "ACCOUNT_CONTEXT_CHANGED" }
                        latest.copy(portableAccountId = document.accountId, portableAccountKeyThumbprint = document.keyThumbprint,
                            pendingPublicId = publicId)
                    }
                    document
                } finally { encoded.fill(0) }
            }
        }
    }

    internal suspend fun requireUnclaimedProfile(publicId: String) {
        requireNoCompetingEnrollment()
        val current = settings.settings.first()
        require(current.onboardingRevision >= CURRENT_ONBOARDING_REVISION && !current.accountSignedOut &&
            current.pendingPublicId == publicId && current.activeUserId == null && current.deviceId == null &&
            current.activeServerProfileId == null && current.m5Binding == null && current.portableAccountId == null &&
            current.portableAccountKeyThumbprint == null && read() == null) { "ACCOUNT_CONTEXT_CHANGED" }
    }

    /** Write the passport without publishing its ID. Fresh registrations await a verified binding. */
    internal suspend fun stageRegistrationLocked(document: PortableAccountDocument, recovery: String) {
        val current = settings.settings.first()
        require(current.m5Binding == null && current.activeUserId == null && current.activeServerProfileId == null &&
            (current.portableAccountId == null || current.portableAccountId == document.accountId)) { "ACCOUNT_CONTEXT_CHANGED" }
        val saved = readEnvelope()
        if (saved != null) {
            require(this.document(saved).fields == document.fields && saved.portableAccountRecoveryDocument == recovery) {
                "ACCOUNT_IDENTITY_CONFLICT"
            }
        }
        // An upgrade can mark education complete without an ID. Publishing this provisional
        // ID must not open Home before a verified binding or an explicit offline sign-in.
        if (current.onboardingRevision != 0 && current.pendingPublicId == null && current.portableAccountId == null) {
            settings.mutate { latest ->
                require(!latest.accountSignedOut && latest.activeServerProfileId == null && latest.m5Binding == null &&
                    latest.activeUserId == null && latest.portableAccountId == null && latest.pendingPublicId == null) {
                    "ACCOUNT_CONTEXT_CHANGED"
                }
                latest.copy(onboardingRevision = 0)
            }
        }
        if (saved != null) return
        require(current.portableAccountId == null) { "ACCOUNT_SECRET_UNAVAILABLE" }
        val encoded = document.encode()
        try {
            writeEnvelope(SessionCredentialEnvelope("portable-account", null, 0,
                portableAccountDocument = encoded.toString(Charsets.UTF_8), portableAccountRecoveryDocument = recovery,
                portableAccountStandaloneSinceMs = 0, portableAccountLineage = PortableAccountLineage(true, emptyList()).encode(document)))
        } finally { encoded.fill(0) }
        check(read()?.fields == document.fields) { "ACCOUNT_SAVE_FAILED" }
    }

    /** Only an unfinished onboarding flow needs to remember the original verified destination. */
    internal suspend fun retainRegistrationLocked(document: PortableAccountDocument, apiOrigin: String?) {
        require(read()?.fields == document.fields) { "ACCOUNT_CONTEXT_CHANGED" }
        if (apiOrigin == null) {
            val current = settings.settings.first()
            require(!current.accountSignedOut && current.activeServerProfileId == null && current.m5Binding == null &&
                current.pendingPublicId == document.publicId) { "ACCOUNT_CONTEXT_CHANGED" }
        }
        publishIdentity(document, registrationOrigin = apiOrigin)
    }

    /** Only the matching fresh registration may be discarded, never an existing local account. */
    internal suspend fun discardRejectedRegistrationLocked(document: PortableAccountDocument) {
        require(read()?.fields == document.fields) { "ACCOUNT_CONTEXT_CHANGED" }
        settings.mutate { current ->
            require(current.activeServerProfileId == null && current.activeUserId == null && current.m5Binding == null &&
                (current.portableAccountId == null || current.portableAccountId == document.accountId)) { "ACCOUNT_CONTEXT_CHANGED" }
            if (current.portableAccountId == null) current else current.copy(
                portableAccountId = null, portableAccountKeyThumbprint = null, pendingPublicId = null, onboardingRegistrationOrigin = null)
        }
        credentials.clear(slot)
    }

    suspend fun verify(login: String, password: CharArray): Boolean = withContext(Dispatchers.Default) {
        val document = read() ?: return@withContext false
        verifyDocument(document, login, password)
    }

    internal fun verifyDocument(document: PortableAccountDocument, login: String, password: CharArray): Boolean {
        if (app.autplay.application.social.normalizeSocialPublicId(login) != document.publicId) return false
        return try { PortableAccountCrypto.unlock(document, password).use { true } }
        catch (_: IllegalArgumentException) { false }
    }

    internal suspend fun hasUnsavedRecovery(): Boolean = readEnvelope()?.portableAccountRecoveryDocument != null

    internal suspend fun inspectRecoveryFile(bytes: ByteArray): String = parseRestoreFile(bytes).use { file ->
        BindingAuthorityWriteGate.serialized {
            requireNoCompetingEnrollment()
            settings.settings.first().requireRestoreOwner(file.document, read())
            file.document.publicId
        }
    }

    /** One picker invocation, in memory only. Neither the password nor archive crosses the picker. */
    internal class CopyGrant(
        val accountId: String, val thumbprint: String, val commit: String?, val signedOut: Boolean,
    ) {
        val used = java.util.concurrent.atomic.AtomicBoolean()
    }

    internal suspend fun authorizeCopy(publicId: String, password: CharArray): CopyGrant {
        val before = settings.settings.first()
        val root = requireNotNull(read()) { "ACCOUNT_SECRET_UNAVAILABLE" }
        require(verifyDocument(root, publicId, password)) { "ACCOUNT_AUTHENTICATION_FAILED" }
        return BindingAuthorityWriteGate.serialized {
            val current = settings.settings.first()
            requireNoCompetingEnrollment()
            require(current.accountSignedOut == before.accountSignedOut &&
                current.m5Binding?.bindingCommitId == before.m5Binding?.bindingCommitId &&
                root.fields == read()?.fields && current.pendingPublicId == root.publicId &&
                current.portableAccountId == root.accountId && current.portableAccountKeyThumbprint == root.keyThumbprint &&
                (current.activeUserId == null || current.activeUserId.value == root.accountId) &&
                hasUnsavedRecovery()) { "ACCOUNT_CONTEXT_CHANGED" }
            CopyGrant(root.accountId, root.keyThumbprint, current.m5Binding?.bindingCommitId, current.accountSignedOut)
        }
    }

    internal suspend fun <T> withRecoveryCopy(grant: CopyGrant, use: (ByteArray) -> T): T {
        require(grant.used.compareAndSet(false, true)) { "ACCOUNT_CONTEXT_CHANGED" }
        val bytes = BindingAuthorityWriteGate.serialized {
            requireNoCompetingEnrollment()
            val current = settings.settings.first()
            val envelope = requireNotNull(readEnvelope())
            val root = document(envelope)
            require(grant.accountId == root.accountId && grant.thumbprint == root.keyThumbprint &&
                current.portableAccountId == grant.accountId && current.portableAccountKeyThumbprint == grant.thumbprint &&
                current.pendingPublicId == root.publicId && current.accountSignedOut == grant.signedOut &&
                current.m5Binding?.bindingCommitId == grant.commit &&
                (current.activeUserId == null || current.activeUserId.value == grant.accountId)) { "ACCOUNT_CONTEXT_CHANGED" }
            requireNotNull(envelope.portableAccountRecoveryDocument).toByteArray(Charsets.UTF_8)
        }
        return try {
            parseRestoreFile(bytes).use {
                require(it.document.accountId == grant.accountId && it.document.keyThumbprint == grant.thumbprint) {
                    "ACCOUNT_CONTEXT_CHANGED"
                }
            }
            use(bytes)
        } finally { bytes.fill(0) }
    }

    suspend fun recoveryExport(): ByteArray? = readEnvelope()?.portableAccountRecoveryDocument?.toByteArray(Charsets.UTF_8)

    suspend fun recoveryCodeExport(): CharArray? {
        val bytes = recoveryExport() ?: return null
        return try { PortableRecoveryFile.parse(bytes).use { Base64.getUrlEncoder().withoutPadding().encodeToString(it.code).toCharArray() } }
        finally { bytes.fill(0) }
    }

    suspend fun acknowledgeRecoveryCode(saved: CharArray) = BindingAuthorityWriteGate.serialized {
        val envelope = requireNotNull(readEnvelope())
        val bytes = requireNotNull(envelope.portableAccountRecoveryDocument).toByteArray(Charsets.UTF_8)
        try {
            val code = PortableRecoveryFile.decodeCode(saved)
            try {
                PortableRecoveryFile.parse(bytes).use {
                    require(java.security.MessageDigest.isEqual(it.code, code)) { "ACCOUNT_RECOVERY_SAVE_FAILED" }
                    // A code does not confirm that the recovery archive was written and read back.
                }
            } finally { code.fill(0) }
        } finally { bytes.fill(0) }
    }

    /** Only called after a verified server rotation receipt; the pending command remains until detach. */
    suspend fun commitRotation(previous: PortableAccountDocument, replacement: PortableAccountDocument, recovery: ByteArray?,
        importedSinceMs: Long? = null) = BindingAuthorityWriteGate.serialized {
        commitRotationLocked(previous, replacement, recovery, everEnrolled = true, importedSinceMs = importedSinceMs)
    }

    internal suspend fun commitRotationLocked(previous: PortableAccountDocument, replacement: PortableAccountDocument, recovery: ByteArray?,
        everEnrolled: Boolean, importedSinceMs: Long?, requireSignIn: Boolean = recovery != null) {
        require(previous.accountId == replacement.accountId && previous.publicId == replacement.publicId &&
            previous.keyThumbprint != replacement.keyThumbprint) { "ACCOUNT_IDENTITY_CONFLICT" }
        require(importedSinceMs == null || importedSinceMs >= 0) { "ACCOUNT_CONTEXT_CHANGED" }
        val old = readEnvelope()
        val current = old?.let(::document)
        require(current == null || current.fields == previous.fields || current.fields == replacement.fields) { "ACCOUNT_IDENTITY_CONFLICT" }
        val now = settings.settings.first()
        require((now.activeUserId == null || now.activeUserId.value == previous.accountId) &&
            (now.portableAccountId == null || now.portableAccountId == previous.accountId) &&
            (now.pendingPublicId == null || now.pendingPublicId == previous.publicId) &&
            (now.portableAccountKeyThumbprint == null || now.portableAccountKeyThumbprint == previous.keyThumbprint ||
                current?.fields == replacement.fields && now.portableAccountKeyThumbprint == replacement.keyThumbprint)) {
            "ACCOUNT_CONTEXT_CHANGED"
        }
        if (recovery == null) {
            require(old != null && current?.fields == replacement.fields) { "ACCOUNT_RECOVERY_INVALID" }
            PortableAccountLineage.parse(replacement, old.portableAccountLineage).use {
                require(it.predecessors.any { entry -> entry.document.fields == previous.fields }) { "ACCOUNT_RECOVERY_INVALID" }
                writeEnvelope(old.copy(portableAccountLineage = PortableAccountLineage(true, it.predecessors).encode(replacement)))
            }
            publishIdentity(replacement)
            return
        }
        PortableRecoveryFile.parse(recovery).use { file ->
            require(file.document.fields == replacement.fields && file.predecessors.any { it.document.fields == previous.fields }) { "ACCOUNT_RECOVERY_INVALID" }
            val saved = current?.let { PortableAccountLineage.parse(it, old.portableAccountLineage) }
            try {
                val merged = mergePredecessors(file.predecessors + saved?.predecessors.orEmpty())
                val fullRecovery = PortableRecoveryFile.encode(replacement, file.code, merged)
                try {
                    val encoded = replacement.encode()
                    try {
                        // Close access before a crash can expose the new ID through recoverIdentity,
                        // including upgrades whose onboarding revision is already complete.
                        if (requireSignIn) settings.mutate { latest ->
                            require(latest.activeServerProfileId == now.activeServerProfileId &&
                                latest.m5Binding?.bindingCommitId == now.m5Binding?.bindingCommitId &&
                                latest.activeUserId == now.activeUserId && latest.portableAccountId == now.portableAccountId &&
                                latest.portableAccountKeyThumbprint == now.portableAccountKeyThumbprint &&
                                latest.pendingPublicId == now.pendingPublicId) { "ACCOUNT_CONTEXT_CHANGED" }
                            latest.copy(accountSignedOut = true, onboardingRegistrationOrigin = null)
                        }
                        writeEnvelope(SessionCredentialEnvelope("portable-account", null, 0,
                            portableAccountDocument = encoded.toString(Charsets.UTF_8),
                            portableAccountRecoveryDocument = fullRecovery.toString(Charsets.UTF_8),
                            portableAccountStandaloneSinceMs = old?.portableAccountStandaloneSinceMs ?: importedSinceMs ?: System.currentTimeMillis(),
                            portableAccountLineage = PortableAccountLineage(everEnrolled || saved?.everEnrolled == true, merged).encode(replacement)))
                    } finally { encoded.fill(0) }
                } finally { fullRecovery.fill(0) }
            } finally { saved?.close() }
        }
        check(read()?.fields == replacement.fields) { "ACCOUNT_SAVE_FAILED" }
        publishIdentity(replacement)
    }

    suspend fun acknowledgeRecoveryExport(saved: ByteArray) = BindingAuthorityWriteGate.serialized {
        requireNoCompetingEnrollment()
        val envelope = requireNotNull(readEnvelope())
        val expected = requireNotNull(envelope.portableAccountRecoveryDocument).toByteArray(Charsets.UTF_8)
        try { check(java.security.MessageDigest.isEqual(expected, saved)) { "ACCOUNT_RECOVERY_SAVE_FAILED" } }
        finally { expected.fill(0) }
        writeEnvelope(envelope.copy(portableAccountRecoveryDocument = null))
    }

    private suspend fun readEnvelope(): SessionCredentialEnvelope? {
        val material = credentials.read(slot) ?: return null
        return try { SessionCredentialEnvelopeCodec.decode(material).also { require(it.portableAccountDocument != null) } }
        finally { material.fill(0) }
    }

    private fun document(envelope: SessionCredentialEnvelope): PortableAccountDocument {
        val bytes = requireNotNull(envelope.portableAccountDocument).toByteArray(Charsets.UTF_8)
        return try { PortableAccountDocument.parse(bytes) } finally { bytes.fill(0) }
    }

    /** Duplicates may collapse only when both the exact passport and recovery secret agree. */
    private fun mergePredecessors(entries: List<PortableRecoveryPredecessor>): List<PortableRecoveryPredecessor> {
        val roots = linkedMapOf<String, PortableRecoveryPredecessor>()
        for (entry in entries) {
            val existing = roots[entry.document.keyThumbprint]
            require(existing == null || existing.document.fields == entry.document.fields &&
                java.security.MessageDigest.isEqual(existing.code, entry.code)) { "ACCOUNT_RECOVERY_INVALID" }
            if (existing == null) roots[entry.document.keyThumbprint] = entry
        }
        require(roots.size <= PortableRecoveryFile.MAX_PREDECESSORS) { "ACCOUNT_RECOVERY_HISTORY_FULL" }
        return roots.values.toList()
    }

    private suspend fun requireNoCompetingEnrollment() {
        val current = settings.settings.first()
        require(!credentials.hasPublicAccessPendingRegistration() && !credentials.hasSelfDevicePairingPendingRecipient() &&
            !credentials.hasAccountRecoveryPendingRecipient() && !credentials.hasPortableAccountPendingEnrollment() &&
            current.m5PendingExchangeCheckpoint == null && current.m5AdmissionCheckpoint == null) { "FIRST_BIND_CEREMONY_BUSY" }
    }

    /** Older envelopes lack a cutoff; persist a conservative boundary once, never move it later. */
    private suspend fun persistMissingOwnershipCutoff(): SessionCredentialEnvelope? {
        val envelope = readEnvelope() ?: return null
        if (envelope.portableAccountStandaloneSinceMs != null) return envelope
        return envelope.copy(portableAccountStandaloneSinceMs = System.currentTimeMillis()).also { writeEnvelope(it) }
    }

    private suspend fun writeEnvelope(envelope: SessionCredentialEnvelope) {
        val material = SessionCredentialEnvelopeCodec.encode(envelope)
        try { credentials.write(slot, material) } finally { material.fill(0) }
    }
}
