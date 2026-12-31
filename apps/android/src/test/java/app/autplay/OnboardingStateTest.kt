package app.autplay

import app.autplay.application.selfpairing.SelfPairingBindingIntent
import app.autplay.application.selfpairing.SelfPairingIdentity
import app.autplay.application.social.SocialResult
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncStatus
import app.autplay.application.sync.SyncWorkState
import app.autplay.data.settings.M5BindingCheckpoint
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.VerifiedProfileLogin
import app.autplay.data.settings.currentProfileLogin
import app.autplay.data.settings.profileBindingKey
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingStateTest {
    private val server = "11111111-1111-4111-8111-111111111111"
    private val user = "22222222-2222-4222-8222-222222222222"
    private val commit = "33333333-3333-4333-8333-333333333333"
    private val identity = SelfPairingIdentity(server, 1, "a".repeat(64), "https://api.test", "https://music.test")
    private val target = SelfPairingBindingIntent(identity, commit, commit, commit, user, "phone-key", "b".repeat(64))
    private val bound = NonSecretSettings(
        activeServerProfileId = ServerProfileId(server), activeUserId = UserId(user), deviceId = DeviceId(commit),
        m5Binding = M5BindingCheckpoint(commit, server, 1, identity.thumbprint, "phone-key", commit, commit, 0),
        serverBaseUrl = identity.apiOrigin, streamBaseUrl = identity.streamOrigin,
    )

    @Test
    fun onlyConnectivityBackoffIsAdvancedOnNetworkRecoveryAndStalledPagesNeedExplicitRetry() {
        val retry = SyncStatus(1, 0, 0, 60_000L, "READY", "SYNC_HTTP_503", 65_000L, work = SyncWorkState.RETRY)
        assertTrue(retry.shouldResumeAfterNetworkLoss())
        assertFalse(retry.copy(networkAvailable = false).shouldResumeAfterNetworkLoss())
        assertFalse(retry.copy(work = SyncWorkState.RUNNING).shouldResumeAfterNetworkLoss())
        for (error in listOf("SYNC_HTTP_429", "SESSION_REQUIRED", "PUSH_DRAIN_PENDING", "UPGRADE_REQUIRED")) {
            assertFalse(retry.copy(lastErrorCode = error).shouldResumeAfterNetworkLoss())
        }
        val stalled = retry.copy(work = SyncWorkState.FAILED, lastErrorCode = "SYNC_PAGE_STALLED")
        assertFalse(stalled.shouldPoll(70_000L, 100_000L))
        assertFalse(stalled.copy(work = SyncWorkState.IDLE).shouldPoll(70_000L, 100_000L))
        val mismatch = stalled.copy(work = SyncWorkState.IDLE, lastErrorCode = "DEVICE_RESET_REQUIRED")
        assertFalse(mismatch.shouldPoll(70_000L, 100_000L))
        assertFalse(mismatch.copy(work = SyncWorkState.RETRY).shouldResumeAfterNetworkLoss())
    }

    @Test
    fun backgroundChecksYieldToManualSyncAndSkipRedundantEmptyExchanges() {
        val status = SyncStatus(0, 0, 0, 60_000L, "READY", lastAttemptAtMs = 58_000L)
        assertFalse(status.shouldPoll(30_000, 60_100))
        assertFalse(status.copy(accountWork = SyncWorkState.FAILED).shouldPoll(30_000, 60_100))
        assertFalse(status.shouldPollAccount(60_000, 65_000))
        assertTrue(status.shouldPollAccount(60_000, 90_000))
        assertFalse(status.shouldPollAccount(89_000, 90_000))
        assertTrue(status.copy(pending = 1).shouldPollAccount(60_000, 60_100))
        assertFalse(status.copy(accountWork = SyncWorkState.FAILED).shouldPollAccount(60_000, 100_000))
        assertTrue(status.shouldPoll(30_000, 90_000))
        assertTrue(status.copy(pending = 1).shouldPoll(30_000, 60_100))
        for (active in listOf(SyncWorkState.RUNNING, SyncWorkState.QUEUED, SyncWorkState.RETRY)) {
            assertFalse(status.copy(work = active, pending = 1).shouldPoll(null, 120_000))
        }
        for (error in listOf("SESSION_REQUIRED", "SYNC_HTTP_403", "SYNC_TRUST_ERROR")) {
            assertFalse(status.copy(lastErrorCode = error).shouldPoll(50_000, 120_000))
            assertTrue(status.copy(lastErrorCode = error).shouldPoll(120_000, 120_000))
        }
        val binding = ClientEventBinding(UserId(user), DeviceId(commit), ServerProfileId(server))
        assertTrue(bound.ownsSync(binding, bound))
        assertFalse(bound.copy(accountSignedOut = true).ownsSync(binding, bound))
        assertFalse(bound.copy(m5Binding = bound.m5Binding!!.copy(bindingCommitId = user)).ownsSync(binding, bound))
        assertFalse(bound.copy(activeUserId = UserId(commit)).ownsSync(binding, bound))
    }

    @Test
    fun phonePublishesOnlyAuthenticatedIdAndKeepsTheExistingSession() = runBlocking {
        val store = FakeSettingsStore()
        store.update(bound)
        completePhoneOnboarding(store, target) { profile ->
            assertEquals(ServerProfileId(server), profile)
            assertFalse(hasCompletedOnboarding(store.value))
            SocialResult.Success("server_listener")
        }
        val verified = VerifiedProfileLogin("server_listener", requireNotNull(bound.profileBindingKey()))
        assertEquals(bound.copy(pendingPublicId = "server_listener", onboardingRevision = ONBOARDING_REVISION,
            verifiedProfileLogin = verified), store.value)
        assertEquals(verified, store.value.currentProfileLogin())
        assertEquals(null, bound.copy(pendingPublicId = "server_listener").currentProfileLogin())
        assertEquals(null, store.value.copy(activeUserId = UserId(server)).currentProfileLogin())
        assertEquals(null, store.value.copy(accountSignedOut = true).currentProfileLogin())
        assertTrue(hasCompletedOnboarding(store.value))
        completePhoneOnboarding(store, target) { error("Already committed before journal cleanup") }
    }

    @Test
    fun phoneCannotTrustAStaleSessionOrReplaceTheOwnerWhileReadingId() = runBlocking {
        val store = FakeSettingsStore()
        for (changed in listOf(
            bound.copy(m5Binding = null), bound.copy(activeUserId = UserId(server)),
            bound.copy(portableAccountId = server), bound.copy(accountSignedOut = true),
            bound.copy(serverBaseUrl = "https://other.test"), bound.copy(deviceId = null),
            bound.copy(m5Binding = bound.m5Binding!!.copy(bindingCommitId = user)),
        )) {
            store.update(changed)
            var requested = false
            assertTrue(runCatching {
                completePhoneOnboarding(store, target) { requested = true; SocialResult.Success("other") }
            }.isFailure)
            assertFalse(requested)
            store.update(bound)
            assertTrue(runCatching {
                completePhoneOnboarding(store, target) { store.update(changed); SocialResult.Success("other") }
            }.isFailure)
            assertEquals(changed, store.value)
        }
    }

    @Test
    fun missingOrUnconfirmedIdNeverInventsALocalProfile() = runBlocking {
        val store = FakeSettingsStore()
        store.update(bound)
        for (response in listOf(SocialResult.Failure("offline"), SocialResult.Success(null),
            SocialResult.Success("Display name"), SocialResult.Success("@not_canonical"))) {
            assertTrue(runCatching { completePhoneOnboarding(store, target) { response } }.isFailure)
            assertEquals(bound, store.value)
        }
    }

    @Test
    fun completingPersistsTheNormalizedDeviceLocalIdAndRevisionTogether() = runBlocking {
        val store = FakeSettingsStore()

        assertTrue(completeOnboarding(store, "@Local_Listener"))
        assertEquals(ONBOARDING_REVISION, store.value.onboardingRevision)
        assertEquals("local_listener", store.value.pendingPublicId)
        assertTrue(hasCompletedOnboarding(store.value))
    }

    @Test
    fun failedWriteKeepsOnboardingOpen() = runBlocking {
        val store = FakeSettingsStore(failWrites = true)

        assertFalse(completeOnboarding(store, "local_listener"))
        assertEquals(0, store.value.onboardingRevision)
        assertEquals(null, store.value.pendingPublicId)
    }

    @Test
    fun existingCompletedEducationStillRequiresAnIdAfterUpgrade() {
        assertFalse(hasCompletedOnboarding(NonSecretSettings(onboardingRevision = ONBOARDING_REVISION)))
        assertTrue(hasCompletedOnboarding(NonSecretSettings(
            onboardingRevision = ONBOARDING_REVISION,
            pendingPublicId = "local_listener",
        )))
    }

    @Test
    fun invalidPublicIdCannotCompleteOnboarding() = runBlocking {
        val store = FakeSettingsStore()
        assertFalse(completeOnboarding(store, "invalid name"))
        assertEquals(0, store.value.onboardingRevision)
        assertEquals(null, store.value.pendingPublicId)
    }

    private class FakeSettingsStore(
        private val failWrites: Boolean = false,
    ) : NonSecretSettingsStore {
        private val state = MutableStateFlow(NonSecretSettings())
        val value: NonSecretSettings get() = state.value
        override val settings: Flow<NonSecretSettings> = state

        override suspend fun update(settings: NonSecretSettings) {
            if (failWrites) error("disk unavailable")
            state.value = settings
        }
    }
}
