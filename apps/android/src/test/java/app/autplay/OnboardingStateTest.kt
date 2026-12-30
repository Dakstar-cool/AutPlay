package app.autplay

import app.autplay.application.selfpairing.SelfPairingBindingIntent
import app.autplay.application.selfpairing.SelfPairingIdentity
import app.autplay.application.social.SocialResult
import app.autplay.data.settings.M5BindingCheckpoint
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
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
    fun phonePublishesOnlyAuthenticatedIdAndKeepsTheExistingSession() = runBlocking {
        val store = FakeSettingsStore()
        store.update(bound)
        completePhoneOnboarding(store, target) { profile ->
            assertEquals(ServerProfileId(server), profile)
            assertFalse(hasCompletedOnboarding(store.value))
            SocialResult.Success("server_listener")
        }
        assertEquals(bound.copy(pendingPublicId = "server_listener", onboardingRevision = ONBOARDING_REVISION), store.value)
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
