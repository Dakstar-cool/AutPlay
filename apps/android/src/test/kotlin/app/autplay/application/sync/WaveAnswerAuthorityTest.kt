package app.autplay.application.sync

import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.data.security.CredentialJournalSlots
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.M5BindingCheckpoint
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WaveAnswerAuthorityTest {
    private fun id() = UUID.randomUUID().toString()
    private val profile = ServerProfileId(id())
    private val checkpoint = M5BindingCheckpoint(
        id(), profile.value, 3, "a".repeat(64), "qa-key", id(), id(), 4,
    )
    private val initial = NonSecretSettings(
        activeServerProfileId = profile, activeUserId = UserId(id()), deviceId = DeviceId.random(),
        serverBaseUrl = "https://sona.example", m5Binding = checkpoint,
    )
    private val store = object : NonSecretSettingsStore {
        override val settings = MutableStateFlow(initial)
        override suspend fun update(settings: NonSecretSettings) { this.settings.value = settings }
    }

    private fun envelope(c: M5BindingCheckpoint) = SessionCredentialEnvelope(
        "synthetic-access", "synthetic-refresh", c.sessionGeneration,
        bindingCommitId = c.bindingCommitId, sessionId = c.sessionId,
        sessionFamilyId = c.sessionFamilyId, sessionGeneration = c.sessionGeneration,
    )

    private val credentials = object : CredentialStore {
        var secret: SessionCredentialEnvelope? = envelope(checkpoint)
        var deletion: SessionCredentialEnvelope? = null
        var onRead: () -> Unit = {}
        val issued = mutableListOf<ByteArray>()

        override suspend fun read(profileId: ServerProfileId): ByteArray? {
            val stored = when (profileId) {
                CredentialJournalSlots.deletionSource -> deletion
                profile -> { onRead(); secret }
                else -> error("Unexpected credential slot")
            } ?: return null
            return SessionCredentialEnvelopeCodec.encode(stored).also { issued.add(it) }
        }

        var pruneAllowed = false
        override suspend fun write(profileId: ServerProfileId, material: ByteArray) {
            check(pruneAllowed && profileId == profile)
            val value = SessionCredentialEnvelopeCodec.decode(material)
            check(value == secret?.copy(m5EarlierParents = emptyList()))
            issued.add(material)
            secret = value
        }
        override suspend fun clear(profileId: ServerProfileId) = error("Unexpected clear")
    }
    private val authority = WaveAnswerAuthority(store, credentials, initial)

    @Test fun queueReadsInsideExistingGateAndTransportGetsOnlyExactSessionCopy() = runBlocking {
        val active = withTimeout(5_000) {
            BindingAuthorityWriteGate.serialized { requireNotNull(authority.currentLocked()) }
        }
        assertEquals(active, authority.current())
        assertEquals(initial.activeUserId?.value, active.ownerId.toString())
        assertEquals(initial.deviceId, active.deviceId)
        assertEquals(profile.value, active.profileId.toString())
        assertEquals(checkpoint.serverInstanceId, active.sonaId.toString())
        assertEquals(checkpoint.bindingCommitId, active.bindingId.toString())
        assertEquals(checkpoint.identityEpoch, active.identityEpoch)
        assertNull(authority.access(active.copy(sessionId = id())))
        val access = requireNotNull(authority.access(active))
        access.use {
            assertArrayEquals("synthetic-access".toByteArray(), it.token)
            assertEquals(checkpoint.sessionGeneration, it.generation)
        }
        assertTrue(access.token.all { it == 0.toByte() })
        assertTrue(credentials.issued.all { bytes -> bytes.all { it == 0.toByte() } })
    }

    @Test fun exactSuccessorRequiresBothStoresAndRetiresOldAccess() = runBlocking {
        val before = requireNotNull(authority.current())
        val next = checkpoint.copy(sessionId = id(), sessionGeneration = 5)
        credentials.secret = envelope(next)
        assertNull(authority.current())
        store.update(initial.copy(m5Binding = next))
        val after = requireNotNull(authority.current())
        assertEquals(before.copy(sessionId = next.sessionId, sessionGeneration = 5), after)
        assertNull(authority.previous(after))
        assertNull(authority.access(before))
        val reconnect = next.copy(bindingCommitId = id())
        store.update(initial.copy(m5Binding = reconnect))
        credentials.secret = envelope(reconnect)
        assertNull(authority.current())
    }

    @Test fun restartRestoresOnlyTheProvedImmediateParentOfTheExactActiveSession() = runBlocking {
        val parent = requireNotNull(authority.current())
        val checkpointAfter = checkpoint.copy(sessionId = id(), sessionGeneration = 5)
        credentials.secret = envelope(checkpointAfter).copy(m5PreviousSessionId = parent.sessionId)
        val latest = initial.copy(m5Binding = checkpointAfter)
        store.update(latest)
        val restarted = WaveAnswerAuthority(store, credentials, latest)
        val active = requireNotNull(restarted.current())
        assertEquals(parent, restarted.previous(active))
        assertNull(restarted.previous(parent))
        assertNull(restarted.previous(active.copy(sessionFamilyId = id())))
        assertNull(restarted.previous(active.copy(bindingId = UUID.randomUUID())))
        credentials.secret = envelope(checkpointAfter).copy(refreshPending = true, m5PreviousSessionId = parent.sessionId)
        assertNull(restarted.previous(active))
        credentials.secret = envelope(checkpointAfter).copy(m5PreviousSessionId = parent.sessionId)
        store.update(latest.copy(accountSignedOut = true))
        assertNull(restarted.previous(active))
    }

    @Test fun twoBackgroundRotationsRetainExactParentsUntilTheCurrentQueueCommits() = runBlocking {
        val before = requireNotNull(authority.current())
        val middle = before.copy(sessionId = id(), sessionGeneration = 5)
        val next = checkpoint.copy(sessionId = id(), sessionGeneration = 6)
        val encrypted = envelope(next).copy(
            m5PreviousSessionId = middle.sessionId, m5EarlierParents = listOf(before.sessionId),
        )
        credentials.secret = encrypted
        val latest = initial.copy(m5Binding = next)
        store.update(latest)
        val resumed = WaveAnswerAuthority(store, credentials, latest)
        val active = requireNotNull(resumed.current())
        assertEquals(listOf(before, middle), resumed.parents(active))
        assertNull(resumed.parents(before))
        credentials.pruneAllowed = true
        assertTrue(!resumed.queueCommitted(middle))
        assertEquals(encrypted, credentials.secret)
        assertTrue(resumed.queueCommitted(active))
        assertEquals(listOf(middle), resumed.parents(active))
        assertTrue(credentials.issued.all { bytes -> bytes.all { it.toInt() == 0 } })
    }

    @Test fun malformedEarlierSessionEvidenceCannotExtendAValidChain() {
        val current = envelope(checkpoint).copy(m5PreviousSessionId = id())
        for (invalid in listOf(
            listOf(checkpoint.sessionId), listOf(requireNotNull(current.m5PreviousSessionId)),
            listOf("invalid"), List(4) { id() }, id().let { listOf(it, it) },
        )) assertTrue(runCatching { current.copy(m5EarlierParents = invalid) }.isFailure)
        assertTrue(runCatching { envelope(checkpoint).copy(m5EarlierParents = listOf(id())) }.isFailure)
    }

    @Test fun rejectsChangedProfilePendingAndLegacyMaterialEvenWithAnActiveDevice() = runBlocking {
        for (invalid in listOf(
            initial.copy(accountSignedOut = true),
            initial.copy(m5PendingExchangeCheckpoint = "exchange"),
            initial.copy(m5Binding = null),
            initial.copy(activeUserId = UserId(id())),
            initial.copy(deviceId = DeviceId.random()),
            initial.copy(activeServerProfileId = ServerProfileId(id())),
            initial.copy(serverBaseUrl = "https://another.example"),
            initial.copy(m5Binding = checkpoint.copy(identityEpoch = 4)),
            initial.copy(m5Binding = checkpoint.copy(sessionFamilyId = id())),
            initial.copy(m5Binding = checkpoint.copy(deviceKeyAlias = "other")),
        )) {
            store.update(invalid)
            assertNull(authority.current())
        }
        store.update(initial)
        for (invalid in listOf(
            null,
            SessionCredentialEnvelope("legacy", null, 0),
            envelope(checkpoint).copy(refreshPending = true),
            envelope(checkpoint).copy(refreshToken = null),
            envelope(checkpoint).copy(bindingCommitId = id()),
            envelope(checkpoint).copy(sessionFamilyId = id()),
            envelope(checkpoint).copy(sessionId = id()),
            envelope(checkpoint).copy(generation = 3),
        )) {
            credentials.secret = invalid
            assertNull(authority.current())
        }
        credentials.secret = envelope(checkpoint)
        credentials.onRead = { store.settings.value = initial.copy(accountSignedOut = true) }
        assertNull(authority.current())
    }

    @Test fun deletionAndUnreadableCredentialsFailClosedButCancellationPropagates() = runBlocking {
        credentials.deletion = SessionCredentialEnvelope(
            "pending", null, 0, refreshPending = true, accountRecoveryRole = "DELETION_SOURCE",
            accountRecoveryPending = """{"schema_version":1,"stage":"REQUEST_PENDING","expected_server_instance_id":"${profile.value}","binding_commit_id":"${checkpoint.bindingCommitId}"}""",
        )
        assertNull(authority.current())
        credentials.deletion = null
        credentials.onRead = { error("Unavailable") }
        assertNull(authority.current())
        credentials.onRead = { throw CancellationException() }
        try {
            authority.current()
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertTrue(credentials.issued.all { bytes -> bytes.all { it == 0.toByte() } })
        }
    }
}
