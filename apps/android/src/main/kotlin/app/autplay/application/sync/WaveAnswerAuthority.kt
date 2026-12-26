package app.autplay.application.sync

import app.autplay.application.accountrecovery.accountDeletionVetoes
import app.autplay.application.profilepairing.OriginNormalizer
import app.autplay.application.recommendation.WaveAnswerBinding
import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionAccess
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.security.isReservedCredentialProfile
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.domain.ServerProfileId
import app.autplay.isSameRecommendationBinding
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Local M5 authority only. Capability discovery and token refresh run outside the queue lock. */
internal class WaveAnswerAuthority(
    private val settings: NonSecretSettingsStore,
    private val credentials: CredentialStore,
    private val expected: NonSecretSettings,
) {
    /** Queue callbacks already hold BindingAuthorityWriteGate, which is not reentrant. */
    suspend fun currentLocked(): WaveAnswerBinding? = withContext(Dispatchers.IO) {
        verified { binding, _ -> binding }
    }

    suspend fun current(): WaveAnswerBinding? = BindingAuthorityWriteGate.serialized {
        currentLocked()
    }

    /** A family ID and a counter alone cannot prove which session preceded this one. */
    suspend fun previous(active: WaveAnswerBinding): WaveAnswerBinding? = parents(active)?.lastOrNull()

    suspend fun parents(active: WaveAnswerBinding): List<WaveAnswerBinding>? = BindingAuthorityWriteGate.serialized {
        verified { current, secret ->
            if (current != active) return@verified null
            val ids = secret.m5EarlierParents + listOfNotNull(secret.m5PreviousSessionId)
            ids.mapIndexed { index, id ->
                current.copy(sessionId = id, sessionGeneration = current.sessionGeneration - ids.size + index)
            }
        }
    }

    /** A crash before this write only repeats an already committed, idempotent Room transition. */
    suspend fun queueCommitted(active: WaveAnswerBinding) = BindingAuthorityWriteGate.serialized {
        verified { current, secret ->
            if (current != active) return@verified false
            if (secret.m5EarlierParents.isNotEmpty()) {
                val encoded = SessionCredentialEnvelopeCodec.encode(secret.copy(m5EarlierParents = emptyList()))
                try {
                    credentials.write(ServerProfileId(active.profileId.toString()), encoded)
                } finally {
                    encoded.fill(0)
                }
            }
            true
        } == true
    }

    /** The transport must close this short-lived copy, including on rejected requests. */
    suspend fun access(binding: WaveAnswerBinding): SessionAccess? = BindingAuthorityWriteGate.serialized {
        verified { active, secret ->
            if (active == binding) SessionAccess(secret.accessToken.toByteArray(), secret.generation) else null
        }
    }

    private suspend fun <T> verified(use: suspend (WaveAnswerBinding, SessionCredentialEnvelope) -> T): T? {
        try {
            val live = settings.settings.first()
            val profile = live.activeServerProfileId ?: return null
            val owner = live.activeUserId ?: return null
            val device = live.deviceId ?: return null
            val checkpoint = live.m5Binding ?: return null
            val origin = live.serverBaseUrl ?: return null
            val client = ClientEventBinding(owner, device, profile)
            if (expected.accountSignedOut || live.accountSignedOut || profile.isReservedCredentialProfile() ||
                !isSameRecommendationBinding(expected, live, client) ||
                OriginNormalizer.normalize(origin) != origin ||
                live.m5PendingExchangeCheckpoint != null ||
                credentials.accountDeletionVetoes(profile, checkpoint.bindingCommitId)
            ) return null

            val bytes = credentials.read(profile) ?: return null
            val secret = try {
                SessionCredentialEnvelopeCodec.decode(bytes)
            } finally {
                bytes.fill(0)
            }
            if (secret.refreshPending || secret.refreshToken == null ||
                secret.bindingCommitId != checkpoint.bindingCommitId ||
                secret.sessionId != checkpoint.sessionId ||
                secret.sessionFamilyId != checkpoint.sessionFamilyId ||
                secret.sessionGeneration != checkpoint.sessionGeneration ||
                secret.generation != checkpoint.sessionGeneration
            ) return null

            val latest = settings.settings.first()
            if (latest.accountSignedOut || latest.m5PendingExchangeCheckpoint != null ||
                latest.m5Binding != checkpoint || !isSameRecommendationBinding(expected, latest, client)
            ) return null
            return use(
                WaveAnswerBinding(
                    profileId = UUID.fromString(profile.value),
                    ownerId = UUID.fromString(owner.value),
                    sonaId = UUID.fromString(checkpoint.serverInstanceId),
                    bindingId = UUID.fromString(checkpoint.bindingCommitId),
                    deviceId = device,
                    identityEpoch = checkpoint.identityEpoch,
                    sessionId = checkpoint.sessionId,
                    sessionGeneration = checkpoint.sessionGeneration,
                    sessionFamilyId = checkpoint.sessionFamilyId,
                ),
                secret,
            )
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            // Partial, malformed or unreadable local state cannot authorize a remote answer.
            return null
        }
    }
}
