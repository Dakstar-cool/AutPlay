package app.autplay.data.settings

import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.media3.common.Player
import app.autplay.application.settings.SettingsTransferCodec
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.playback.presentation.MiniPlayerDismissalCheckpoint
import app.autplay.playback.presentation.shouldRestoreDismissedMiniPlayer
import java.io.File
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DataStoreNonSecretSettingsStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test fun missingLanguageDefaultsToRussianAndSavedLanguagesSurviveUpgrade() = runBlocking {
        assertEquals("RU", NonSecretSettings().appLanguage)
        for (saved in listOf(null, "EN", "RU")) {
            val file = temporaryFolder.root.resolve("language-$saved.preferences_pb")
            val initial = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store = hostPreferenceStore(initial, file)
                assertEquals("RU", store.settings.first().appLanguage)
                if (saved != null) store.mutate { it.copy(appLanguage = saved) }
            } finally { initial.coroutineContext[Job]?.cancelAndJoin() }

            val reopened = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store = hostPreferenceStore(reopened, file)
                assertEquals(saved ?: "RU", store.settings.first().appLanguage)
                store.mutate { it.copy(downloadOnMeteredNetwork = true) }
                assertEquals(saved ?: "RU", store.settings.first().appLanguage)
            } finally { reopened.coroutineContext[Job]?.cancelAndJoin() }
        }
    }

    @Test fun audioPreferencesSurviveRecreationAndUnrelatedMutations() = runBlocking {
        val file = temporaryFolder.root.resolve("audio.preferences_pb")
        val expected = PlaybackAudioSettings("ALBUM", -3, true, true, listOf(-2, 3, 0, -4, 1))
        val first = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(first, file)
            assertEquals(PlaybackAudioSettings(), store.settings.first().playbackAudio)
            store.mutate { it.copy(playbackAudio = expected) }
            store.mutate { it.copy(appLanguage = "RU") }
        } finally { first.coroutineContext[Job]?.cancelAndJoin() }
        val second = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(second, file)
            assertEquals(expected, store.settings.first().playbackAudio)
            assertEquals("RU", store.settings.first().appLanguage)
            store.mutate { it.copy(playbackAudio = it.playbackAudio.copy(replayGainMode = "FUTURE_MODE")) }
            store.mutate { it.copy(downloadOnMeteredNetwork = true) }
            assertEquals("FUTURE_MODE", store.settings.first().playbackAudio.replayGainMode)
        } finally { second.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test
    fun playbackPreferencesSurviveRecreationAndDismissalResetsOnlyOnNewPlay() = runBlocking {
        val file = temporaryFolder.root.resolve("playback.preferences_pb")
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(firstScope, file)
            assertFalse(store.settings.first().smoothTrackTransitions)
            assertEquals(StreamQuality.ORIGINAL, store.settings.first().streamQuality)
            store.mutate { it.copy(streamQuality = StreamQuality.ECONOMY) }
            val checkpoint = MiniPlayerDismissalCheckpoint(store)
            assertFalse(checkpoint.restore())
            checkpoint.persist(true)
            store.mutate { it.copy(smoothTrackTransitions = true) }
            store.mutate { it.copy(accentPalette = "BLUE") }
        } finally { firstScope.coroutineContext[Job]?.cancelAndJoin() }
        val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(secondScope, file)
            val checkpoint = MiniPlayerDismissalCheckpoint(store)
            assertTrue(checkpoint.restore())
            assertTrue(store.settings.first().smoothTrackTransitions)
            assertEquals(StreamQuality.ECONOMY, store.settings.first().streamQuality)
            assertEquals("BLUE", store.settings.first().accentPalette)
            store.mutate { it.copy(smoothTrackTransitions = false) }
            assertFalse(store.settings.first().smoothTrackTransitions)
            val transferred = SettingsTransferCodec.encode(NonSecretSettings(miniPlayerDismissed = true))
            assertFalse("mini_player_dismissed" in transferred.decodeToString())
            val importWithDeviceMarker = (transferred.decodeToString().dropLast(1) +
                ",\"mini_player_dismissed\":false}").encodeToByteArray()
            store.mutate { SettingsTransferCodec.decode(importWithDeviceMarker, it) }
            assertTrue(checkpoint.restore())
            if (shouldRestoreDismissedMiniPlayer(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)) {
                checkpoint.persist(false)
            }
            assertFalse(store.settings.first().miniPlayerDismissed)
        } finally { secondScope.coroutineContext[Job]?.cancelAndJoin() }
        val thirdScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(thirdScope, file)
            assertFalse(MiniPlayerDismissalCheckpoint(store).restore())
            // Saved Activity state still covers recreation before its earlier write completed.
            assertTrue(MiniPlayerDismissalCheckpoint(store, initialDismissed = true).restore())
            assertTrue(store.settings.first().miniPlayerDismissed)
        } finally { thirdScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test
    fun legacyMeteredPreferenceMigratesToDownloadsAndKeepsUnknownPreferences() = runBlocking {
        val file = temporaryFolder.root.resolve("download-policy.preferences_pb")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(
                storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file.toOkioPath() },
                scope = scope,
            )
            val legacy = booleanPreferencesKey("sync_on_metered_network")
            val download = booleanPreferencesKey("download_on_metered_network")
            val future = stringPreferencesKey("future_preference")
            dataStore.edit { it[legacy] = true; it[future] = "preserved" }
            val store = DataStoreNonSecretSettingsStore(dataStore)
            assertTrue(store.settings.first().downloadOnMeteredNetwork)
            store.mutate { it.copy(downloadOnMeteredNetwork = false) }
            assertFalse(store.settings.first().downloadOnMeteredNetwork)
            val persisted = dataStore.data.first()
            assertNull(persisted[legacy])
            assertEquals(false, persisted[download])
            assertEquals("preserved", persisted[future])
        } finally { scope.coroutineContext[Job]?.cancelAndJoin() }
        val reopenedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            assertFalse(hostPreferenceStore(reopenedScope, file).settings.first().downloadOnMeteredNetwork)
        } finally { reopenedScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test
    fun requiredRecoverySetupAndExactSaveEvidenceSurviveRecreationWithoutLegacyBackfill() = runBlocking {
        val file = temporaryFolder.root.resolve("recovery-setup.preferences_pb")
        val binding = M5BindingCheckpoint(
            "44444444-4444-4444-8444-444444444444", "11111111-1111-4111-8111-111111111111", 1,
            "a".repeat(64), "fixture-key", "66666666-6666-4666-8666-666666666666",
            "77777777-7777-4777-8777-777777777777", 0,
        )
        val pending = AccountRecoverySetupCheckpoint(binding.serverInstanceId,
            "22222222-2222-4222-8222-222222222222", binding.bindingCommitId)
        val original = NonSecretSettings(
            activeServerProfileId = ServerProfileId(binding.serverInstanceId), activeUserId = UserId(pending.accountId),
            deviceId = DeviceId("33333333-3333-4333-8333-333333333333"),
            serverBaseUrl = "https://api.example.test", streamBaseUrl = "https://stream.example.test",
            m5Binding = binding, accountRecoverySetup = pending,
        )
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(firstScope, file)
            assertNull(store.settings.first().accountRecoverySetup)
            store.update(original)
        } finally { firstScope.coroutineContext[Job]?.cancelAndJoin() }

        val saved = pending.copy(savedCodeGeneration = 7, savedDocumentSha256 = "b".repeat(64))
        val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(secondScope, file)
            assertEquals(original, store.settings.first())
            assertTrue(pending.matches(store.settings.first()))
            store.mutate { it.copy(accountRecoverySetup = saved) }
        } finally { secondScope.coroutineContext[Job]?.cancelAndJoin() }

        val thirdScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(thirdScope, file)
            assertEquals(original.copy(accountRecoverySetup = saved), store.settings.first())
            store.mutate { it.copy(accountRecoverySetup = null) }
            assertEquals(original.copy(accountRecoverySetup = null), store.settings.first())
            assertFalse(saved.matches(original.copy(activeUserId = UserId("99999999-9999-4999-8999-999999999999"))))
            assertFalse(saved.matches(original.copy(m5Binding = binding.copy(bindingCommitId = "88888888-8888-4888-8888-888888888888"))))
        } finally { thirdScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    private fun hostPreferenceStore(scope: CoroutineScope, file: File): DataStoreNonSecretSettingsStore =
        DataStoreNonSecretSettingsStore(PreferenceDataStoreFactory.create(
            // Android's SDK stub selects File.renameTo on the host, which cannot replace a file
            // on Windows. Okio uses host NIO atomic replacement with the real preferences codec.
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file.toOkioPath() },
            scope = scope,
        ))

    @Test
    fun registrationOriginSurvivesReopeningUntilSetupCompletesWithoutBindingTheServer() = runBlocking {
        val file = temporaryFolder.root.resolve("registration-origin.preferences_pb")
        val origin = "https://original.example.test"
        val first = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(first, file)
            store.update(NonSecretSettings(
                portableAccountId = "22222222-2222-4222-8222-222222222222",
                portableAccountKeyThumbprint = "a".repeat(64),
                pendingPublicId = "local_listener",
                onboardingRegistrationOrigin = origin,
            ))
            store.mutate { it.copy(accentPalette = "BLUE") }
        } finally { first.coroutineContext[Job]?.cancelAndJoin() }
        val reopened = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(reopened, file)
            val saved = store.settings.first()
            assertEquals(origin, saved.onboardingRegistrationOrigin)
            assertNull(saved.serverBaseUrl)
            assertNull(saved.m5Binding)
            assertFalse(SettingsTransferCodec.encode(saved).decodeToString().contains(origin))
            assertTrue(app.autplay.completeOnboarding(store, "local_listener"))
            assertNull(store.settings.first().onboardingRegistrationOrigin)
            assertEquals(saved.portableAccountId, store.settings.first().portableAccountId)
        } finally { reopened.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test
    fun verifiedLoginSurvivesProcessRestartAndRotationOnlyWithinItsOwnBinding() = runBlocking {
        val file = temporaryFolder.root.resolve("verified-login.preferences_pb")
        val binding = M5BindingCheckpoint(
            "44444444-4444-4444-8444-444444444444", "11111111-1111-4111-8111-111111111111", 1,
            "a".repeat(64), "fixture-key", "66666666-6666-4666-8666-666666666666",
            "77777777-7777-4777-8777-777777777777", 0,
        )
        val original = NonSecretSettings(
            activeServerProfileId = ServerProfileId(binding.serverInstanceId),
            activeUserId = UserId("22222222-2222-4222-8222-222222222222"),
            deviceId = DeviceId("33333333-3333-4333-8333-333333333333"),
            serverBaseUrl = "https://api.example.test", streamBaseUrl = "https://stream.example.test",
            m5Binding = binding, pendingPublicId = "registration_input",
        )
        val verified = VerifiedProfileLogin("verified_login", requireNotNull(original.profileBindingKey()))
        val first = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            hostPreferenceStore(first, file).update(original.copy(verifiedProfileLogin = verified))
        } finally { first.coroutineContext[Job]?.cancelAndJoin() }
        val reopened = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(reopened, file)
            assertEquals(verified, store.settings.first().currentProfileLogin())
            assertFalse(SettingsTransferCodec.encode(store.settings.first()).decodeToString().contains(verified.publicId))
            store.mutate { it.copy(m5Binding = binding.copy(sessionId = binding.serverInstanceId, sessionGeneration = 1)) }
            assertEquals(verified, store.settings.first().currentProfileLogin())
            store.mutate { it.copy(m5Binding = binding.copy(bindingCommitId = binding.sessionId)) }
            assertNull(store.settings.first().verifiedProfileLogin)
            assertEquals("registration_input", store.settings.first().pendingPublicId)
        } finally { reopened.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test
    fun pendingPublicIdSurvivesRecreationAndPreservesExistingBinding() = runBlocking {
        val file = temporaryFolder.root.resolve("public-id.preferences_pb")
        val original = NonSecretSettings(
            activeServerProfileId = ServerProfileId("11111111-1111-4111-8111-111111111111"),
            activeUserId = UserId("22222222-2222-4222-8222-222222222222"),
            deviceId = DeviceId("33333333-3333-4333-8333-333333333333"),
            serverBaseUrl = "https://api.example.test",
            streamBaseUrl = "https://stream.example.test",
            libraryRootTreeUri = "content://provider/tree/music",
            onboardingRevision = CURRENT_ONBOARDING_REVISION,
        )
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(firstScope, file)
            store.update(original)
            store.mutate { it.copy(pendingPublicId = "local_listener") }
            store.mutate { it.copy(accentPalette = "BLUE") }
        } finally { firstScope.coroutineContext[Job]?.cancelAndJoin() }
        val reopenedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = hostPreferenceStore(reopenedScope, file)
            assertEquals(original.copy(pendingPublicId = "local_listener", accentPalette = "BLUE"), store.settings.first())
            assertTrue(runCatching { store.mutate { it.copy(pendingPublicId = "invalid ID") } }.isFailure)
            assertEquals("local_listener", store.settings.first().pendingPublicId)
        } finally { reopenedScope.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test
    fun incompleteRecoverySetupCannotBeReadAsAnOptionalLegacyAccount() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(scope = scope,
                produceFile = { temporaryFolder.root.resolve("incomplete-recovery-setup.preferences_pb") })
            dataStore.edit {
                it[stringPreferencesKey("account_recovery_setup_server_id")] = "11111111-1111-4111-8111-111111111111"
            }
            val store = DataStoreNonSecretSettingsStore(dataStore)
            assertTrue(runCatching { store.settings.first() }.exceptionOrNull() is IllegalArgumentException)
        } finally { scope.coroutineContext[Job]?.cancelAndJoin() }
    }

    @Test
    fun trustEvidenceWithoutCapabilitiesSurvivesInitialPersistence() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { temporaryFolder.root.resolve("settings.preferences_pb") },
        )
        val store = DataStoreNonSecretSettingsStore(dataStore)
        val evidence = M5TrustEvidence(
            identityPublicKeySpkiB64 = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
            serverLabelHint = "Local server",
        )
        try {
            store.update(
                NonSecretSettings(
                    activeServerProfileId = ServerProfileId("11111111-1111-4111-8111-111111111111"),
                    activeUserId = UserId("22222222-2222-4222-8222-222222222222"),
                    deviceId = DeviceId("33333333-3333-4333-8333-333333333333"),
                    serverBaseUrl = "https://api.example.test",
                    streamBaseUrl = "https://stream.example.test",
                    m5Binding = M5BindingCheckpoint(
                        bindingCommitId = "44444444-4444-4444-8444-444444444444",
                        serverInstanceId = "55555555-5555-4555-8555-555555555555",
                        identityEpoch = 1,
                        identityThumbprintSha256 = "a".repeat(64),
                        deviceKeyAlias = "autplay.m5.test",
                        sessionId = "66666666-6666-4666-8666-666666666666",
                        sessionFamilyId = "77777777-7777-4777-8777-777777777777",
                        sessionGeneration = 0,
                    ),
                    m5TrustEvidence = evidence,
                    m5LocalDataDecision = "KEEP_LOCAL",
                ),
            )

            assertEquals(evidence, store.settings.first().m5TrustEvidence)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun boundServerProfileSurvivesDataStoreRecreation() = runBlocking {
        val file = temporaryFolder.root.resolve("recreated-settings.preferences_pb")
        val expected = NonSecretSettings(
            activeServerProfileId = ServerProfileId("11111111-1111-4111-8111-111111111111"),
            activeUserId = UserId("22222222-2222-4222-8222-222222222222"),
            deviceId = DeviceId("33333333-3333-4333-8333-333333333333"),
            serverBaseUrl = "https://api.example.test",
            streamBaseUrl = "https://stream.example.test",
            m5Binding = M5BindingCheckpoint(
                bindingCommitId = "44444444-4444-4444-8444-444444444444",
                serverInstanceId = "55555555-5555-4555-8555-555555555555",
                identityEpoch = 2,
                identityThumbprintSha256 = "a".repeat(64),
                deviceKeyAlias = "autplay.m5.recreated",
                sessionId = "66666666-6666-4666-8666-666666666666",
                sessionFamilyId = "77777777-7777-4777-8777-777777777777",
                sessionGeneration = 3,
            ),
            m5TrustEvidence = M5TrustEvidence(
                identityPublicKeySpkiB64 = Base64.getEncoder().encodeToString(ByteArray(32) { 9 }),
                serverLabelHint = "Persistent server",
            ),
            m5LocalDataDecision = "KEEP_LOCAL",
        )

        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val firstStore = DataStoreNonSecretSettingsStore(
            PreferenceDataStoreFactory.create(scope = firstScope, produceFile = { file }),
        )
        firstStore.update(expected)
        firstScope.coroutineContext[Job]?.cancelAndJoin()

        val reopenedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val reopenedStore = DataStoreNonSecretSettingsStore(
                PreferenceDataStoreFactory.create(scope = reopenedScope, produceFile = { file }),
            )
            assertEquals(expected, reopenedStore.settings.first())
        } finally {
            reopenedScope.cancel()
        }
    }
}
