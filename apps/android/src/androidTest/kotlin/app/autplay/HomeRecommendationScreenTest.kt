package app.autplay

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollToKey
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.recommendation.OfflineRecommendationRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.ui.AppLanguage
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.CatalogEditionTrack
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.RecordingProjectionEntity
import app.autplay.data.local.entity.RecommendationPackEntity
import app.autplay.data.local.entity.ReleaseProjectionEntity
import app.autplay.data.local.entity.ReleaseTrackProjectionEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.erdtman.jcs.JsonCanonicalizer
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertTrue
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HomeRecommendationScreenTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() = runBlocking {
        stopPlaybackService()
        AutPlayRuntime.closeDatabaseForTests()
        context.deleteDatabase(AutPlayDatabase.DATABASE_NAME)
        context.deleteSharedPreferences("home-education")
        applicationNonSecretSettingsStore(context).update(
            NonSecretSettings(
                activeServerProfileId = ServerProfileId(PROFILE),
                activeUserId = UserId(USER),
                deviceId = DeviceId(DEVICE),
                serverBaseUrl = "https://offline.test",
                onboardingRevision = CURRENT_ONBOARDING_REVISION,
                pendingPublicId = "activity_fixture",
                appLanguage = AppLanguage.Russian.storedValue,
            ),
        )
        val db = AutPlayDatabase.open(context)
        seed(db)
        OfflineRecommendationRepository(db).storeVerifiedPack(pack(), BINDING, NOW)
        db.close()
    }

    @After
    fun tearDown() = runBlocking {
        scenario?.close()
        stopPlaybackService()
        AutPlayRuntime.closeDatabaseForTests()
        context.deleteDatabase(AutPlayDatabase.DATABASE_NAME)
        applicationNonSecretSettingsStore(context).update(NonSecretSettings())
    }

    @Test
    fun profileHomeShowsRelevantReleaseWithoutRecordingHiddenPackImpressions() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForHome()
        val releaseTile = hasTestTag("home-release:$RELEASE") and hasText("Relevant release")
        scrollToReleases()
        composeRule.onNodeWithTag("home-release-strip").performScrollToKey(RELEASE)
        composeRule.onNode(releaseTile).assertIsDisplayed()
        assertNoRecommendationRowsOrImpressions()
        scenario?.recreate()
        waitForHome()
        scrollToReleases()
        assertNoRecommendationRowsOrImpressions()
        composeRule.onNodeWithTag("home-release-strip").performScrollToKey(RELEASE)
        composeRule.onNode(releaseTile).performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("collection-details").fetchSemanticsNodes().any {
                it.config[SemanticsProperties.IndexForKey]("album-track-$RELEASE_TRACK") >= 0
            }
        }
        val track = hasText("Brand-new single")
        composeRule.onNodeWithTag("collection-details").performScrollToNode(track)
        composeRule.onNode(track).assertIsDisplayed()
    }

    private fun scrollToReleases() {
        val home = composeRule.onNodeWithTag("home-product-list")
        composeRule.waitUntil(10_000) {
            home.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]("home:new-releases") >= 0
        }
        home.performScrollToKey("home:new-releases")
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithTag("home-release-strip").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun assertNoRecommendationRowsOrImpressions() {
        val indexForKey = composeRule.onNodeWithTag("home-product-list")
            .fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
        for (key in listOf("home:recommendations-heading", "home:recommendations-hint", "home:recent-heading")) {
            org.junit.Assert.assertEquals(key, -1, indexForKey(key))
        }
        composeRule.onNodeWithTag("home-recommendation").assertDoesNotExist()
        composeRule.waitForIdle()
        assertTrue(runBlocking { AutPlayRuntime.database(context).journalDao().eventCount() == 0 })
    }

    @Test
    fun switchingOwnersDoesNotExposeThePriorPackOrRemoveTheLibraryEntry() = runBlocking {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForHome()
        val db = AutPlayRuntime.database(context)
        val repository = OfflineRecommendationRepository(db)
        assertTrue(repository.loadHomeFeed(BINDING, NOW).recommendationSections.isNotEmpty())
        applicationNonSecretSettingsStore(context).update(
            NonSecretSettings(
                activeServerProfileId = ServerProfileId(PROFILE),
                activeUserId = UserId(OTHER_USER),
                deviceId = DeviceId(OTHER_DEVICE),
                serverBaseUrl = "https://offline.test",
                onboardingRevision = CURRENT_ONBOARDING_REVISION,
                pendingPublicId = "activity_fixture",
                appLanguage = AppLanguage.Russian.storedValue,
            ),
        )
        val other = ClientEventBinding(UserId(OTHER_USER), DeviceId(OTHER_DEVICE), ServerProfileId(PROFILE))
        assertTrue(repository.loadHomeFeed(other, NOW).recommendationSections.isEmpty())
        assertTrue(db.libraryDao().trackRef(TRACK)?.rawTitle == "Local recommendation")
        composeRule.waitForIdle()
        assertNoRecommendationRowsOrImpressions()
    }

    private fun waitForHome() {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag("home-product-list").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private suspend fun seed(db: AutPlayDatabase) {
        db.catalogProjectionDao().upsertRecordings(
            listOf(
                RecordingProjectionEntity(
                    localRecordingId = LOCAL_RECORDING,
                    serverRecordingId = RECORDING,
                    redirectServerRecordingId = null,
                    title = "Local recommendation",
                    normalizedTitle = "local recommendation",
                    displayArtist = "AutPlay Artist",
                    normalizedArtist = "autplay artist",
                    artistCreditJson = "{}",
                    durationMs = 180_000,
                    recordingKind = "SONG",
                    versionText = null,
                    explicitState = 0,
                    artworkRef = null,
                    catalogVersion = 7,
                    projectionUpdatedAtMs = NOW,
                ),
                RecordingProjectionEntity(
                    localRecordingId = NEW_RELEASE_RECORDING,
                    serverRecordingId = NEW_RELEASE_SERVER_RECORDING,
                    redirectServerRecordingId = null,
                    title = "Brand-new single",
                    normalizedTitle = "brand-new single",
                    displayArtist = "AutPlay Artist",
                    normalizedArtist = "autplay artist",
                    artistCreditJson = "{}",
                    durationMs = 175_000,
                    recordingKind = "SONG",
                    versionText = null,
                    explicitState = 0,
                    artworkRef = null,
                    catalogVersion = 8,
                    projectionUpdatedAtMs = NOW,
                ),
            ),
        )
        db.catalogProjectionDao().upsertReleases(
            listOf(
                ReleaseProjectionEntity(
                    localReleaseId = RELEASE,
                    serverReleaseId = VAULT_RELEASE,
                    serverReleaseGroupId = null,
                    title = "Relevant release",
                    displayArtist = "AutPlay Artist",
                    releaseDateText = java.time.LocalDate.now().toString(),
                    releaseType = "ALBUM",
                    artworkRef = null,
                    catalogVersion = 7,
                    projectionUpdatedAtMs = NOW,
                    isDeleted = false,
                ),
            ),
        )
        db.catalogProjectionDao().upsertReleaseTracks(
            listOf(
                ReleaseTrackProjectionEntity(
                    localReleaseTrackId = RELEASE_TRACK,
                    serverReleaseTrackId = null,
                    localReleaseId = RELEASE,
                    // This track is delivered but has no listens. Another track qualifies the artist.
                    localRecordingId = NEW_RELEASE_RECORDING,
                    mediumPosition = 1,
                    sequenceNo = 1,
                    numberText = "1",
                    creditedTitle = "Local recommendation",
                    creditedArtist = "AutPlay Artist",
                    durationMs = 180_000,
                ),
            ),
        )
        db.libraryDao().upsertTrackRef(
            UserTrackRefEntity(
                localUserTrackRefId = TRACK,
                serverUserTrackRefId = null,
                localRecordingId = LOCAL_RECORDING,
                serverRecordingId = RECORDING,
                resolutionStatus = "RESOLVED",
                rawTitle = "Local recommendation",
                rawArtist = "AutPlay Artist",
                rawAlbum = "Relevant release",
                rawDurationMs = 180_000,
                resolutionConfidence = 1.0,
                syncState = "SYNCED",
                serverRowVersion = 1,
                lastLocalSequence = 0,
                createdAtMs = NOW,
                updatedAtMs = NOW,
                deletedAtMs = null,
                serverProfileId = PROFILE,
            ),
        )
        db.libraryDao().upsertEntry(
            LibraryEntryEntity(
                localLibraryEntryId = LIBRARY_ENTRY,
                serverLibraryEntryId = null,
                localUserTrackRefId = TRACK,
                addedAtMs = NOW,
                source = "IMPORT",
                availabilityStatus = "LOCAL",
                syncState = "SYNCED",
                serverRowVersion = 1,
                lastLocalSequence = 0,
                removedAtMs = null,
                updatedAtMs = NOW,
                serverProfileId = PROFILE,
            ),
        )
        val now = System.currentTimeMillis()
        fun newId() = java.util.UUID.randomUUID().toString()
        val delivered = newId()
        db.libraryDao().upsertTrackRef(UserTrackRefEntity(
            delivered, newId(), NEW_RELEASE_RECORDING, NEW_RELEASE_SERVER_RECORDING, "RESOLVED",
            "Brand-new single", "AutPlay Artist", "Relevant release", 175_000, 1.0, "CLEAN",
            1, 0, now, now, null, PROFILE,
        ))
        db.libraryDao().upsertEntry(LibraryEntryEntity(
            newId(), newId(), delivered, now, "IMPORT", "VAULT", "CLEAN", 1, 0, null,
            now, PROFILE, personalSave = true,
        ))
        db.catalogProjectionDao().putEditionTrack(CatalogEditionTrack(
            PROFILE, RELEASE_TRACK, VAULT_RELEASE, NEW_RELEASE_SERVER_RECORDING, newId(), newId(),
            "Relevant release", "AutPlay Artist", "ALBUM", java.time.LocalDate.now().toString(),
            1, 1, null, "Brand-new single", "AutPlay Artist", 175_000, false, 1, 1,
        ))
        repeat(20) { i ->
            db.historyDao().insert(app.autplay.data.local.entity.ListeningEventEntity(
                java.util.UUID.randomUUID().toString(), TRACK, RECORDING, now - (i + 1) * 180_000L,
                180_000L, 180_000L, 1.0, "ORGANIC", "GENERAL", null, "NONE", false, "SYNCED", now,
                serverProfileId = PROFILE,
            ))
        }
    }

    private fun pack(): RecommendationPackEntity {
        val raw = """{"payload_version":1,"offline_pack_id":"$PACK","recommendation_request_id":"$REQUEST","user_id":"$USER","device_id":"$DEVICE","pipeline":{"key":"cpu_baseline","version":"cpu-v1","manifest_sha256":"${"a".repeat(64)}"},"input_snapshot_sha256":"${"b".repeat(64)}","catalog_snapshot":7,"availability_snapshot":"availability-7","created_at_ms":$CREATED,"expires_at_ms":$EXPIRES,"request":{"schema_version":1,"canonicalization_version":1,"surface":"home","context":"GENERAL","limit":1,"exploration":0.1,"seed":42,"shadow":false},"items":[{"offline_pack_id":"$PACK","recording_id":"$RECORDING","source_rank":1,"pack_position":1,"section":"for_you","score":1.0,"reason_code":"AFFINITY","reason_codes":["AFFINITY"],"contributions":[{"source_key":"library_affinity","source_version":"1","source_rank":1,"raw_score":1.0,"provenance":{"kind":"explicit"}}]}]}"""
        val bytes = JsonCanonicalizer(raw).encodedString.toByteArray(StandardCharsets.UTF_8)
        return RecommendationPackEntity(
            offlinePackId = PACK,
            serverProfileId = PROFILE,
            ownerUserId = USER,
            catalogSnapshot = 7,
            modelBundleVersion = "cpu-v1",
            payloadVersion = 1,
            payloadEncoding = "RAW_JSON",
            payload = bytes,
            payloadSha256 = MessageDigest.getInstance("SHA-256").digest(bytes),
            createdAtMs = CREATED,
            expiresAtMs = EXPIRES,
        )
    }

    private companion object {
        const val PROFILE = "11111111-1111-4111-8111-111111111111"
        const val USER = "22222222-2222-4222-8222-222222222222"
        const val DEVICE = "33333333-3333-4333-8333-333333333333"
        const val PACK = "44444444-4444-4444-8444-444444444444"
        const val REQUEST = "55555555-5555-4555-8555-555555555555"
        const val RECORDING = "66666666-6666-4666-8666-666666666666"
        const val LOCAL_RECORDING = "77777777-7777-4777-8777-777777777777"
        const val TRACK = "88888888-8888-4888-8888-888888888888"
        const val LIBRARY_ENTRY = "99999999-9999-4999-8999-999999999999"
        const val RELEASE = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        const val VAULT_RELEASE = "a0000000-0000-4000-8000-000000000001"
        const val RELEASE_TRACK = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        const val NEW_RELEASE_RECORDING = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        const val NEW_RELEASE_SERVER_RECORDING = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        const val CREATED = 1_000L
        const val NOW = 2_000L
        const val EXPIRES = 4_102_444_800_000L
        const val OTHER_USER = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
        const val OTHER_DEVICE = "ffffffff-ffff-4fff-8fff-ffffffffffff"
        val BINDING = ClientEventBinding(UserId(USER), DeviceId(DEVICE), ServerProfileId(PROFILE))
    }
}
