package app.autplay

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.test.filters.SdkSuppress
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assert
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.unit.width
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.artist.artistScope
import app.autplay.application.importing.CreateLocalImportCommand
import app.autplay.application.importing.ImportResolverState
import app.autplay.application.importing.ImportRowInput
import app.autplay.application.importing.LocalImportReviewRepository
import app.autplay.application.importing.MatchCandidateInput
import app.autplay.application.importing.RecordShadowEvaluationCommand
import app.autplay.data.local.CollectionPreferenceEvent
import app.autplay.data.local.artistPreferenceTarget
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.RecordingProjectionEntity
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.PlaylistEntity
import app.autplay.data.local.entity.PlaylistEntryEntity
import app.autplay.data.local.entity.ReleaseProjectionEntity
import app.autplay.data.local.entity.ReleaseTrackProjectionEntity
import app.autplay.data.local.entity.TrackMetadataEntity
import kotlinx.coroutines.flow.first
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.application.importing.ContentUriInspector
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.decoded
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.search.refreshTrackSearch
import app.autplay.domain.LocalId
import app.autplay.playback.AutPlayPlaybackService
import app.autplay.playback.PlaybackShutdownPersistence
import kotlinx.serialization.json.*
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.playback.PlaybackUiState
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.PlaybackRuntimeState
import app.autplay.playback.ServicePlaybackSessionOwner
import app.autplay.ui.theme.AutPlayAccent
import app.autplay.ui.autPlayAndroidColorScheme
import app.autplay.ui.AppLanguage
import app.autplay.ui.core.LibrarySection
import java.io.File
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfflineLibraryScreenTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val defaultStrings get() = localizedAppContext(context, AppLanguage.English)
    private var scenario: ActivityScenario<MainActivity>? = null
    private val waveSamples = mutableListOf<Uri>()

    @Before
    fun setUp() = runBlocking {
        AutPlayRuntime.closeDatabaseForTests()
        context.deleteDatabase("autplay.db")
        applicationNonSecretSettingsStore(context).update(
            NonSecretSettings(
                activeServerProfileId = ServerProfileId("51111111-1111-4111-8111-111111111111"),
                activeUserId = UserId("31111111-1111-4111-8111-111111111111"),
                deviceId = DeviceId("41111111-1111-4111-8111-111111111111"),
                serverBaseUrl = "https://offline.test",
                onboardingRevision = CURRENT_ONBOARDING_REVISION,
                pendingPublicId = "activity_fixture",
            ),
        )
    }

    @After
    fun tearDown() = runBlocking {
        if (PlaybackRuntimeState.state.value.isPlaying) {
            ServicePlaybackSessionOwner(context).dispatch(PlaybackCommand.Stop)
            composeRule.waitUntil(10_000) { !PlaybackRuntimeState.state.value.isPlaying }
        }
        scenario?.close()
        stopPlaybackService()
        waveSamples.forEach { audio -> context.contentResolver.delete(audio, null, null) }
        AutPlayRuntime.closeDatabaseForTests()
        context.deleteDatabase("autplay.db")
        applicationNonSecretSettingsStore(context).update(
            NonSecretSettings(
                onboardingRevision = CURRENT_ONBOARDING_REVISION,
                pendingPublicId = "activity_fixture",
            ),
        )
    }

    private suspend fun stopPlaybackService() {
        // Starting a queue for unavailable audio can also leave a service holding the fixture database.
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync { context.stopService(Intent(context, AutPlayPlaybackService::class.java)) }
        val manager = context.getSystemService(ActivityManager::class.java)
        composeRule.waitUntil(10_000) {
            @Suppress("DEPRECATION")
            manager.getRunningServices(Int.MAX_VALUE).none { it.service.className == AutPlayPlaybackService::class.java.name }
        }
        instrumentation.waitForIdleSync()
        PlaybackShutdownPersistence.awaitPending()
        PlaybackRuntimeState.publish(PlaybackUiState())
    }

    @Test
    fun systemBackReturnsToHomeFromRoomsAndLibrary() {
        runBlocking { applicationNonSecretSettingsStore(context).mutate { it.copy(appLanguage = "EN") } }
        scenario = ActivityScenario.launch(MainActivity::class.java)
        for ((destination, screen) in listOf(
            R.string.nav_wave_rooms to "wave-room-screen",
            R.string.nav_library to "library-overview-list",
        )) {
            waitForNavigation(defaultStrings.getString(destination)).performClick()
            composeRule.onNodeWithTag(screen).assertIsDisplayed()

            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)

            composeRule.onNodeWithTag("home-product-list").assertIsDisplayed()
            composeRule.onNodeWithTag(screen).assertDoesNotExist()
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun libraryOverviewRanksArtistsByWeeklyTimeAndRoundsListeningTimeDown(): Unit = runBlocking {
        val short = importPlayableSample("Short play", artist = "Multiple Sessions")
        val long = importPlayableSample("Long play", artist = "More Listening")
        val database = AutPlayRuntime.database(context)
        val library = LibraryVerticalSliceRepository(database)
        val now = System.currentTimeMillis()
        repeat(2) {
            library.recordListening(null, LocalId.random(), short, 1_770_000, 1_800_000, false, "ORGANIC", now = now)
        }
        library.recordListening(null, LocalId.random(), long, 7_200_000, 7_200_000, false, "ORGANIC", now = now)
        library.recordListening(null, LocalId.random(), short, 14_400_000, 14_400_000, false, "ORGANIC",
            now = now - java.time.Duration.ofDays(8).toMillis())
        library.setPlaybackPreference(null, long, LocalId.random(), "LIKED", null, now)
        val strings = localizedAppContext(context, AppLanguage.Russian)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        val wave = composeRule.onNodeWithTag("library-collection-wave")
        val favorites = hasAnyAncestor(hasTestTag("library-liked-preview"))
        val overview = composeRule.onNodeWithTag("library-overview-list")
        wave.assertDoesNotExist()
        composeRule.waitUntil(10_000) { composeRule.onNode(favorites and hasText("Long play")).isDisplayed() }
        composeRule.onNode(favorites and hasText("Short play")).assertDoesNotExist()
        composeRule.onNodeWithTag("library-liked-count")
            .assertTextContains(strings.resources.getQuantityString(R.plurals.ui_library_refresh_collection_track_count, 1, 1))
        val artistSection = hasTestTag("library-most-listened-artists")
        overview.performScrollToNode(artistSection)
        val more = composeRule.onNode(hasText("More Listening") and hasAnyAncestor(artistSection), useUnmergedTree = true)
        val multiple = composeRule.onNode(hasText("Multiple Sessions") and hasAnyAncestor(artistSection), useUnmergedTree = true)
        composeRule.waitUntil(10_000) { more.isDisplayed() && multiple.isDisplayed() }
        org.junit.Assert.assertTrue(more.getUnclippedBoundsInRoot().left < multiple.getUnclippedBoundsInRoot().left)
        composeRule.onNode(hasText("#1") and hasAnyAncestor(artistSection), useUnmergedTree = true).assertIsDisplayed()
        val durations = listOf(strings.getString(R.string.library_artist_listened_minutes, 59),
            strings.resources.getQuantityString(R.plurals.library_artist_listened_hours, 2, 2))
        for (label in durations) {
            composeRule.onNode(hasText(label) and hasAnyAncestor(artistSection), useUnmergedTree = true).assertIsDisplayed()
        }
        val prepared = app.autplay.application.artist.RoomArtistCatalogPort(database)
            .search(app.autplay.application.artist.artistScope(null), "Multiple Sessions").first().single()
        composeRule.waitUntil(10_000) {
            AutPlayRuntime.artistPages(context).page(null, prepared.key)?.appearances?.any {
                (it.localTarget as? app.autplay.application.artist.ArtistLocalTarget.Track)?.localUserTrackRefId == short.value
            } == true
        }
        composeRule.runOnIdle {
            val page = requireNotNull(AutPlayRuntime.artistPages(context).page(null, prepared.key))
            org.junit.Assert.assertTrue(page.appearances.any {
                (it.localTarget as? app.autplay.application.artist.ArtistLocalTarget.Track)?.localUserTrackRefId == short.value
            })
        }
        val artistButton = hasText("Multiple Sessions") and hasAnyAncestor(artistSection) and hasClickAction()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(artistButton).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(artistButton).performSemanticsAction(SemanticsActions.OnClick)
        val header = composeRule.onNodeWithTag("artist-header")
        try {
            composeRule.waitUntil(10_000) { header.isDisplayed() }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError(composeRule.onRoot().printToString(), failure)
        }
        composeRule.onNodeWithTag("collection-details").performScrollToNode(hasText("Short play"))
        androidx.test.espresso.Espresso.pressBack()
        overview.assertIsDisplayed()

        overview.performScrollToNode(hasTestTag("library-liked-preview"))
        composeRule.onNodeWithTag("library-liked-open").performClick()
        val heart = composeRule.onNodeWithTag("library-favorites")
        heart.assert(isSelected()).performClick()
        scrollLibraryTo(hasTestTag("library-track-${short.value}"))
        heart.performClick()
        scrollLibraryTo(hasTestTag("library-track-${long.value}"))
        composeRule.onNodeWithTag("library-track-${short.value}").assertDoesNotExist()
        composeRule.onNodeWithTag("library-like-${long.value}").assert(isSelected()).performClick()
        val empty = strings.getString(R.string.library_favorites_empty)
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithText(empty).fetchSemanticsNodes().isNotEmpty() }
        androidx.test.espresso.Espresso.pressBack()
        overview.assertIsDisplayed()
        composeRule.onNode(favorites and hasText(empty)).assertIsDisplayed()
        composeRule.onNode(favorites and hasText("Long play")).assertDoesNotExist()
        composeRule.onNodeWithTag("library-liked-count").assertDoesNotExist()
        composeRule.onNodeWithTag("open-profile-settings").performClick()
        composeRule.onNodeWithTag("settings-row-downloads").performScrollTo().performClick()
        composeRule.waitUntil(10_000) { composeRule.onNodeWithTag("downloads-list").isDisplayed() }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun favoritesPreviewScrollsInThreeTrackColumnsAndPlaysTheSelectedTrack(): Unit = runBlocking {
        val demos = listOf(
            "Ночной берег" to "Линия моря", "Сумерки" to "Линия моря", "Последний свет" to "Линия моря",
            "Тихий свет" to "Маяк", "Письма на север" to "Маяк", "Северный ветер" to "Маяк",
            "Мимо окон" to "Тёплый воздух", "Первая оттепель" to "Тёплый воздух", "По дороге домой" to "Тёплый воздух",
            "После дождя" to "Созвездие", "Южное небо" to "Созвездие", "На рассвете" to "Созвездие",
        )
        val database = AutPlayRuntime.database(context)
        val library = LibraryVerticalSliceRepository(database)
        val now = System.currentTimeMillis()
        val tracks = demos.mapIndexed { index, (title, artist) ->
            val group = index / 3
            val track = importPlayableSample(title, artist = artist, sample = "tone")
            seedSunsetArtwork(context, database, "legacy-unscoped", track.value, warm = group % 2 == 1)
            library.setPlaybackPreference(null, track, LocalId.random(), "LIKED", null, now + index)
            if (index % 3 == 0) library.recordListening(null, LocalId.random(), track, 3_540_000L - 300_000L * group,
                3_600_000, false, "ORGANIC", now = now)
            track
        }
        val strings = localizedAppContext(context, AppLanguage.Russian)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        fun preview(track: LocalId) = composeRule.onNodeWithTag("library-preview-${track.value}")
        val firstColumn = tracks.takeLast(3).asReversed()
        composeRule.waitUntil(10_000) { firstColumn.all { preview(it).isDisplayed() } }
        val bounds = firstColumn.map { preview(it).getUnclippedBoundsInRoot() }
        org.junit.Assert.assertTrue(bounds.zipWithNext().all { (above, below) ->
            above.left == below.left && above.bottom <= below.top
        })
        saveUiScreenshot("library-favorites-carousel")

        composeRule.onNodeWithTag("library-liked-tracks").performScrollToIndex(3)
        val selected = tracks[1]
        preview(selected).assertIsDisplayed().performClick()
        composeRule.waitUntil(15_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == selected.value }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun collectionWaveStartsFromPersonalMembersAndPreservesPlaybackWhenNoTracksRemain(): Unit = runBlocking {
        val cached = importPlayableSample("Cached only", artist = "First")
        val liked = importPlayableSample("Liked only", artist = "Second")
        val database = AutPlayRuntime.database(context)
        val library = LibraryVerticalSliceRepository(database)
        val now = System.currentTimeMillis()
        for (track in listOf(cached, liked)) {
            val saved = requireNotNull(database.libraryDao().entryForTrack(track.value))
            database.libraryDao().upsertEntry(saved.copy(personalSave = false))
        }
        library.setPlaybackPreference(null, liked, LocalId.random(), "LIKED", null, now)
        val vaultOnly = LocalId.random()
        val likedRef = requireNotNull(database.libraryDao().trackRef(liked.value))
        database.libraryDao().upsertTrackRef(likedRef.copy(
            localUserTrackRefId = vaultOnly.value,
            serverUserTrackRefId = LocalId.random().value,
            localRecordingId = null,
            serverRecordingId = LocalId.random().value,
            rawTitle = "Vault only",
            resolutionStatus = "RESOLVED",
        ))
        library.setPlaybackPreference(null, vaultOnly, LocalId.random(), "LIKED", null, now)
        val sampled = database.libraryDao().collectionWaveCandidates(likedRef.serverProfileId, vaultAvailable = true, limit = 2)
        org.junit.Assert.assertEquals(listOf(liked.value, vaultOnly.value), sampled.map { it.trackRefId })
        org.junit.Assert.assertEquals(listOf(true, false), sampled.map { it.localAudio })
        val strings = localizedAppContext(context, AppLanguage.Russian)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        val favoritesPlay = hasTestTag("library-play-favorites") and isEnabled()
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(favoritesPlay).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(favoritesPlay).performClick()
        composeRule.waitUntil(15_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == liked.value }
        }
        val favoritesQueue = requireNotNull(database.queueDao().activeSnapshotOnce()).queueSnapshotId
        composeRule.onNodeWithTag("library-liked-open").performClick()
        val enabledWave = hasTestTag("library-collection-wave") and isEnabled()
        val start = composeRule.onNode(enabledWave)
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(enabledWave).fetchSemanticsNodes().isNotEmpty() }
        start.performClick()
        composeRule.waitUntil(15_000) {
            PlaybackRuntimeState.state.value.let {
                it.isPlaying && it.localUserTrackRefId == liked.value && it.queueSnapshotId != favoritesQueue
            }
        }
        val queue = requireNotNull(database.queueDao().activeSnapshotOnce())
        org.junit.Assert.assertEquals("LIBRARY", queue.queueType)
        org.junit.Assert.assertEquals("library-collection-wave", queue.sourceContextId)
        org.junit.Assert.assertEquals(listOf(liked.value),
            database.queueDao().entries(queue.queueSnapshotId, 20).map { it.localUserTrackRefId })
        library.setPlaybackPreference(null, liked, LocalId.random(), "NEUTRAL", null, now + 1)
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(enabledWave).fetchSemanticsNodes().isNotEmpty() }
        start.performClick()
        val empty = strings.getString(R.string.library_wave_empty)
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithText(empty).fetchSemanticsNodes().isNotEmpty() }
        org.junit.Assert.assertEquals(queue.queueSnapshotId, database.queueDao().activeSnapshotOnce()?.queueSnapshotId)
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun homeGenreDiscPlaysMatchingLocalTracksWithoutRecommendations() {
        val rockOne = importPlayableSample("Северный звук", artist = "Север")
        val rockTwo = importPlayableSample("Каменный берег", artist = "Берег")
        val jazz = importPlayableSample("Джаз у окна", artist = "Окно")
        val database = AutPlayRuntime.database(context)
        runBlocking {
            for ((track, genre) in listOf(rockOne to "Rock", rockTwo to "Рок", jazz to "Jazz")) {
                database.trackMetadataDao().upsert(TrackMetadataEntity(
                    "legacy-unscoped", track.value, 1,
                    """{"revision":1,"state":"LOCAL","fields":{"genres":["$genre"]}}""",
                    null, System.currentTimeMillis(),
                ))
            }
        }
        scenario = ActivityScenario.launch(MainActivity::class.java)
        val strings = localizedAppContext(context, AppLanguage.Russian)
        val wheel = hasAnyAncestor(hasTestTag("home-wave-wheel"))
        val rock = hasText(strings.getString(R.string.home_wheel_rock)) and wheel and isSelected()
        composeRule.onNodeWithTag("home-product-list").performScrollToNode(hasTestTag("home-wave-wheel"))
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(rock).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(rock).assertIsDisplayed().performClick()
        composeRule.waitUntil(15_000) { PlaybackRuntimeState.state.value.isPlaying }
        val snapshot = requireNotNull(PlaybackRuntimeState.state.value.queueSnapshotId)
        val entries = runBlocking { database.queueDao().entries(snapshot, 10) }
        org.junit.Assert.assertEquals(setOf(rockOne.value, rockTwo.value), entries.map { it.localUserTrackRefId }.toSet())
        org.junit.Assert.assertTrue(entries.all { it.recommendationAttributionJson == null })
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun wheelStartsFromArtistOrImportedFavoritesThenFollowsListeningTime(): Unit = runBlocking {
        val binding = app.autplay.application.sync.ClientEventBinding(UserId(LocalId.random().value),
            DeviceId(LocalId.random().value), ServerProfileId(PROFILE))
        val db = AutPlayRuntime.database(context)
        val library = LibraryVerticalSliceRepository(db)
        val tagged = listOf("Indie rock", "Post-rock", "Pop", "Rap/Hip Hop").associateWith { genre ->
            (1..2).map { index ->
                val artist = if (genre in listOf("Indie rock", "Post-rock")) "Northern Band" else "Performer " + genre
                val id = importPlayableSample("Track " + genre + index, binding, artist)
                db.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, id.value, 1,
                    """{"revision":1,"state":"READY","fields":{"genres":["GENRE"]}}""".replace("GENRE", genre), null, 1))
                id
            }
        }
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val response = java.util.concurrent.atomic.AtomicReference("""{"genres":{},"artists":{"northern band":1}}""")
        val creds = app.autplay.data.security.AndroidKeystoreCredentialStore(context)
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                    val reply = okhttp3.mockwebserver.MockResponse()
                    if (request.requestUrl?.encodedPath != "/api/v1/artist-onboarding/wheel-profile") return reply.setResponseCode(404)
                    requests.incrementAndGet()
                    return response.get()?.let { reply.setBody(it) } ?: reply.setResponseCode(503)
                }
            }
            server.start()
            creds.write(binding.serverProfileId, app.autplay.data.security.SessionCredentialEnvelopeCodec.encode(
                app.autplay.data.security.SessionCredentialEnvelope("wheel-fixture", null, 0)))
            try {
                applicationNonSecretSettingsStore(context).mutate { it.copy(serverBaseUrl = server.url("/").toString().trimEnd('/')) }
                scenario = ActivityScenario.launch(MainActivity::class.java)
                val strings = localizedAppContext(context, AppLanguage.Russian)
                val wheel = hasAnyAncestor(hasTestTag("home-wave-wheel"))
                fun center(label: Int) {
                    composeRule.onNodeWithTag("home-product-list").performScrollToNode(hasTestTag("home-wave-wheel"))
                    val matcher = wheel and hasText(strings.getString(label)) and isSelected()
                    composeRule.waitUntil(15_000) { composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
                }
                composeRule.waitUntil(15_000) { requests.get() > 0 }
                center(R.string.home_wheel_rock)
                for (subgenre in listOf("Indie rock", "Post-rock")) composeRule.onNode(wheel and hasText(subgenre)).assertIsDisplayed()
                // The two subgenres form the playable Rock mix even with no track tagged just "Rock".
                val mix = app.autplay.application.recommendation.HomeWheelRanking.suggestions(db, PROFILE, null).mixes.getValue("rock")
                org.junit.Assert.assertEquals((tagged.getValue("Indie rock") + tagged.getValue("Post-rock")).map { it.value }.toSet(), mix.trackIds)
                waitForNavigation(strings.getString(R.string.nav_library)).performClick()
                response.set("""{"genres":{"Rap/Hip Hop":3,"Rock":1},"artists":{}}""")
                waitForNavigation(strings.getString(R.string.nav_home)).performClick()
                center(R.string.home_wheel_hip_hop)

                response.set(null)
                scenario?.close()
                scenario = ActivityScenario.launch(MainActivity::class.java)
                center(R.string.home_wheel_hip_hop)
                val now = System.currentTimeMillis()
                val rock = tagged.getValue("Indie rock").first()
                library.recordListening(binding, LocalId.random(), rock, 36_000_000, 36_000_000, true, "ORGANIC", now = now)
                library.recordListening(binding, LocalId.random(), rock, 36_000_000, 36_000_000, false, "ORGANIC",
                    now = now - java.time.Duration.ofDays(31).toMillis())
                val pop = tagged.getValue("Pop").first()
                library.recordListening(binding, LocalId.random(), pop, 3_600_000, 3_600_000, false, "ORGANIC", now = now)
                center(R.string.home_wheel_pop)
            } finally { scenario?.close(); scenario = null; creds.clear(binding.serverProfileId) }
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun favoriteArtistsShowFivePlacesForTheLastSevenDays(): Unit = runBlocking {
        val db = AutPlayRuntime.database(context)
        val library = LibraryVerticalSliceRepository(db)
        val now = System.currentTimeMillis()
        val minutes = linkedMapOf("Aster" to 60, "Birch" to 120, "Cedar" to 45, "Dawn" to 80, "Elm" to 20, "Fern" to 15)
        for ((artist, total) in minutes) {
            val track = importPlayableSample("Track " + artist, artist = artist)
            // Two separate listens form the hour that puts Aster in third place.
            val listens = if (artist == "Aster") listOf(30, 30) else listOf(total)
            for (part in listens) {
                val duration = part * 60_000L
                library.recordListening(null, LocalId.random(), track, duration, duration, false, "ORGANIC", now = now)
            }
            if (artist == "Fern") {
                library.recordListening(null, LocalId.random(), track, 43_200_000L, 43_200_000L, false, "ORGANIC",
                    now = now - java.time.Duration.ofDays(8).toMillis())
            }
        }
        val expected = listOf("Birch", "Dawn", "Aster", "Cedar", "Elm")
        val ranking = app.autplay.application.library.CoreProductRepository(db).mostListenedArtists(null, null, now).first()
        org.junit.Assert.assertEquals(expected, ranking.map { it.artistName })
        org.junit.Assert.assertEquals(expected.map { minutes.getValue(it) * 60_000L }, ranking.map { it.listenedMs })
        val strings = localizedAppContext(context, AppLanguage.Russian)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        val section = hasTestTag("library-most-listened-artists")
        composeRule.onNodeWithTag("library-overview-list").performScrollToNode(section)
        val row = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and hasAnyAncestor(section)
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        for ((index, artist) in expected.withIndex()) {
            composeRule.onNode(row).performScrollToKey(artist)
            composeRule.onNode(hasText(artist) and hasAnyAncestor(section), useUnmergedTree = true).assertIsDisplayed()
            composeRule.onNode(hasText("#" + (index + 1)) and hasAnyAncestor(section), useUnmergedTree = true).assertIsDisplayed()
        }
        composeRule.onAllNodes(hasText("Fern") and hasAnyAncestor(section)).assertCountEquals(0)
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun favoriteArtistsPageSeparatesMonthlyListeningFromArtistLikes(): Unit = runBlocking {
        val database = AutPlayRuntime.database(context)
        val library = LibraryVerticalSliceRepository(database)
        val catalog = RoomArtistCatalogPort(database)
        val owner = "legacy-unscoped"
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val monthStart = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            .withDayOfMonth(1).atStartOfDay(zone).toInstant().toEpochMilli()

        val mostPlayed = "Созвездие"
        val likedAndPlayed = "Линия моря"
        val likedWithoutListening = "Тёплый воздух"
        val previouslyPlayed = "Эхо ноября"
        val favoriteTrack = importPlayableSample("На рассвете", artist = mostPlayed)
        seedSunsetArtwork(context, database, owner, favoriteTrack.value, warm = true)
        library.setPlaybackPreference(null, favoriteTrack, LocalId.random(), "LIKED", null, now)
        library.recordListening(null, LocalId.random(), favoriteTrack, 7_200_000, 7_200_000, false, "ORGANIC", now = now)

        val secondTrack = importPlayableSample("Ночной берег", artist = likedAndPlayed)
        val thirdTrack = importPlayableSample("Мимо окон", artist = "Северный ветер")
        library.recordListening(null, LocalId.random(), secondTrack, 5_400_000, 5_400_000, false, "ORGANIC", now = now)
        library.recordListening(null, LocalId.random(), thirdTrack, 3_540_000, 3_600_000, false, "ORGANIC", now = now)
        val previousTrack = importPlayableSample("Сумерки", artist = previouslyPlayed)
        library.recordListening(null, LocalId.random(), previousTrack, 36_000_000, 36_000_000, false,
            "ORGANIC", now = monthStart - 1)
        importPlayableSample("Первая оттепель", artist = likedWithoutListening)
        importPlayableSample("Письма на север", artist = "Маяк")

        val likedArtistRoutes = listOf(likedAndPlayed, likedWithoutListening, "Маяк").associateWith { name ->
            val summary = catalog.search(artistScope(null), name, personal = true).first().single()
            val route = summary.key.artistId.value
            database.collectionPreferences().record(CollectionPreferenceEvent(
                owner = owner, kind = "artist", target = artistPreferenceTarget(summary),
                liked = true, route = route, label = name,
            ))
            route
        }
        val ranking = CoreProductRepository(database).mostListenedArtists(null, null, now, monthly = true).first()
        org.junit.Assert.assertEquals(listOf(mostPlayed, likedAndPlayed, "Северный ветер"), ranking.map { it.artistName })

        applicationNonSecretSettingsStore(context).mutate { it.copy(appLanguage = AppLanguage.Russian.storedValue) }
        val strings = localizedAppContext(context, AppLanguage.Russian)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        val overview = composeRule.onNodeWithTag("library-overview-list")
        val heading = hasTestTag("library-favorite-artists-open") and hasClickAction()
        overview.performScrollToNode(heading)
        val overviewRanking = hasAnyAncestor(hasTestTag("library-most-listened-artists"))
        composeRule.onNode(hasText(strings.getString(R.string.library_section_artists)) and overviewRanking)
            .assertDoesNotExist()
        saveUiScreenshot("library-favorite-artists-overview")
        composeRule.onNode(heading).performClick()

        val page = composeRule.onNodeWithTag("library-favorite-artists").assertIsDisplayed()
        val chart = hasAnyAncestor(hasTestTag("library-monthly-top-artists"))
        val chartLeader = composeRule.onNode(hasText(mostPlayed) and chart and hasClickAction())
        composeRule.waitUntil(10_000) { chartLeader.isDisplayed() }
        composeRule.onNode(hasText(previouslyPlayed) and chart).assertDoesNotExist()
        composeRule.onNode(hasText(likedWithoutListening) and chart).assertDoesNotExist()
        fun likedArtist(name: String) = hasTestTag("library-liked-artist-${likedArtistRoutes.getValue(name)}")
        for (name in likedArtistRoutes.keys) {
            page.performScrollToNode(likedArtist(name))
            composeRule.onNode(likedArtist(name) and hasText(name) and hasClickAction()).assertIsDisplayed()
        }
        composeRule.onNode(hasText(mostPlayed) and hasClickAction() and !chart).assertDoesNotExist()
        page.performScrollToIndex(0)
        saveUiScreenshot("library-favorite-artists-detail")

        page.performScrollToNode(likedArtist(likedAndPlayed))
        composeRule.onNode(likedArtist(likedAndPlayed)).performClick()
        composeRule.waitUntil(10_000) { composeRule.onNodeWithTag("artist-header").isDisplayed() }
        val like = hasTestTag("collection-like") and isSelected()
        composeRule.waitUntil(10_000) { composeRule.onNode(like).isDisplayed() }
        composeRule.onNode(like).performClick()
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(like).fetchSemanticsNodes().isEmpty() }
        androidx.test.espresso.Espresso.pressBack()
        page.assertIsDisplayed()
        composeRule.onNode(likedArtist(likedAndPlayed)).assertDoesNotExist()
        androidx.test.espresso.Espresso.pressBack()
        overview.assertIsDisplayed()
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun libraryOverviewSectionTilesShowCoversAndOpenTheirSections(): Unit = runBlocking {
        val showPortraits = InstrumentationRegistry.getArguments().getString("libraryPortraitPreview") == "true"
        val binding = if (showPortraits) ClientEventBinding(
            UserId("31111111-1111-4111-8111-111111111112"),
            DeviceId("41111111-1111-4111-8111-111111111112"),
            ServerProfileId("51111111-1111-4111-8111-111111111112"),
        ) else null
        val profile = binding?.serverProfileId?.value ?: "legacy-unscoped"
        val owner = binding?.userId?.value ?: profile
        val artists = if (showPortraits) listOf("Dua Lipa", "The Weeknd", "Billie Eilish", "Lorde")
            else listOf("Линия моря", "Созвездие", "Маяк", "Тёплый воздух")
        val titles = if (showPortraits) listOf("Levitating", "Blinding Lights", "ocean eyes", "Ribs")
            else listOf("На рассвете", "Ночной берег", "Сумерки", "Мимо окон")
        val database = AutPlayRuntime.database(context)
        val library = LibraryVerticalSliceRepository(database)
        val now = System.currentTimeMillis()
        val tracks = artists.zip(titles).mapIndexed { index, (artist, title) ->
            val track = importPlayableSample(title, binding = binding, artist = artist)
            seedSunsetArtwork(context, database, profile, track.value, warm = index % 2 == 0)
            library.setPlaybackPreference(binding, track, LocalId.random(), "LIKED", null, now + index)
            if (index < 3) {
                val duration = 7_200_000L - 1_800_000L * index
                library.recordListening(binding, LocalId.random(), track, duration, duration, false, "ORGANIC", now = now)
            }
            track.value
        }
        val albumArtist = artists.first()
        val extra = importPlayableSample("Hallucinate", binding = binding, artist = albumArtist)
        seedCollectionPages(context, database, profile, listOf(tracks.first(), extra.value),
            listOf(titles.first(), "Hallucinate"), artistNames = listOf(albumArtist))

        if (showPortraits) {
            val catalog = RoomArtistCatalogPort(database)
            val photoFiles = listOf("dua.jpg", "weeknd.jpg", "billie.jpg", "lorde.jpg")
            val cache = File(context.cacheDir, "sona-artist-portraits").apply { mkdirs() }
            for ((index, artist) in artists.withIndex()) {
                val summary = catalog.search(artistScope(profile), artist, personal = true).first()
                    .first { it.name == artist }
                val route = summary.key.artistId.value
                File(context.cacheDir, "library-preview-${photoFiles[index]}")
                    .copyTo(File(cache, "$profile-library-$route"), overwrite = true)
                if (index > 0) database.collectionPreferences().record(CollectionPreferenceEvent(
                    owner = owner, kind = "artist", target = artistPreferenceTarget(summary),
                    liked = true, route = route, label = artist,
                ))
            }
        }

        val strings = localizedAppContext(context, AppLanguage.Russian)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        val overview = composeRule.onNodeWithTag("library-overview-list")
        val tileGroup = hasTestTag("library-overview-sections")
        overview.performScrollToNode(tileGroup)
        val sections = listOf(LibrarySection.Tracks, LibrarySection.Albums, LibrarySection.Playlists)
        for (section in sections) {
            val artwork = composeRule.onNodeWithTag("library-section-artwork-$section", useUnmergedTree = true)
            composeRule.waitUntil(15_000) { artwork.isDisplayed() }
        }
        if (showPortraits) {
            val featured = hasAnyAncestor(hasTestTag("library-most-listened-artists"))
            composeRule.waitUntil(15_000) {
                artists.take(3).all { artist ->
                    composeRule.onNode(hasContentDescription(artist) and featured, useUnmergedTree = true).isDisplayed()
                }
            }
        }
        saveUiScreenshot("library-section-tiles")

        for (section in sections) {
            overview.performScrollToNode(hasTestTag("library-overview-$section"))
            composeRule.onNodeWithTag("library-overview-$section").performClick()
            composeRule.onNode(hasTestTag("library-tab-$section") and isSelected()).assertIsDisplayed()
            androidx.test.espresso.Espresso.pressBack()
            overview.assertIsDisplayed()
        }

        if (showPortraits) {
            overview.performScrollToNode(hasTestTag("library-favorite-artists-open"))
            composeRule.onNodeWithTag("library-favorite-artists-open").performClick()
            val top = hasAnyAncestor(hasTestTag("library-monthly-top-artists"))
            composeRule.waitUntil(15_000) {
                artists.take(3).all { composeRule.onNode(hasContentDescription(it) and top, useUnmergedTree = true).isDisplayed() } &&
                    artists.drop(1).all { composeRule.onNode(hasContentDescription(it) and !top, useUnmergedTree = true).isDisplayed() }
            }
            saveUiScreenshot("library-artists-with-portraits")
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun phoneImportAndUpgradeRecoverEmbeddedGenreAndMood() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val original = instrumentation.context.assets.open("metadata/metadata-fixture.mp3").use { it.readBytes() }
        fun sizeBytes(size: Int) = ByteArray(4) { i -> ((size shr (7 * (3 - i))) and 127).toByte() }
        fun frame(id: String, text: String): ByteArray {
            val value = byteArrayOf(3) + text.toByteArray(Charsets.UTF_8)
            return id.toByteArray(Charsets.US_ASCII) + sizeBytes(value.size) + byteArrayOf(0, 0) + value
        }
        val added = frame("TCON", "Дэткор\u0000Post-rock") + frame("TMOO", "Calm")
        val tagSize = (6..9).fold(0) { total, i -> total * 128 + original[i] }
        val tagged = original.copyOfRange(0, 6) + sizeBytes(tagSize + added.size) + added + original.copyOfRange(10, original.size)
        val resolver = context.contentResolver
        val uri = requireNotNull(resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, "autplay-genre-test-" + LocalId.random().value + ".mp3")
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }))
        waveSamples += uri
        resolver.openOutputStream(uri)!!.use { it.write(tagged) }
        resolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
        applicationNonSecretSettingsStore(context).update(NonSecretSettings(onboardingRevision = CURRENT_ONBOARDING_REVISION))
        val db = AutPlayRuntime.database(context)
        val audio = app.autplay.application.importing.PhoneMusicRepository(context).linkIntoLibrary(
            app.autplay.application.importing.PhoneMusicTrack(uri.toString(), "Tagged", "AutPlay", tagged.size.toLong(), "audio/mpeg"), null)
        val track = requireNotNull(db.localAudioDao().state(audio)).localUserTrackRefId
        val profile = "legacy-unscoped"
        val dao = db.trackMetadataDao()
        val current = requireNotNull(dao.get(profile, track))
        fun tags(payload: String) = app.autplay.application.recommendation.HomeWheelRanking.cardTags(payload)
        val expected = setOf("tag:deathcore", "tag:post rock", "calm")
        org.junit.Assert.assertEquals(expected, tags(current.payloadJson))
        val root = Json.parseToJsonElement(current.payloadJson).jsonObject
        val old = root.toMutableMap()
        for (field in listOf("fields", "local_fields", "provenance", "local_provenance")) {
            old[field] = JsonObject(root.getValue(field).jsonObject - setOf("genres", "moods"))
        }
        old["local_reader_version"] = JsonPrimitive(3)
        dao.upsert(current.copy(payloadJson = JsonObject(old).toString()))
        val repository = app.autplay.application.library.TrackMetadataRepository(context, db)
        repository.refreshLegacyTags(profile)
        val refreshed = requireNotNull(dao.get(profile, track))
        org.junit.Assert.assertEquals(expected, tags(refreshed.payloadJson))
        org.junit.Assert.assertEquals(current.artworkSha256, refreshed.artworkSha256)
        org.junit.Assert.assertTrue(dao.olderLocalTags(profile, "", 4, 10).isEmpty())
        org.junit.Assert.assertArrayEquals(tagged, resolver.openInputStream(uri)!!.use { it.readBytes() })
    }

    /** USB acceptance against private QA copies of an externally tagged collection. */
    @Test @SdkSuppress(minSdkVersion = 29)
    fun importedCollectionMatchesItsGenreInventory() = runBlocking {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("wheelCollectionAudit") == "true")
        val dir = java.io.File(context.cacheDir, "autoplay-update/qa-wheel-collection")
        val expected = Json.parseToJsonElement(java.io.File(dir, "inventory.json").readText()).jsonObject
        val files = requireNotNull(dir.listFiles { file -> file.extension == "mp3" }).sortedBy { it.name }
        org.junit.Assert.assertEquals(expected.getValue("files").jsonPrimitive.long, files.size.toLong())
        applicationNonSecretSettingsStore(context).update(NonSecretSettings(onboardingRevision = CURRENT_ONBOARDING_REVISION))
        val db = AutPlayRuntime.database(context)
        val phone = app.autplay.application.importing.PhoneMusicRepository(context)
        val ranking = app.autplay.application.recommendation.HomeWheelRanking
        val oldGroups = mutableMapOf<String, MutableSet<String>>()
        var tagged = 0
        for (file in files) {
            val resolver = context.contentResolver
            val uri = requireNotNull(resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, "autplay-genre-audit-" + file.name)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }))
            waveSamples += uri
            file.inputStream().use { input -> requireNotNull(resolver.openOutputStream(uri)).use(input::copyTo) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            val audio = phone.linkIntoLibrary(app.autplay.application.importing.PhoneMusicTrack(
                uri.toString(), file.nameWithoutExtension, "", file.length(), "audio/mpeg"), null)
            val ref = requireNotNull(db.localAudioDao().state(audio)).localUserTrackRefId
            val metadata = requireNotNull(db.trackMetadataDao().get("legacy-unscoped", ref)).decoded()
            val genres = metadata.genres()
            if (genres.isNotEmpty()) tagged++
            for (genre in genres) {
                val key = app.autplay.application.recommendation.WaveWheel.genre(genre) ?: continue
                oldGroups.getOrPut(key) { mutableSetOf() }.add(ref)
            }
        }
        org.junit.Assert.assertEquals(expected.getValue("tagged").jsonPrimitive.long, tagged.toLong())
        fun counts(key: String) = expected.getValue(key).jsonObject.mapValues { it.value.jsonPrimitive.long }
        org.junit.Assert.assertEquals(counts("legacy"), oldGroups.filterValues { it.size >= 2 }.mapValues { it.value.size.toLong() })
        val suggestions = ranking.suggestions(db, "legacy-unscoped", null)
        org.junit.Assert.assertEquals(counts("mixes"), suggestions.mixes.mapValues { it.value.trackIds.size.toLong() })
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun genreListensInfluenceTheNextWave() = verifyWheelHistory("genre")

    @Test @SdkSuppress(minSdkVersion = 29)
    fun moodListensInfluenceTheNextWave() = verifyWheelHistory("mood")

    @Test @SdkSuppress(minSdkVersion = 29)
    fun ordinaryListensInfluenceTheNextWave() = verifyWheelHistory("library")

    private fun verifyWheelHistory(surface: String) {
        val db = AutPlayRuntime.database(context)
        val profile = "legacy-unscoped"
        val tracks = listOf("Озеро", "Сосны", "Ручей", "Гора").mapIndexed { i, title ->
            importPlayableSample(title, artist = "Исполнитель $i", trackId = LocalId("00000000-0000-4000-8000-00000000000" + i)).value
        }
        val tagged = tracks.takeLast(2).toSet()
        runBlocking {
            for ((i, track) in tracks.withIndex()) {
                val fields = when {
                    track !in tagged -> """{"genres":["Jazz"]}"""
                    surface == "mood" -> if (i == 2) """{"moods":["спокойный"]}""" else """{"moods":["Calm"]}"""
                    i == 2 -> """{"genres":["дэткор"]}"""
                    else -> """{"genres":["Deathcore"]}"""
                }
                db.trackMetadataDao().upsert(TrackMetadataEntity(profile, track, 1,
                    """{"revision":1,"state":"READY","fields":$fields}""", null, 1))
            }
        }
        val repository = app.autplay.application.library.CoreProductRepository(db)
        fun generalWave() = runBlocking {
            val guard = requireNotNull(repository.ordinaryPlaybackReplacementGuard(null))
            val id = requireNotNull(PersonalWaveQueue(db).start(null, guard, online = false, stillActive = { true }) { _, _ ->
                error("Local comparison must not make a remote request")
            })
            db.queueDao().entries(id.value, 10).map { it.localUserTrackRefId }
        }
        val before = generalWave()
        org.junit.Assert.assertEquals(tracks.toSet(), before.toSet())
        scenario = ActivityScenario.launch(MainActivity::class.java)
        val strings = localizedAppContext(context, AppLanguage.Russian)
        if (surface == "library") {
            waitForNavigation(strings.getString(R.string.nav_library)).performClick()
            openLibraryOverviewSection("Tracks")
            val row = hasTestTag("library-track-" + tracks.last())
            scrollLibraryTo(row)
            composeRule.onNode(row).performClick()
        } else {
            val label = if (surface == "genre") "Deathcore" else strings.getString(R.string.home_wheel_calm)
            val matcher = hasText(label) and hasAnyAncestor(hasTestTag("home-wave-wheel"))
            composeRule.onNodeWithTag("home-product-list").performScrollToNode(hasTestTag("home-wave-wheel"))
            // The two available discs are adjacent. Select the neighbour, then play the centred disc.
            composeRule.waitUntil(10_000) { composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
            val selected = matcher and isSelected()
            if (composeRule.onAllNodes(selected).fetchSemanticsNodes().isEmpty()) composeRule.onNode(matcher).performClick()
            composeRule.waitUntil(10_000) { composeRule.onAllNodes(selected).fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNode(selected).performClick()
        }
        val token = androidx.media3.session.SessionToken(context, android.content.ComponentName(context, AutPlayPlaybackService::class.java))
        val controller = androidx.media3.session.MediaController.Builder(context, token)
            .buildAsync().get(5, java.util.concurrent.TimeUnit.SECONDS)
        fun awaitPlayed(previous: String? = null) {
            composeRule.waitUntil(12_000) {
                val state = PlaybackRuntimeState.state.value
                state.isPlaying && state.localUserTrackRefId in tagged && state.localUserTrackRefId != previous &&
                    composeRule.runOnUiThread {
                        controller.isPlaying && controller.currentMediaItem?.mediaId == state.queueEntryId &&
                            controller.currentPosition >= 1200
                    }
            }
        }
        try {
            awaitPlayed()
            val first = requireNotNull(PlaybackRuntimeState.state.value.localUserTrackRefId)
            if (surface != "library") {
                val id = requireNotNull(PlaybackRuntimeState.state.value.queueSnapshotId)
                org.junit.Assert.assertEquals(tagged, runBlocking { db.queueDao().entries(id, 10).map { it.localUserTrackRefId }.toSet() })
            }
            val player = ServicePlaybackSessionOwner(context)
            if (surface == "library") {
                val row = hasTestTag("library-track-" + tagged.single { it != first })
                scrollLibraryTo(row)
                composeRule.onNode(row).performClick()
            } else runBlocking { player.dispatch(PlaybackCommand.Next) }
            awaitPlayed(first)
            runBlocking { player.dispatch(PlaybackCommand.Stop) }
        } finally {
            composeRule.runOnUiThread { controller.release() }
        }
        composeRule.waitUntil(10_000) { !PlaybackRuntimeState.state.value.isPlaying &&
            runBlocking { db.historyDao().recentForProfile(profile, 5).first().size == 2 } }
        val events = runBlocking { db.historyDao().recentForProfile(profile, 5).first() }
        org.junit.Assert.assertEquals(tagged, events.map { it.localUserTrackRefId }.toSet())
        val origin = if (surface == "library") "ORGANIC" else "WAVE"
        runBlocking {
            for (event in events) {
                org.junit.Assert.assertTrue("Played milliseconds on " + surface + ": " + event.playedMs, event.playedMs > 0)
                org.junit.Assert.assertFalse(event.excludedFromTaste)
                val mutation = requireNotNull(db.journalDao().outbox(event.listeningEventId))
                org.junit.Assert.assertEquals("LISTENING_EVENT_RECORDED", mutation.eventType)
                val wire = Json.parseToJsonElement(mutation.payloadJson).jsonObject
                org.junit.Assert.assertEquals(origin, wire.getValue("event_origin").jsonPrimitive.content)
                org.junit.Assert.assertEquals(JsonNull, wire["recommendation"])
                org.junit.Assert.assertEquals(event.playedMs, wire.getValue("played_ms").jsonPrimitive.long)
                org.junit.Assert.assertEquals(false, wire.getValue("excluded_from_taste").jsonPrimitive.boolean)
            }
        }
        val after = generalWave()
        org.junit.Assert.assertEquals(before.filterNot(tagged::contains), after)
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun homeStartsLocalWaveAndContinuesSameQueueAfterPause() {
        val strings = localizedAppContext(context, AppLanguage.Russian)
        val title = "Ночной берег"
        val trackId = importPlayableSample(title, artist = "Линия моря", sample = "tone")
        runBlocking { seedSunsetArtwork(context, AutPlayRuntime.database(context), "legacy-unscoped", trackId.value) }
        scenario = ActivityScenario.launch(MainActivity::class.java)
        val start = hasTestTag("home-my-wave") and isEnabled()
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(start).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(start).performClick()
        composeRule.waitUntil(15_000) { PlaybackRuntimeState.state.value.isPlaying }
        val queueId = requireNotNull(PlaybackRuntimeState.state.value.queueSnapshotId)
        val hero = hasAnyAncestor(hasTestTag("home-playback-hero"))
        val pause = hasContentDescription(strings.getString(R.string.action_pause)) and hero
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(pause).fetchSemanticsNodes().isNotEmpty() }
        val rhythm = app.autplay.playback.HomePlaybackRhythm
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            composeRule.waitUntil(10_000) { rhythm.state.value.level > .08f }
        } else {
            composeRule.runOnIdle { org.junit.Assert.assertFalse(rhythm.isObserved) }
        }
        val unlockedAt = if (physicalPlaybackProbeEnabled()) physicalPlaybackLockCycle() else {
            requireNotNull(scenario).moveToState(Lifecycle.State.CREATED)
            composeRule.waitUntil(5_000) { !rhythm.isObserved }
            requireNotNull(scenario).moveToState(Lifecycle.State.RESUMED)
            null
        }
        val artist = hasTestTag("hero-open-artist") and hasClickAction()
        composeRule.onNode(pause and isEnabled()).assertIsDisplayed()
        composeRule.onNode(artist).assertIsDisplayed()
        val like = hasContentDescription(strings.getString(R.string.action_like)) and hero
        composeRule.onNode(like and isEnabled()).assertIsDisplayed()
        if (unlockedAt != null) recordPhysicalControlsReady("local", unlockedAt)
        composeRule.onNode(like and isEnabled()).performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(hasContentDescription(strings.getString(R.string.action_liked)) and hero and isSelected())
                .fetchSemanticsNodes().isNotEmpty()
        }
        org.junit.Assert.assertEquals(queueId, PlaybackRuntimeState.state.value.queueSnapshotId)
        saveUiScreenshot("home-artist-glow")
        composeRule.onNode(pause).performClick()
        composeRule.waitUntil(10_000) { !PlaybackRuntimeState.state.value.isPlaying }
        composeRule.waitUntil(10_000) { rhythm.state.value == app.autplay.playback.PlaybackPulse() }
        composeRule.onNodeWithTag("home-wave-wheel").assertIsDisplayed()
        composeRule.onNode(artist).assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("collection-details").assertExists()
        androidx.test.espresso.Espresso.pressBack()
        scenario?.close()
        runBlocking { stopPlaybackService() }
        scenario = ActivityScenario.launch(MainActivity::class.java)
        val titleArea = hasTestTag("home-track-title")
        val resumedSong = hasText(title) and (titleArea or hasAnyAncestor(titleArea))
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(resumedSong).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("home-product-list").performScrollToNode(resumedSong)
        composeRule.onNode(resumedSong).assertIsDisplayed()
        composeRule.onNodeWithTag("home-wave-wheel").assertIsDisplayed()
        composeRule.onNodeWithTag("persistent-mini-player").assertDoesNotExist()
        org.junit.Assert.assertFalse(PlaybackRuntimeState.state.value.isPlaying)
        saveUiScreenshot("home-review-ready")
        val play = hasContentDescription(strings.getString(R.string.action_play)) and hero and isEnabled()
        val resume = start or play
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(resume).fetchSemanticsNodes().size == 1 }
        composeRule.onNode(resume).performClick()
        composeRule.waitUntil(15_000) { PlaybackRuntimeState.state.value.isPlaying }
        composeRule.onNode(pause).assertIsDisplayed()
        composeRule.onNodeWithTag("home-track-carousel").assertIsDisplayed()
        composeRule.onNodeWithTag("persistent-mini-player").assertDoesNotExist()
        saveUiScreenshot("home-review-playing")
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        composeRule.onNodeWithTag("persistent-mini-player").assertIsDisplayed()
        saveUiScreenshot("home-review-mini")
        waitForNavigation(strings.getString(R.string.nav_home)).performClick()
        composeRule.onNodeWithTag("persistent-mini-player").assertDoesNotExist()
        org.junit.Assert.assertEquals(queueId, PlaybackRuntimeState.state.value.queueSnapshotId)
        org.junit.Assert.assertEquals(trackId.value, PlaybackRuntimeState.state.value.localUserTrackRefId)
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun physicalVaultStreamRecoversAfterLockAndRetainsHomeActions() = runBlocking {
        org.junit.Assume.assumeTrue(physicalPlaybackProbeEnabled())
        val fixture = app.autplay.playback.PlaybackServiceLifecycleTest.Fixture(1)
        val available = java.util.concurrent.atomic.AtomicBoolean(false)
        val firstOpen = java.util.concurrent.atomic.AtomicBoolean(true)
        val failures = java.util.concurrent.atomic.AtomicInteger()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val bytes = app.autplay.playback.fixtureBytes("physical-lock")
        try {
            fixture.vaultServer(object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                    if (request.getHeader("Authorization") != "Bearer " + "a".repeat(64)) {
                        return okhttp3.mockwebserver.MockResponse().setResponseCode(401)
                    }
                    if (request.method == "HEAD") return app.autplay.playback.audioResponse(request, bytes)
                    if (firstOpen.compareAndSet(true, false)) {
                        // The first GET advertises the complete range but drops its socket before the fifth second of audio.
                        return app.autplay.playback.audioResponse(request, bytes, maxBodyBytes = 128_000)
                            .throttleBody(32_768, 400, java.util.concurrent.TimeUnit.MILLISECONDS)
                            .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                    }
                    if (!available.get()) {
                        failures.incrementAndGet()
                        return okhttp3.mockwebserver.MockResponse().setResponseCode(503)
                    }
                    reads.incrementAndGet()
                    return app.autplay.playback.audioResponse(request, bytes)
                }
            })
            val settings = applicationNonSecretSettingsStore(context)
            val loopback = settings.settings.first()
            val binding = app.autplay.application.sync.ClientEventBinding(
                requireNotNull(loopback.activeUserId), requireNotNull(loopback.deviceId),
                requireNotNull(loopback.activeServerProfileId),
            )
            val title = "Physical Vault fixture"
            val track = LocalId.random()
            val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
            val temporaryAudio = "content://$testPackage.readable/audio/tone"
            LibraryVerticalSliceRepository(fixture.database).importUri(
                binding = binding, trackRefId = track, libraryEntryId = LocalId.random(),
                audioStateId = LocalId.random(), changeId = LocalId.random(), title = title, artist = "QA Vault Artist",
                inspection = ContentUriInspector(context.contentResolver).inspect(temporaryAudio),
                persistedPermission = false, now = System.currentTimeMillis(),
            )
            val dao = fixture.database.localAudioDao()
            val source = dao.statesForPlayback(track.value, 1).single()
            dao.upsertState(source.copy(
                contentUri = "content://$testPackage.missing/audio/${fixture.audioIds.single()}",
                serverAudioVariantId = fixture.audioIds.single(),
            ))
            settings.mutate { it.copy(
                appLanguage = AppLanguage.English.storedValue, onboardingRevision = CURRENT_ONBOARDING_REVISION,
                pendingPublicId = "activity_fixture",
            ) }
            scenario = ActivityScenario.launch(MainActivity::class.java)
            openLibrary()
            fixture.connect()
            val resolved = app.autplay.playback.AndroidPlaybackSourceResolver.production(context, fixture.database)
                .resolve(track, System.currentTimeMillis())
            val sourceType = (resolved as? app.autplay.playback.AndroidSourceResolution.Available)?.value?.source
            check(sourceType == app.autplay.playback.SelectedAudioSource.VAULT_STREAM) {
                "Expected authorized Vault source, got $sourceType / ${(resolved as? app.autplay.playback.AndroidSourceResolution.Unavailable)?.reason}"
            }
            val row = hasTestTag("library-track-${track.value}") and hasClickAction()
            scrollLibraryTo(row)
            composeRule.onNode(row).performSemanticsAction(SemanticsActions.OnClick)
            val queue = fixture.database.queueDao()
            try {
                composeRule.waitUntil(15_000) { runBlocking { queue.activeSnapshotOnce()?.currentEntryId != null } }
            } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
                val visibleText = composeRule.onAllNodes(
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true,
                ).fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                throw AssertionError("The Vault row did not start a queue. Visible labels: $visibleText", timeout)
            }
            composeRule.waitUntil(10_000) { !firstOpen.get() }
            waitForNavigation(defaultStrings.getString(R.string.nav_home)).performClick()
            composeRule.waitUntil(15_000) {
                PlaybackRuntimeState.state.value.isPlaying && PlaybackRuntimeState.state.value.localUserTrackRefId == track.value
            }
            // The seek is outside the first response and forces a ranged reopen of the same queue entry.
            fixture.main { requireNotNull(fixture.controller).seekTo(25_000) }
            composeRule.waitUntil(25_000) { failures.get() > 0 }
            val original = requireNotNull(queue.activeSnapshotOnce())
            android.util.Log.i("AutPlayLockProbe", "Vault queue, authorized audio and transport loss verified")
            val unlockedAt = if (InstrumentationRegistry.getArguments().getString("physicalVaultPreflight") == "true") {
                available.set(true)
                null
            } else physicalPlaybackLockCycle { available.set(true) }
            composeRule.waitUntil(15_000) {
                val current = PlaybackRuntimeState.state.value
                reads.get() > 0 && current.isPlaying && current.localUserTrackRefId == track.value
            }
            val hero = hasAnyAncestor(hasTestTag("home-playback-hero"))
            val pause = hasContentDescription(defaultStrings.getString(R.string.action_pause)) and hero and isEnabled()
            val artist = hasTestTag("hero-open-artist") and hasClickAction()
            composeRule.waitUntil(10_000) { composeRule.onAllNodes(pause).fetchSemanticsNodes().isNotEmpty() }
            val like = hasContentDescription(defaultStrings.getString(R.string.action_like)) and hero and isEnabled()
            composeRule.onNode(pause).assertIsDisplayed()
            composeRule.onNode(like).assertIsDisplayed()
            composeRule.onNode(artist).assertIsDisplayed()
            if (unlockedAt != null) recordPhysicalControlsReady("Vault", unlockedAt)
            composeRule.onNode(pause).performClick()
            composeRule.waitUntil(10_000) { !PlaybackRuntimeState.state.value.isPlaying }
            // Pausing switches from the playing hero to the home start panel for the same track.
            val pausedLike = hasContentDescription(defaultStrings.getString(R.string.action_like)) and
                hasAnyAncestor(hasTestTag("home-product-list")) and isEnabled()
            composeRule.waitUntil(10_000) { composeRule.onAllNodes(pausedLike).fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNode(pausedLike).assertIsDisplayed().performClick()
            composeRule.waitUntil(10_000) {
                runBlocking { fixture.database.libraryDao().preference(track.value)?.preference == "LIKED" }
            }
            composeRule.onNode(artist).assertIsDisplayed().performClick()
            composeRule.waitUntil(10_000) { composeRule.onAllNodesWithTag("artist-header").fetchSemanticsNodes().isNotEmpty() }
            val restored = requireNotNull(queue.activeSnapshotOnce())
            org.junit.Assert.assertEquals(original.queueSnapshotId, restored.queueSnapshotId)
            org.junit.Assert.assertEquals(original.currentEntryId, restored.currentEntryId)
        } finally {
            scenario?.close()
            scenario = null
            fixture.close()
        }
        Unit
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun rotatingDuringMyWaveKeepsThePlayingQueueAndListen() {
        val track = startLocalWave("Wave rotation fixture")
        composeRule.waitUntil(10_000) { PlaybackRuntimeState.state.value.listeningEventId != null }
        val original = PlaybackRuntimeState.state.value
        val activity = requireNotNull(scenario)
        try {
            activity.onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            composeRule.waitUntil(15_000) {
                var landscape = false
                activity.onActivity {
                    landscape = it.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                }
                landscape
            }
            composeRule.onNodeWithTag("home-playback-hero").assertIsDisplayed()
            val rotated = PlaybackRuntimeState.state.value
            org.junit.Assert.assertTrue(rotated.isPlaying)
            org.junit.Assert.assertEquals(track.value, rotated.localUserTrackRefId)
            org.junit.Assert.assertEquals(original.queueSnapshotId, rotated.queueSnapshotId)
            org.junit.Assert.assertEquals(original.listeningEventId, rotated.listeningEventId)
        } finally {
            activity.onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun miniPlayerControlsTheSameTrackAcrossNavigation() {
        val title = "Midnight Train Along the Coast and Beyond the Observatory"
        val trackId = startLocalWave(title)
        val queueId = requireNotNull(PlaybackRuntimeState.state.value.queueSnapshotId)
        val strings = localizedAppContext(context, AppLanguage.Russian)
        val mini = hasAnyAncestor(hasTestTag("persistent-mini-player"))
        val pause = hasContentDescription(strings.getString(R.string.action_pause)) and mini
        val play = hasContentDescription(strings.getString(R.string.action_play)) and mini
        composeRule.onNodeWithTag("persistent-mini-player").assertDoesNotExist()
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(pause and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        saveUiScreenshot("mini-player")
        composeRule.onNode(pause).performTouchInput { click() }
        composeRule.waitUntil(10_000) { !PlaybackRuntimeState.state.value.isPlaying }
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Tracks")
        composeRule.onNodeWithTag("library-product-list").assertIsDisplayed()
        val like = hasTestTag("mini-player-like")
        composeRule.onNode(like).performTouchInput { click() }
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(like and isSelected()).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("library-favorites").performClick()
        val libraryLike = hasTestTag("library-like-${trackId.value}") and isSelected()
        scrollLibraryTo(libraryLike)
        composeRule.onNode(libraryLike).assertIsDisplayed()
        composeRule.onNode(libraryLike).performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(strings.getString(R.string.library_favorites_empty)).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("library-favorites").performClick()
        scrollLibraryTo(hasTestTag("library-track-${trackId.value}"))
        composeRule.onNode(play).performTouchInput { click() }
        composeRule.waitUntil(10_000) { PlaybackRuntimeState.state.value.isPlaying }
        composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true).performTouchInput { click() }
        composeRule.onNodeWithTag("now-playing-panel").assertIsDisplayed()
        org.junit.Assert.assertTrue(PlaybackRuntimeState.state.value.isPlaying)
        org.junit.Assert.assertEquals(queueId, PlaybackRuntimeState.state.value.queueSnapshotId)
        org.junit.Assert.assertEquals(trackId.value, PlaybackRuntimeState.state.value.localUserTrackRefId)

        composeRule.onNodeWithContentDescription(strings.getString(R.string.player_collapse)).performClick()
        composeRule.onNodeWithTag("library-product-list").assertIsDisplayed()
        composeRule.onNodeWithTag("persistent-mini-player").performTouchInput {
            swipeDown(startY = centerY, endY = centerY + height * 1.35f, durationMillis = 350)
        }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("persistent-mini-player").fetchSemanticsNodes().isEmpty() &&
                !PlaybackRuntimeState.state.value.isPlaying
        }
        org.junit.Assert.assertEquals(queueId, PlaybackRuntimeState.state.value.queueSnapshotId)
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun miniPlayerSwipesThroughThePlayingAndPausedQueue() {
        val last = importPlayableSample("На рассвете").value
        val middle = importPlayableSample("Северный ветер").value
        val first = importPlayableSample("Ночной берег").value
        val strings = localizedAppContext(context, AppLanguage.Russian)
        val previous = strings.getString(R.string.player_previous_track)
        val next = strings.getString(R.string.player_next_track)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Tracks")
        val row = hasTestTag("library-track-$first")
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(row).performClick()
        val mini = composeRule.onNodeWithTag("persistent-mini-player")
        fun awaitTrack(id: String, title: String, playing: Boolean, vararg directions: String) {
            val titleInMini = hasText(title) and hasAnyAncestor(hasTestTag("persistent-mini-player"))
            composeRule.waitUntil(15_000) {
                val current = PlaybackRuntimeState.state.value
                val actions = composeRule.onAllNodesWithTag("persistent-mini-player").fetchSemanticsNodes()
                    .singleOrNull()?.config?.getOrNull(SemanticsActions.CustomActions).orEmpty()
                current.localUserTrackRefId == id && current.isPlaying == playing &&
                    actions.map { it.label }.toSet() == directions.toSet() &&
                    composeRule.onAllNodes(titleInMini, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        awaitTrack(first, "Ночной берег", true, next)
        val queue = requireNotNull(PlaybackRuntimeState.state.value.queueSnapshotId)
        mini.performTouchInput { swipeRight(startX = width * .25f, endX = width * .8f) }
        awaitTrack(first, "Ночной берег", true, next)
        saveUiScreenshot("mini-before-swipe")

        // Start over the pause button and release over the title.
        mini.performTouchInput { swipeLeft(startX = width * .95f, endX = width * .25f) }
        awaitTrack(middle, "Северный ветер", true, previous, next)
        saveUiScreenshot("mini-after-swipe")
        mini.performTouchInput { swipeRight() }
        awaitTrack(first, "Ночной берег", true, next)
        composeRule.onNodeWithContentDescription(strings.getString(R.string.action_pause)).performTouchInput { click() }
        awaitTrack(first, "Ночной берег", false, next)
        mini.performTouchInput { swipeLeft() }
        awaitTrack(middle, "Северный ветер", false, previous, next)
        mini.performTouchInput { swipeLeft() }
        awaitTrack(last, "На рассвете", false, previous)
        mini.performTouchInput { swipeLeft() }
        awaitTrack(last, "На рассвете", false, previous)
        composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true).performTouchInput { click() }
        composeRule.onNodeWithTag("now-playing-panel").assertIsDisplayed()
        composeRule.onNodeWithTag("player-repeat").performClick()
        composeRule.onNodeWithContentDescription(strings.getString(R.string.player_repeat_once)).performClick()
        composeRule.onNodeWithContentDescription(strings.getString(R.string.player_repeat_one)).assertIsDisplayed()
        runBlocking { ServicePlaybackSessionOwner(context).dispatch(PlaybackCommand.SetRepeatMode("ALL")) }
        val repeatAll = hasContentDescription(strings.getString(R.string.player_repeat_all))
        composeRule.waitUntil(5_000) { composeRule.onAllNodes(repeatAll).fetchSemanticsNodes().isNotEmpty() }
        val collapse = composeRule.onNodeWithContentDescription(strings.getString(R.string.player_collapse))
        collapse.performClick()
        awaitTrack(last, "На рассвете", false, previous, next)
        mini.performTouchInput { swipeLeft() }
        awaitTrack(first, "Ночной берег", false, previous, next)

        composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true).performTouchInput { click() }
        val shuffle = hasTestTag("player-shuffle")
        composeRule.onNode(shuffle).performClick()
        composeRule.waitUntil(5_000) { composeRule.onAllNodes(shuffle and isSelected()).fetchSemanticsNodes().isNotEmpty() }
        collapse.performClick()
        awaitTrack(first, "Ночной берег", false, previous, next)
        mini.performTouchInput { swipeLeft() }
        composeRule.waitUntil(10_000) { PlaybackRuntimeState.state.value.localUserTrackRefId in setOf(middle, last) }
        if (PlaybackRuntimeState.state.value.localUserTrackRefId == middle) {
            awaitTrack(middle, "Северный ветер", false, previous, next)
        } else {
            awaitTrack(last, "На рассвете", false, previous, next)
        }
        mini.performTouchInput { swipeRight() }
        awaitTrack(first, "Ночной берег", false, previous, next)
        org.junit.Assert.assertEquals(queue, PlaybackRuntimeState.state.value.queueSnapshotId)
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun nowPlayingFitsAndSecondaryActionsWorkDuringPlayback() {
        val trackId = startLocalWave("Midnight Train Along the Coast and Beyond the Observatory")
        val strings = localizedAppContext(context, AppLanguage.Russian)
        composeRule.onNodeWithContentDescription(strings.getString(R.string.home_hero_open_player)).performClick()
        val panel = composeRule.onNodeWithTag("now-playing-panel").getUnclippedBoundsInRoot()
        val cover = composeRule.onNodeWithTag("player-cover").getUnclippedBoundsInRoot()
        val seek = composeRule.onNodeWithContentDescription(strings.getString(R.string.player_seek_description))
        val transport = composeRule.onNodeWithTag("player-transport-controls").getUnclippedBoundsInRoot()
        val timeline = seek.getUnclippedBoundsInRoot()
        val scroll = composeRule.onNodeWithTag("now-playing-scroll").fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
        org.junit.Assert.assertEquals(0f, scroll.maxValue(), 0f)
        org.junit.Assert.assertTrue(panel.top <= cover.top && cover.bottom <= timeline.top &&
            timeline.bottom <= transport.top && transport.bottom <= panel.bottom)
        composeRule.onNodeWithTag("player-sleep-timer").assertIsDisplayed()
        composeRule.onNodeWithTag("player-recommendations").assertDoesNotExist()
        val like = hasContentDescription(strings.getString(R.string.action_like))
        composeRule.onNode(like).assertIsDisplayed().performTouchInput { click() }
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(like and isSelected()).fetchSemanticsNodes().isNotEmpty() }
        saveUiScreenshot("now-playing")
        composeRule.onNodeWithContentDescription(strings.getString(R.string.action_pause)).performTouchInput { click() }
        composeRule.waitUntil(10_000) { !PlaybackRuntimeState.state.value.isPlaying }
        seek.performTouchInput { click(Offset(width * 0.5f, centerY)) }
        composeRule.waitUntil(10_000) { PlaybackRuntimeState.state.value.positionMs in 15_000L..25_000L }
        composeRule.onNodeWithTag("player-open-queue").performTouchInput { click() }
        composeRule.onNodeWithTag("queue-editor").assertIsDisplayed()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        composeRule.onNodeWithTag("player-add-to-playlist").performTouchInput { click() }
        composeRule.onNodeWithText(strings.getString(R.string.playlist_select_target)).assertIsDisplayed()
        saveUiScreenshot("now-playing-playlists")
        val playlistName = "Hero Play"
        composeRule.onNodeWithText(strings.getString(R.string.playlist_create)).performClick()
        val nameField = hasSetTextAction() and hasText(strings.getString(R.string.playlist_name))
        composeRule.onNode(nameField).performTextInput(playlistName)
        val confirm = hasText(strings.getString(R.string.playlist_create_and_add)) and isEnabled()
        composeRule.onNode(confirm).performClick()
        composeRule.onNodeWithTag("now-playing-panel").assertIsDisplayed()
        val dao = AutPlayRuntime.database(context).playlistDao()
        composeRule.waitUntil(10_000) {
            runBlocking { dao.activePlaylists(20).first().any { it.name == playlistName } }
        }
        val saved = runBlocking {
            val playlist = dao.activePlaylists(20).first().single { it.name == playlistName }
            dao.activeEntries(playlist.localPlaylistId, 2).first().single().localUserTrackRefId
        }
        org.junit.Assert.assertEquals(trackId.value, saved)
        composeRule.onNodeWithTag("player-sleep-timer").performClick()
        composeRule.onNodeWithTag("sleep-timer-confirm").performClick()
        composeRule.waitUntil(10_000) { PlaybackRuntimeState.state.value.sleepTimerDeadlineElapsedRealtimeMs != null }
        composeRule.onNodeWithTag("player-sleep-timer").performClick()
        composeRule.onNodeWithText(strings.getString(R.string.player_sleep_timer_cancel)).performClick()
        composeRule.waitUntil(10_000) { PlaybackRuntimeState.state.value.sleepTimerDeadlineElapsedRealtimeMs == null }
        composeRule.onNodeWithContentDescription(strings.getString(R.string.action_play)).performTouchInput { click() }
        composeRule.waitUntil(10_000) { PlaybackRuntimeState.state.value.isPlaying }
        org.junit.Assert.assertEquals(trackId.value, PlaybackRuntimeState.state.value.localUserTrackRefId)
    }

    @androidx.annotation.RequiresApi(29)
    private fun importPlayableSample(
        title: String,
        binding: app.autplay.application.sync.ClientEventBinding? = null,
        artist: String = "AutPlay",
        sample: String? = null,
        trackId: LocalId = LocalId.random(),
    ): LocalId {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val resolver = context.contentResolver
        val metadata = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, "autplay-test-${trackId.value}.wav")
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val audio = requireNotNull(resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, metadata))
        waveSamples += audio
        val sampleName = if (physicalPlaybackProbeEnabled()) "physical-lock" else sample ?: "process-home"
        val fixture = Uri.parse("content://${instrumentation.context.packageName}.readable/audio/$sampleName")
        requireNotNull(resolver.openInputStream(fixture)).use { input ->
            requireNotNull(resolver.openOutputStream(audio)).use { output -> input.copyTo(output) }
        }
        resolver.update(audio, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
        val language = AppLanguage.Russian
        runBlocking {
            applicationNonSecretSettingsStore(context).update(NonSecretSettings(
                appLanguage = language.storedValue, onboardingRevision = CURRENT_ONBOARDING_REVISION, pendingPublicId = "activity_fixture",
                activeUserId = binding?.userId, activeServerProfileId = binding?.serverProfileId, deviceId = binding?.deviceId,
                serverBaseUrl = binding?.let { "https://offline.test" },
            ))
            LibraryVerticalSliceRepository(AutPlayRuntime.database(context)).importUri(
                binding = binding, trackRefId = trackId, libraryEntryId = LocalId.random(),
                audioStateId = LocalId.random(), changeId = LocalId.random(),
                title = title, artist = artist,
                inspection = ContentUriInspector(resolver).inspect(audio.toString()),
                persistedPermission = false, now = System.currentTimeMillis(),
            )
        }
        return trackId
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun heroQueueAndHistoryFocusTheLiveListenBeforeItIsFinalized() {
        startLocalWave("Live history test")
        val strings = localizedAppContext(context, AppLanguage.Russian)
        composeRule.waitUntil(10_000) { PlaybackRuntimeState.state.value.listeningEventId != null }
        val playing = PlaybackRuntimeState.state.value
        composeRule.onNodeWithContentDescription(strings.getString(R.string.home_hero_open_player)).performClick()
        // The service keeps publishing position while the player and modal are on screen.
        // Advance UI frames explicitly so the test can inspect the layout during playback.
        composeRule.mainClock.autoAdvance = false
        fun assertCentered(listTag: String, rowTag: String) {
            composeRule.waitUntil(10_000) {
                composeRule.mainClock.advanceTimeBy(64)
                val entry = composeRule.onNodeWithTag(rowTag)
                if (!entry.isDisplayed()) return@waitUntil false
                val list = composeRule.onNodeWithTag(listTag).getUnclippedBoundsInRoot()
                val row = entry.getUnclippedBoundsInRoot()
                kotlin.math.abs((list.top + list.bottom - row.top - row.bottom).value / 2) <= 2f
            }
            composeRule.onNodeWithTag(rowTag).assertIsDisplayed()
        }
        try {
            composeRule.waitUntil(10_000) {
                composeRule.mainClock.advanceTimeBy(64)
                composeRule.onAllNodesWithTag("player-open-queue").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("player-open-queue").performClick()
            composeRule.mainClock.advanceTimeBy(750)
            assertCentered("queue-list", "queue-entry-${playing.queueEntryId}")
            composeRule.onNodeWithText(strings.getString(R.string.nav_history)).performClick()
            assertCentered("history-list", "history-${playing.listeningEventId}")
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    private fun startLocalWave(title: String): LocalId {
        val trackId = importPlayableSample(title)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        val start = hasTestTag("home-my-wave") and isEnabled()
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(start).fetchSemanticsNodes().isNotEmpty() }
        saveUiScreenshot("home-wave-idle")
        composeRule.onNode(start).assertIsDisplayed().performClick()
        composeRule.waitUntil(20_000) { PlaybackRuntimeState.state.value.isPlaying }
        return trackId
    }

    @Test
    fun emptyLocalHomeShowsImportAndNoCollectionHeadings() {
        runBlocking {
            applicationNonSecretSettingsStore(context).update(NonSecretSettings(
                appLanguage = AppLanguage.Russian.storedValue, onboardingRevision = CURRENT_ONBOARDING_REVISION,
                pendingPublicId = "activity_fixture",
            ))
        }
        scenario = ActivityScenario.launch(MainActivity::class.java)
        composeRule.waitUntil(15_000) { composeRule.onAllNodesWithTag("home-add-first-track").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("home-add-first-track").assertIsDisplayed()
        val home = composeRule.onNodeWithTag("home-product-list").fetchSemanticsNode()
        val indexOf = home.config[SemanticsProperties.IndexForKey]
        org.junit.Assert.assertTrue(indexOf("home:new-releases") >= 0)
        for (key in listOf("home:recent-heading", "home:recommendations-heading",
                "home:playlists-heading", "home:offline-heading", "home:contexts-heading")) {
            org.junit.Assert.assertEquals(key, -1, indexOf(key))
        }
        saveUiScreenshot("home-empty")
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun homeWithoutRecommendationsOmitsAlbumsAndRecentRowPlaysLocalAudio() = runBlocking {
        val title = "Обратный путь"
        val trackId = importPlayableSample(title)
        val db = AutPlayRuntime.database(context)
        val recordingId = LocalId.random().value
        db.catalogProjectionDao().upsertRecordings(listOf(recording(recordingId, title)))
        db.libraryDao().upsertTrackRef(requireNotNull(db.libraryDao().trackRef(trackId.value)).copy(localRecordingId = recordingId))
        seedReleases(recordingId, listOf("Library album"))
        scenario = ActivityScenario.launch(MainActivity::class.java)
        composeRule.waitUntil(15_000) { composeRule.onAllNodesWithTag("home-product-list").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("home-product-list").performScrollToNode(hasTestTag("home-recent"))
        composeRule.onNodeWithTag("home-recent").assert(hasText(title)).assertIsDisplayed()
        composeRule.onNodeWithTag("home-release-strip").assertDoesNotExist()
        composeRule.onNodeWithTag("home-recent").performTouchInput { click() }
        composeRule.waitUntil(15_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == trackId.value }
        }
        composeRule.onNodeWithTag("now-playing-panel").assertIsDisplayed()
        Unit
    }

    @Test
    fun libraryRowRemainsVisibleAfterActivityRecreation() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        openLibrary()
        assertEmptyLibrary()
        runBlocking { seedLibraryTrack(PROFILE) }
        assertSingleTrackVisible()

        scenario?.recreate()

        openLibrary()
        assertSingleTrackVisible()
    }

    @Test
    fun previouslyLikedTrackWithoutMembershipAppearsInBothListsAndCanBeRemoved() = runBlocking {
        applicationNonSecretSettingsStore(context).update(
            NonSecretSettings(onboardingRevision = CURRENT_ONBOARDING_REVISION, pendingPublicId = "activity_fixture"),
        )
        seedLibraryTrack("legacy-unscoped")
        val database = AutPlayRuntime.database(context)
        val liked = LocalId.random()
        val sample = requireNotNull(database.libraryDao().trackRef(TRACK))
        database.libraryDao().upsertTrackRef(sample.copy(localUserTrackRefId = liked.value, rawTitle = "Liked in player"))
        LibraryVerticalSliceRepository(database).setPlaybackPreference(null, liked, LocalId.random(), "LIKED", null, 2)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        openLibrary()
        val row = hasTestTag("library-track-${liked.value}")
        scrollLibraryTo(row)
        composeRule.onNode(row).assert(hasText("Liked in player"))
        composeRule.onNodeWithTag("library-favorites").performClick()
        scrollLibraryTo(row)
        composeRule.onNodeWithTag("library-track-$TRACK").assertDoesNotExist()
        composeRule.onNodeWithTag("library-actions-${liked.value}").performClick()
        composeRule.onNodeWithText(defaultStrings.getString(R.string.action_remove)).performClick()
        scrollLibraryTo(hasText(defaultStrings.getString(R.string.library_favorites_empty)))
        composeRule.onNodeWithTag("library-favorites").performClick()
        assertSingleTrackVisible()
        composeRule.onNode(row).assertDoesNotExist()
        org.junit.Assert.assertEquals("NEUTRAL", database.libraryDao().preference(liked.value)?.preference)
    }

    @Test
    fun freshLaunchWithoutServerConfigurationPersistsStandaloneChangeAcrossRecreation() = runBlocking {
        applicationNonSecretSettingsStore(context).update(
            NonSecretSettings(
                onboardingRevision = CURRENT_ONBOARDING_REVISION,
                pendingPublicId = "activity_fixture",
            ),
        )
        scenario = ActivityScenario.launch(MainActivity::class.java)

        openLibrary()
        assertEmptyLibrary()
        seedLibraryTrack("legacy-unscoped")
        assertSingleTrackVisible()
        scenario?.recreate()
        openLibrary()
        assertSingleTrackVisible()
        Unit
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun libraryTrackTapCreatesTheExactQueueAndKeepsLibraryOpen() = runBlocking {
        val playable = importPlayableSample("Offline sample")
        applicationNonSecretSettingsStore(context).mutate { it.copy(appLanguage = AppLanguage.English.storedValue) }
        scenario = ActivityScenario.launch(MainActivity::class.java)
        openLibrary()
        tapLibraryTitle(playable.value, "Offline sample")

        composeRule.waitUntil(timeoutMillis = 10_000) {
            runBlocking {
                val dao = AutPlayRuntime.database(context).queueDao()
                val snapshot = dao.activeSnapshotOnce() ?: return@runBlocking false
                val entries = dao.entries(snapshot.queueSnapshotId, 10)
                entries.size == 1 && entries.single().localUserTrackRefId == playable.value &&
                    snapshot.currentEntryId == entries.single().queueEntryId
            }
        }
        composeRule.onNodeWithTag("library-product-list").assertIsDisplayed()
        composeRule.onNodeWithTag("library-track-${playable.value}").assertIsDisplayed()
        Unit
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun metadataOnlyTrackPreservesTheQueueAndDoesNotBlockMyWave() = runBlocking {
        val playable = importPlayableSample("Wave fixture")
        applicationNonSecretSettingsStore(context).mutate { it.copy(appLanguage = AppLanguage.English.storedValue) }
        seedLibraryTrack("legacy-unscoped")
        val queue = AutPlayRuntime.database(context).queueDao()
        val strings = defaultStrings
        val noAudio = strings.getString(R.string.player_source_unavailable)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        openLibrary()
        tapLibraryTitle(TRACK, "Offline sample")
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithText(noAudio).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText(noAudio).assertIsDisplayed()
        org.junit.Assert.assertNull(queue.activeSnapshotOnce())

        composeRule.onNodeWithText(strings.getString(R.string.action_dismiss_error)).performClick()
        waitForNavigation(strings.getString(R.string.nav_home)).performClick()
        val start = hasTestTag("home-my-wave") and isEnabled()
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(start).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(start).performClick()
        composeRule.waitUntil(20_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == playable.value }
        }
        val firstWave = requireNotNull(queue.activeSnapshotOnce()).queueSnapshotId
        openLibrary()
        tapLibraryTitle(playable.value, "Wave fixture")
        composeRule.waitUntil(15_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.queueSnapshotId != firstWave }
        }
        val selected = requireNotNull(queue.activeSnapshotOnce())
        org.junit.Assert.assertEquals("LIBRARY", selected.queueType)
        tapLibraryTitle(TRACK, "Offline sample")
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithText(noAudio).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText(noAudio).assertIsDisplayed()
        org.junit.Assert.assertEquals(selected.queueSnapshotId, queue.activeSnapshotOnce()?.queueSnapshotId)
        org.junit.Assert.assertEquals(playable.value, PlaybackRuntimeState.state.value.localUserTrackRefId)
        composeRule.onNodeWithText(strings.getString(R.string.action_dismiss_error)).performClick()
        waitForNavigation(strings.getString(R.string.nav_home)).performClick()
        composeRule.onNodeWithTag("home-product-list").performScrollToNode(start)
        composeRule.onNode(start).performClick()
        composeRule.waitUntil(20_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.queueSnapshotId != selected.queueSnapshotId }
        }
        val replacement = requireNotNull(queue.activeSnapshotOnce())
        org.junit.Assert.assertTrue(app.autplay.application.recommendation.PersonalWaveSession.isPersonalQueue(replacement.sourceContextId))
    }

    private fun tapLibraryTitle(trackId: String, title: String) {
        val row = hasTestTag("library-track-$trackId")
        scrollLibraryTo(row)
        // The middle of a compact library row can be a secondary action.
        composeRule.onNode(hasText(title) and hasAnyAncestor(row), useUnmergedTree = true)
            .performTouchInput { click() }
    }

    @Test
    fun settingsDownloadsOpensDownloadsAndRestoresThatRoute() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        openLibrary()
        composeRule.onNodeWithTag("open-profile-settings").performClick()
        composeRule.onNodeWithTag("settings-row-downloads").performScrollTo().assertIsDisplayed().performClick()
        assertDownloadsRoute()

        scenario?.recreate()

        assertDownloadsRoute()
    }

    @Test
    fun libraryBrowsesAlbumAndPlaylistGridsWithPersistentShortcuts(): Unit = runBlocking {
        val language = AppLanguage.Russian
        applicationNonSecretSettingsStore(context).mutate { it.copy(appLanguage = language.storedValue) }
        val strings = localizedAppContext(context, language)
        val database = AutPlayRuntime.database(context)
        val recordingId = LocalId.random().value
        database.catalogProjectionDao().upsertRecordings(listOf(recording(recordingId, "Offline sample")))
        seedLibraryTrack(PROFILE, recordingId)
        val artwork = "a".repeat(64)
        val metadata = """{"revision":1,"state":"READY","artwork_sha256":"$artwork"}"""
        database.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, TRACK, 1, metadata, artwork, 1))
        val albums = seedReleases(recordingId, listOf("Northern Lights", "After the Rain", "Night Train"))
        val playlists = listOf("Morning Walk", "Evening Drive", "On Repeat").mapIndexed { i, title ->
            val id = LocalId.random().value
            database.playlistDao().upsertPlaylist(PlaylistEntity(id, null, title, null, "PRIVATE", "MANUAL", null, null,
                "LOCAL_ONLY", null, 0, 1, i.toLong(), null, PROFILE))
            if (i != 0) database.playlistDao().upsertEntry(PlaylistEntryEntity(LocalId.random().value, null,
                id, TRACK, "A", "A", null, 1, "LOCAL_ONLY", null, 0, null, PROFILE))
            id to title
        }.reversed()
        val playlistCovers = database.playlistDao().libraryPlaylists(PROFILE, 10).first()
        org.junit.Assert.assertEquals(TRACK, playlistCovers.first().artworkTrackId)
        org.junit.Assert.assertNull(playlistCovers.last().artworkTrackId)
        org.junit.Assert.assertTrue(database.catalogProjectionDao().releasesForProfile(PROFILE, 10).first().all { it.artworkTrackId == TRACK })
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Tracks")
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithTag("library-track-$TRACK").fetchSemanticsNodes().isNotEmpty() }
        saveUiScreenshot("library-tracks")
        composeRule.onNodeWithTag("library-sort").performClick()
        composeRule.onNodeWithTag("library-sort-Title").performClick()
        composeRule.onNodeWithTag("library-sort").performClick()
        composeRule.onNodeWithTag("library-sort-Title").assert(isSelected())
        androidx.test.espresso.Espresso.pressBack()
        composeRule.onNodeWithTag("library-favorites").performClick()
        composeRule.onNodeWithText(strings.getString(R.string.library_favorites_empty)).assertIsDisplayed()
        composeRule.onNodeWithTag("library-favorites").performClick()
        composeRule.onNodeWithTag("library-track-$TRACK").assertIsDisplayed()
        for ((section, prefix, entries) in listOf(
            Triple("Albums", "library-album:", albums), Triple("Playlists", "library-playlist:", playlists),
        )) {
            composeRule.onNodeWithTag("library-sections").performScrollToNode(hasTestTag("library-tab-$section"))
            composeRule.onNodeWithTag("library-tab-$section").performClick()
            val cards = entries.map { composeRule.onNodeWithTag(prefix + it.first) }
            composeRule.waitUntil(10_000) { composeRule.onAllNodesWithTag(prefix + entries[0].first).fetchSemanticsNodes().isNotEmpty() }
            val grid = composeRule.onNodeWithTag("library-product-list")
            grid.performScrollToNode(hasTestTag(prefix + entries[0].first))
            val first = cards[0].getUnclippedBoundsInRoot()
            val second = cards[1].getUnclippedBoundsInRoot()
            org.junit.Assert.assertEquals(first.top, second.top)
            org.junit.Assert.assertTrue(first.right <= second.left)
            grid.performScrollToNode(hasTestTag(prefix + entries[2].first))
            cards[2].assertIsDisplayed()
            org.junit.Assert.assertEquals(first.left, cards[2].getUnclippedBoundsInRoot().left)
            composeRule.onNodeWithTag("library-downloads").assertDoesNotExist()
            composeRule.onNodeWithTag("library-import").assertIsDisplayed()
            saveUiScreenshot(if (section == "Albums") "library-albums" else "library-playlists")
            grid.performScrollToNode(hasTestTag(prefix + entries[1].first))
            cards[1].assertIsDisplayed().performTouchInput { click() }
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("library-product-list").fetchSemanticsNodes().isEmpty() &&
                    composeRule.onAllNodesWithText(entries[1].second).fetchSemanticsNodes().isNotEmpty()
            }
            androidx.test.espresso.Espresso.pressBack()
            composeRule.onNodeWithTag("library-product-list").assertIsDisplayed()
        }
        composeRule.onNodeWithTag("unified-search-query").performTextInput("Morning")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithText("Morning Walk").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText("Morning Walk").performClick()
        composeRule.onNodeWithTag("collection-details").assertIsDisplayed()
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Tracks")
        composeRule.onNodeWithTag("library-tab-Tracks").assert(isSelected())
        composeRule.onNodeWithTag("library-track-$TRACK").assertIsDisplayed()
        composeRule.onNodeWithTag("library-favorites").performClick()
        composeRule.onNodeWithTag("unified-search-query").performTextInput("unmatched")
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Tracks")
        composeRule.onNodeWithTag("library-track-$TRACK").assertIsDisplayed()
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun searchShowsReadableLocalAudioAndStartsTheSelectedTrack() {
        val track = importPlayableSample("Тихий свет")
        val strings = localizedAppContext(context, AppLanguage.Russian)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        composeRule.onNodeWithTag("unified-search-query").performTextInput("Тихий")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        val tag = "local-result-${track.value}"
        val offline = hasTestTag(tag) and hasText(strings.getString(R.string.search_source_phone_offline))
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(offline).fetchSemanticsNodes().isNotEmpty() }
        saveUiScreenshot("search-phone")
        // A lost file and a restored file update an already open result without resubmitting the query.
        val audio = AutPlayRuntime.database(context).localAudioDao()
        val original = runBlocking { audio.statesForPlayback(track.value, 1).single() }
        runBlocking { audio.upsertState(original.copy(status = "MISSING")) }
        val metadata = hasTestTag(tag) and hasText(strings.getString(R.string.search_source_library_metadata))
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(metadata).fetchSemanticsNodes().isNotEmpty() }
        runBlocking { audio.upsertState(original) }
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(offline).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(offline).performClick()
        composeRule.waitUntil(15_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == track.value }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun jointArtistPickerOpensAbovePlayerAndQueueWithoutChangingPlayback() = runBlocking {
        val binding = app.autplay.application.sync.ClientEventBinding(
            UserId(LocalId.random().value), DeviceId(LocalId.random().value), ServerProfileId(PROFILE))
        val artists = listOf("SVRGN", "RAGETRAIN")
        val titles = listOf("BASS PESADÃO", "Second recording")
        val tracks = titles.map { importPlayableSample(it, binding, artists.joinToString(" & ")).value }
        val db = AutPlayRuntime.database(context)
        val fixture = seedCollectionPages(context, db, PROFILE, tracks, titles, artists)
        val credentials = app.autplay.data.security.AndroidKeystoreCredentialStore(context)
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                    val response = okhttp3.mockwebserver.MockResponse()
                    if (request.requestUrl?.encodedPath != "/api/v1/online-playback") return response.setResponseCode(404)
                    return response.setBody("""{"state":"granted","lease_id":"fixture","lease_ms":60000}""")
                }
            }
            server.start()
            credentials.write(binding.serverProfileId, app.autplay.data.security.SessionCredentialEnvelopeCodec.encode(
                app.autplay.data.security.SessionCredentialEnvelope("fixture", null, 0)))
            try {
                applicationNonSecretSettingsStore(context).mutate { it.copy(serverBaseUrl = server.url("/").toString().trimEnd('/')) }
                val strings = localizedAppContext(context, AppLanguage.Russian)
                scenario = ActivityScenario.launch(MainActivity::class.java)
                fun tap(tag: String) {
                    composeRule.waitUntil(15_000) { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
                    composeRule.onNodeWithTag(tag).performClick()
                }
                fun assertPicker() {
                    val row = hasTestTag("player-artist-${fixture.artistIds[1]}") and hasAnyAncestor(isDialog())
                    composeRule.waitUntil(10_000) { composeRule.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
                    composeRule.onNode(row).assertIsDisplayed()
                    composeRule.onNodeWithTag("player-artist-${fixture.artistIds[0]}").assertIsDisplayed()
                }
                waitForNavigation(strings.getString(R.string.nav_library)).performClick()
                openLibraryOverviewSection("Tracks")
                tap("library-track-${tracks[0]}")
                composeRule.waitUntil(15_000) { PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == tracks[0] } }
                val queue = requireNotNull(db.queueDao().activeSnapshotOnce())
                tap("mini-player-open-artists")
                assertPicker()
                androidx.test.espresso.Espresso.pressBack()
                composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true).performTouchInput {
                    click(Offset(10f, center.y))
                }
                tap("player-open-artist")
                assertPicker()
                androidx.test.espresso.Espresso.pressBack()
                tap("player-open-queue")
                tap("queue-open-artists")
                assertPicker()
                saveUiScreenshot("joint-artists-over-queue")
                androidx.test.espresso.Espresso.pressBack()
                tap("queue-open-artists")
                assertPicker()
                tap("player-artist-${fixture.artistIds[1]}")
                val heading = hasText("RAGETRAIN") and isHeading()
                composeRule.waitUntil(15_000) { composeRule.onAllNodes(heading).fetchSemanticsNodes().isNotEmpty() }
                composeRule.onNode(heading).assertIsDisplayed()
                composeRule.onNodeWithTag("player-artist-picker").assertDoesNotExist()
                val after = requireNotNull(db.queueDao().activeSnapshotOnce())
                org.junit.Assert.assertEquals(queue.queueSnapshotId, after.queueSnapshotId)
                org.junit.Assert.assertEquals(queue.currentEntryId, after.currentEntryId)
                org.junit.Assert.assertTrue(PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == tracks[0] })
            } finally {
                credentials.clear(binding.serverProfileId)
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun artistHeroPlaysRankedDiscographyAndNamesTheQueueOnHome() = runBlocking {
        val artist = "Ice Nine Kills"
        val binding = app.autplay.application.sync.ClientEventBinding(UserId(LocalId.random().value),
            DeviceId(LocalId.random().value), ServerProfileId(PROFILE))
        val names = listOf("Second track", "First track")
        val tracks = names.map { importPlayableSample(it, binding, artist).value }
        val db = AutPlayRuntime.database(context)
        val pages = seedCollectionPages(context, db, PROFILE, tracks, names, listOf(artist))
        val artistId = pages.artistIds.single()
        // The second song has more personal listens, but the first has the higher catalogue rank.
        val rank = """{"artist_mbid":"${LocalId.random().value}","counts":{"${pages.recordings[0]}":100,"${pages.recordings[1]}":10}}"""
        db.catalogProjectionDao().putCatalogPage(app.autplay.data.local.entity.CatalogPage(PROFILE,
            "ranking-v2:${binding.userId.value}:$artistId", rank, System.currentTimeMillis()))
        val strings = localizedAppContext(context, AppLanguage.Russian)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Albums")
        val tile = hasTestTag("library-album:${pages.album}")
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(tile).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(tile).performClick()
        val artistLink = hasTestTag("collection-open-artist")
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(artistLink).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(artistLink).performClick()
        val play = hasTestTag("collection-listen") and isEnabled()
        composeRule.waitUntil(15_000) { composeRule.onAllNodesWithTag("artist-header").fetchSemanticsNodes().isNotEmpty() &&
            composeRule.onAllNodes(play).fetchSemanticsNodes().isNotEmpty() }
        val like = hasTestTag("collection-like")
        composeRule.onNode(like).performClick()
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(like and isSelected()).fetchSemanticsNodes().isNotEmpty() }
        saveUiScreenshot("artist-hero")
        composeRule.onNode(play).performClick()
        composeRule.waitUntil(15_000) { PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == tracks[0] } }
        val snapshot = requireNotNull(db.queueDao().activeSnapshotOnce())
        org.junit.Assert.assertEquals(tracks, db.queueDao().entries(snapshot.queueSnapshotId, 10).map { it.localUserTrackRefId })
        waitForNavigation(strings.getString(R.string.nav_home)).performClick()
        val heading = hasText(artist) and hasAnyAncestor(hasTestTag("home-playback-hero"))
        composeRule.onNode(heading).assertIsDisplayed()
        composeRule.onNodeWithText(strings.getString(R.string.artist_popular_playing, artist)).assertIsDisplayed()
        composeRule.onNodeWithTag("home-close-wave").assertIsDisplayed()
        saveUiScreenshot("artist-home")
        composeRule.onNode(heading).performClick()
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithTag("artist-header").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(like and isSelected()).assertIsDisplayed()
        waitForNavigation(strings.getString(R.string.nav_home)).performClick()
        composeRule.onNodeWithTag("home-close-wave").performClick()
        composeRule.waitUntil(15_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.queueSnapshotId != snapshot.queueSnapshotId } &&
                composeRule.onAllNodesWithText(strings.getString(R.string.home_my_wave)).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("home-close-wave").assertDoesNotExist()
        Unit
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun shufflePlaylistPlaysAllOccurrencesAndPreservesSavedOrder(): Unit = runBlocking {
        val names = listOf("Перед поездкой", "В дороге")
        val tracks = names.map { importPlayableSample(it).value }
        val db = AutPlayRuntime.database(context)
        val pages = seedCollectionPages(context, db, "legacy-unscoped", tracks, names)
        val strings = localizedAppContext(context, AppLanguage.Russian)
        val savedOrder = db.playlistDao().activeEntryList(pages.playlist, 10)
        val savedTracks = savedOrder.map { it.localUserTrackRefId }
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Playlists")
        val tile = "library-playlist:${pages.playlist}"
        composeRule.waitUntil(15_000) { composeRule.onAllNodesWithTag(tile).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag(tile).performClick()
        composeRule.waitUntil(15_000) { composeRule.onAllNodesWithTag("playlist-shuffle").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("playlist-shuffle").performClick()
        composeRule.waitUntil(15_000) {
            PlaybackRuntimeState.state.value.isPlaying &&
                runBlocking { db.queueDao().activeSnapshotOnce()?.sourceContextId == pages.playlist }
        }
        val snapshot = requireNotNull(db.queueDao().activeSnapshotOnce())
        val entries = db.queueDao().entries(snapshot.queueSnapshotId, 10)
        val queuedTracks = entries.map { it.localUserTrackRefId }
        org.junit.Assert.assertNotEquals(savedTracks, queuedTracks)
        org.junit.Assert.assertEquals(savedTracks.groupingBy { it }.eachCount(), queuedTracks.groupingBy { it }.eachCount())
        org.junit.Assert.assertEquals(entries[0].queueEntryId, snapshot.currentEntryId)

        val owner = ServicePlaybackSessionOwner(context)
        owner.dispatch(PlaybackCommand.Next)
        composeRule.waitUntil(10_000) { PlaybackRuntimeState.state.value.queueEntryId == entries[1].queueEntryId }
        owner.dispatch(PlaybackCommand.Previous)
        composeRule.waitUntil(10_000) { PlaybackRuntimeState.state.value.queueEntryId == entries[0].queueEntryId }
        org.junit.Assert.assertEquals(savedOrder, db.playlistDao().activeEntryList(pages.playlist, 10))
        composeRule.onNodeWithTag("collection-details").assertIsDisplayed()
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun nowPlayingOpensAlbumAndSelectingAnotherTrackStaysInAlbum(): Unit = runBlocking {
        val names = listOf("Перед рассветом", "После рассвета")
        val tracks = names.map { importPlayableSample(it).value }
        val db = AutPlayRuntime.database(context)
        val pages = seedCollectionPages(context, db, "legacy-unscoped", tracks, names, seedPlaylist = false)
        val repository = app.autplay.application.library.CoreProductRepository(db)
        val identity = requireNotNull(repository.albumTrackIdentity(tracks[1], null))
        org.junit.Assert.assertEquals(pages.album, repository.releaseForPlaybackTrack(identity, null, null)?.localReleaseId)
        val strings = localizedAppContext(context, AppLanguage.Russian)
        val active = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
            strings.getString(R.string.album_current_track))
        fun awaitPlaying(index: Int) = composeRule.waitUntil(15_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == tracks[index] }
        }
        fun awaitTag(tag: String) = composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        val firstTag = "album-track-${pages.albumEntries.first()}"
        val secondTag = "album-track-${pages.albumEntries.last()}"
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Albums")
        val albumTag = "library-album:${pages.album}"
        awaitTag(albumTag)
        composeRule.onNodeWithTag(albumTag).performClick()
        awaitTag(secondTag)
        composeRule.onNodeWithTag(secondTag).performClick()
        awaitPlaying(1)
        val originalQueue = requireNotNull(PlaybackRuntimeState.state.value.queueSnapshotId)
        composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true).performTouchInput { click() }
        awaitTag("player-track-title")
        composeRule.onNodeWithTag("player-track-title").performClick()
        awaitTag(secondTag)
        composeRule.onNodeWithTag(secondTag).assert(active)
        org.junit.Assert.assertEquals(originalQueue, PlaybackRuntimeState.state.value.queueSnapshotId)

        val first = composeRule.onNodeWithTag(firstTag)
        composeRule.onNodeWithTag("collection-details").performScrollToNode(hasTestTag(firstTag))
        first.performClick()
        awaitPlaying(0)
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(hasTestTag(firstTag) and active).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("collection-details").assertIsDisplayed()
        composeRule.onNodeWithTag("now-playing-panel").assertDoesNotExist()
        org.junit.Assert.assertEquals(pages.album, db.queueDao().activeSnapshotOnce()?.sourceContextId)
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun albumArtistAndPlaylistUseExactTracksAndCollectionQueues() = runBlocking {
        val binding = app.autplay.application.sync.ClientEventBinding(UserId(LocalId.random().value),
            DeviceId(LocalId.random().value), ServerProfileId(LocalId.random().value))
        val names = listOf("Обратный путь", "Тихий свет")
        val tracks = names.map { importPlayableSample(it, binding).value }
        val db = AutPlayRuntime.database(context)
        val pages = seedCollectionPages(context, db, binding.serverProfileId.value, tracks, names)
        val credentials = app.autplay.data.security.AndroidKeystoreCredentialStore(context)
        okhttp3.mockwebserver.MockWebServer().use { server ->
            // Catalog credits are server-scoped. This fixture uses Sona's legacy response for the online lease.
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                    okhttp3.mockwebserver.MockResponse().setResponseCode(404)
            }
            server.start()
            credentials.write(binding.serverProfileId, app.autplay.data.security.SessionCredentialEnvelopeCodec.encode(
                app.autplay.data.security.SessionCredentialEnvelope("collection-fixture", null, 0),
            ))
            try {
                applicationNonSecretSettingsStore(context).mutate { it.copy(serverBaseUrl = server.url("/").toString().trimEnd('/')) }
                verifyCollectionQueues(db, pages, tracks)
            } finally {
                credentials.clear(binding.serverProfileId)
            }
        }
    }

    private suspend fun verifyCollectionQueues(db: AutPlayDatabase, pages: CollectionPageFixture, tracks: List<String>) {
        val strings = localizedAppContext(context, AppLanguage.Russian)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        fun tag(name: String) = composeRule.onNodeWithTag(name)
        fun awaitTag(name: String) = composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithTag(name).fetchSemanticsNodes().isNotEmpty()
        }
        fun openTile(tab: String, tile: String) {
            val overview = composeRule.onNodeWithTag("library-overview-list")
            if (overview.isDisplayed()) openLibraryOverviewSection(tab) else {
                tag("library-sections").performScrollToNode(hasTestTag("library-tab-$tab"))
                tag("library-tab-$tab").performClick()
            }
            awaitTag(tile)
            tag(tile).performClick()
            awaitTag("collection-listen")
        }
        fun checkCover(node: String = "collection-artwork") {
            composeRule.waitUntil(10_000) {
                val pixels = tag(node).captureToImage().toPixelMap()
                val side = minOf(pixels.width, pixels.height)
                val sun = pixels[pixels.width / 2, side / 2]
                val sea = pixels[pixels.width / 2, side * 9 / 10]
                sun.red > .9f && sun.green > .55f && sun.blue < .5f && sea.blue > sea.red
            }
        }
        fun back() = androidx.test.espresso.Espresso.pressBack()
        suspend fun checkQueue(expected: List<String>, index: Int, matchesContext: (String?) -> Boolean) {
            try {
                composeRule.waitUntil(15_000) {
                    PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == expected[index] } &&
                        runBlocking { matchesContext(db.queueDao().activeSnapshotOnce()?.sourceContextId) }
                }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                val playback = PlaybackRuntimeState.state.value
                val snapshot = db.queueDao().activeSnapshotOnce()
                val commandError = composeRule.onAllNodesWithTag("command-error").fetchSemanticsNodes().isNotEmpty()
                throw AssertionError(
                    "Queue type=${snapshot?.queueType}, active=${snapshot != null}, " +
                        "matching context=${matchesContext(snapshot?.sourceContextId)}, " +
                        "matching track=${playback.localUserTrackRefId == expected[index]}, playing=${playback.isPlaying}, " +
                        "prepared=${playback.isPrepared}, source error=${playback.unavailableReason}, " +
                        "online error=${PlaybackRuntimeState.online.value.error}, command error=$commandError",
                    failure,
                )
            }
            val snapshot = requireNotNull(db.queueDao().activeSnapshotOnce())
            val entries = db.queueDao().entries(snapshot.queueSnapshotId, 20)
            org.junit.Assert.assertEquals(expected, entries.map { it.localUserTrackRefId })
            org.junit.Assert.assertEquals(entries[index].queueEntryId, snapshot.currentEntryId)
        }
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openTile("Albums", "library-album:${pages.album}")
        tag("collection-artwork").assertIsDisplayed()
        tag("album-track-${pages.albumEntries[1]}").assertIsDisplayed()
        checkCover()
        saveUiScreenshot("detail-album")
        tag("collection-open-artist").performClick()
        awaitTag("artist-header")
        tag("collection-details").performScrollToNode(hasTestTag("artist-album-${pages.serverAlbum}"))
        checkCover("artist-album-${pages.serverAlbum}")
        back()
        awaitTag("collection-listen")
        tag("collection-listen").performClick()
        checkQueue(tracks, 0) { context ->
            app.autplay.application.recommendation.PersonalWaveSession.albumOf(context) ==
                app.autplay.application.recommendation.AlbumWave("Ночной берег", "AutPlay")
        }
        tag("album-track-${pages.albumEntries[1]}").performClick()
        checkQueue(tracks, 1) { it == pages.album }
        composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true).performTouchInput { click() }
        awaitTag("player-open-artist")
        tag("player-open-artist").performClick()
        awaitTag("artist-header")
        val artistTrack = "artist-track-${pages.recordings[1]}"
        tag("collection-details").performScrollToNode(hasTestTag("artist-track-preview"))
        tag("artist-track-preview").performScrollToNode(hasTestTag(artistTrack))
        composeRule.waitUntil(10_000) { tag(artistTrack).isDisplayed() }
        saveUiScreenshot("detail-artist")
        tag("collection-details").performScrollToNode(hasText(strings.getString(R.string.detail_artist_popular)))
        composeRule.onNodeWithText(strings.getString(R.string.detail_artist_popular)).assertIsDisplayed()
        tag("collection-details").performScrollToNode(hasTestTag("artist-album-${pages.serverAlbum}"))
        tag("artist-album-${pages.serverAlbum}").performClick()
        awaitTag("collection-listen")
        back()
        awaitTag("collection-details")
        tag("collection-details").performScrollToNode(hasTestTag("artist-album-${pages.serverAlbum}"))
        back()
        awaitTag("player-open-artist")
        back()
        awaitTag("collection-listen")
        back()
        openTile("Playlists", "library-playlist:${pages.playlist}")
        tag("playlist-entry-${pages.playlistEntries.last()}").assertIsDisplayed()
        checkCover()
        saveUiScreenshot("detail-playlist")
        tag("collection-listen").performClick()
        val sequence = listOf(tracks[0], tracks[1], tracks[0])
        checkQueue(sequence, 0) { it == pages.playlist }
        tag("playlist-entry-${pages.playlistEntries.last()}").performClick()
        composeRule.waitUntil(10_000) {
            runBlocking {
                val current = db.queueDao().activeSnapshotOnce() ?: return@runBlocking false
                db.queueDao().entries(current.queueSnapshotId, 10).lastOrNull()?.queueEntryId == current.currentEntryId
            }
        }
        checkQueue(sequence, 2) { it == pages.playlist }
        tag("playlist-actions").performClick()
        tag("playlist-toggle-edit").performClick()
        composeRule.onNodeWithContentDescription(strings.getString(R.string.playlist_rename)).assertIsDisplayed()
        tag("playlist-toggle-edit").performClick()
        tag("playlist-entry-${pages.playlistEntries.last()}").assertIsDisplayed()
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun seekThenSwipeKeepsPlayingTrackArtworkTitleAndRhythmTogether() {
        val warm = importPlayableSample("Warm coast", artist = "Second artist", sample = "pulsed-tone")
        val cool = importPlayableSample("Cold coast", artist = "First artist", sample = "tone")
        verifySeekAndSwipe(warm, cool, "legacy-unscoped")
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun streamedSeekAndSwipeKeepsCoverAndSpectrumWithThePlayingTrack() = runBlocking {
        val fixture = app.autplay.playback.PlaybackServiceLifecycleTest.Fixture(2)
        val binding = fixture.binding()
        val warm = importPlayableSample("Warm coast", binding, "Second artist")
        val cool = importPlayableSample("Cold coast", binding, "First artist")
        val samples = fixture.audioIds.zip(listOf("pulsed-tone", "tone")).associate { (id, name) ->
            id to app.autplay.playback.fixtureBytes(name)
        }
        val reads = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        try {
            fixture.vaultServer(object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                    if (request.getHeader("Authorization") != "Bearer " + "a".repeat(64)) {
                        return okhttp3.mockwebserver.MockResponse().setResponseCode(401)
                    }
                    val id = request.requestUrl?.pathSegments?.last()
                    val pcm = samples[id] ?: return okhttp3.mockwebserver.MockResponse().setResponseCode(404)
                    if (request.method == "GET") reads.add(requireNotNull(id))
                    return app.autplay.playback.audioResponse(request, pcm)
                        .throttleBody(16_384, 260, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
            })
            applicationNonSecretSettingsStore(context).mutate { it.copy(
                appLanguage = AppLanguage.Russian.storedValue, onboardingRevision = CURRENT_ONBOARDING_REVISION,
                pendingPublicId = "activity_fixture",
            ) }
            val dao = fixture.database.localAudioDao()
            val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
            listOf(warm, cool).zip(fixture.audioIds).forEach { (track, variant) ->
                val source = dao.statesForPlayback(track.value, 1).single()
                dao.upsertState(source.copy(contentUri = "content://$testPackage.missing/audio/$variant",
                    serverAudioVariantId = variant))
            }
            verifySeekAndSwipe(warm, cool, binding.serverProfileId.value)
            org.junit.Assert.assertEquals(samples.keys, reads)
        } finally {
            scenario?.close()
            scenario = null
            fixture.close()
        }
    }

    private fun verifySeekAndSwipe(warm: LocalId, cool: LocalId, profile: String) {
        val db = AutPlayRuntime.database(context)
        runBlocking {
            seedSunsetArtwork(context, db, profile, cool.value)
            seedSunsetArtwork(context, db, profile, warm.value, warm = true)
        }
        val strings = localizedAppContext(context, AppLanguage.Russian)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Tracks")
        val row = hasTestTag("library-track-${cool.value}")
        scrollLibraryTo(row)
        composeRule.onNode(row).performClick()
        fun awaitAudio(track: LocalId) = composeRule.waitUntil(10_000) {
            PlaybackRuntimeState.state.value.let { it.localUserTrackRefId == track.value && it.isPlaying }
        }
        awaitAudio(cool)
        waitForNavigation(strings.getString(R.string.nav_home)).performClick()
        val title = composeRule.onNodeWithTag("home-track-title")
        val cover = composeRule.onNodeWithTag("home-current-artwork", useUnmergedTree = true)
        val rhythm = app.autplay.playback.HomePlaybackRhythm
        fun checkHome(name: String, warmCover: Boolean) {
            val titleArea = hasTestTag("home-track-title")
            val song = hasText(name) and (titleArea or hasAnyAncestor(titleArea))
            composeRule.waitUntil("Home title should show $name", 10_000) {
                composeRule.onAllNodes(song, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("hero-open-artist").assert(hasText(if (warmCover) "Second artist" else "First artist"))
            composeRule.waitUntil("Home artwork should show $name", 10_000) {
                val pixels = cover.captureToImage().toPixelMap()
                val color = pixels[pixels.width / 2, pixels.height / 6]
                if (warmCover) color.red - color.blue > .25f else color.blue - color.red > .1f
            }
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                val phase = rhythm.state.value.phase
                composeRule.waitUntil("Audio should advance the rings for $name", 5_000) {
                    rhythm.state.value.let {
                        val correctBand = if (warmCover) it.bass > .3f && it.mid < .08f else it.mid > .3f && it.bass < .08f
                        correctBand && it.phase != phase
                    }
                }
                // Sample only the illuminated lower arc, outside the cover.
                val hero = composeRule.onNodeWithTag("home-artwork-ring", useUnmergedTree = true)
                val before = hero.captureToImage().toPixelMap()
                composeRule.waitUntil("Ring pixels should move while $name plays", 5_000) {
                    val after = hero.captureToImage().toPixelMap()
                    (before.width / 3 until before.width * 2 / 3 step 2).any { x ->
                        (before.height * 4 / 5 until before.height * 19 / 20 step 2).any { y ->
                            before[x, y] != after[x, y]
                        }
                    }
                }
            }
        }
        checkHome("Cold coast", false)
        repeat(2) { pass ->
            val toWarm = pass == 0
            if (toWarm) {
                title.performTouchInput { click(Offset(width * .36f, centerY)) }
            } else {
                cover.performTouchInput { click() }
                composeRule.onNodeWithContentDescription(strings.getString(R.string.player_seek_description))
                    .performTouchInput { click(Offset(width * .4f, centerY)) }
                composeRule.onNodeWithContentDescription(strings.getString(R.string.player_collapse)).performClick()
            }
            composeRule.waitUntil("Seek should reach the audio service", 10_000) {
                PlaybackRuntimeState.state.value.let { it.positionMs >= 10_000 && it.isPlaying }
            }
            checkHome(if (toWarm) "Cold coast" else "Warm coast", !toWarm)
            composeRule.onNodeWithTag("home-track-carousel").performTouchInput {
                if (toWarm) swipeLeft() else swipeRight()
            }
            awaitAudio(if (toWarm) warm else cool)
            val name = if (toWarm) "Warm coast" else "Cold coast"
            val notifications = context.getSystemService(android.app.NotificationManager::class.java)
            composeRule.waitUntil("Media notification should show $name", 10_000) {
                notifications.activeNotifications.any { item ->
                    item.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == name
                }
            }
            checkHome(name, toWarm)
            if (toWarm && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                // Let the visual fade settle within both halves of the pulsed recording.
                for (count in listOf(app.autplay.ui.MinCoverRings, app.autplay.ui.MaxCoverRings)) {
                    var since = 0L
                    composeRule.waitUntil("Playing audio should sustain $count rings", 6_000) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        val level = rhythm.state.value.level
                        val actual = (0 until app.autplay.ui.MaxCoverRings).count {
                            app.autplay.ui.coverRingOpacity(it, level) >= .99f
                        }
                        if (actual != count || !PlaybackRuntimeState.state.value.isPlaying) since = 0L
                        else if (since == 0L) since = now
                        since > 0 && now - since > 520
                    }
                    saveUiScreenshot("m52-cover-$count-rings")
                }
            }
            waitForNavigation(strings.getString(R.string.nav_library)).performClick()
            composeRule.waitUntil("Library should release the visualizer", 5_000) { !rhythm.isObserved }
            val mini = hasText(name) and hasAnyAncestor(hasTestTag("persistent-mini-player"))
            composeRule.onNode(mini, useUnmergedTree = true).assertIsDisplayed()
            composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true).performTouchInput { click() }
            composeRule.onNode(hasText(name) and hasAnyAncestor(hasTestTag("now-playing-panel")),
                useUnmergedTree = true).assertIsDisplayed()
            composeRule.waitUntil("Full player should keep the Home visualizer stopped", 5_000) { !rhythm.isObserved }
            composeRule.onNodeWithText(strings.getString(R.string.player_buffering)).assertDoesNotExist()
            composeRule.onNodeWithContentDescription(strings.getString(R.string.player_collapse)).performClick()
            if (pass == 1) {
                composeRule.onNodeWithTag("persistent-mini-player").performTouchInput { swipeLeft() }
                awaitAudio(warm)
                composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true).performTouchInput { click() }
                composeRule.onNodeWithContentDescription(strings.getString(R.string.player_seek_description))
                    .performTouchInput { click(Offset(width * .36f, centerY)) }
                composeRule.waitUntil("Seek on the other screen should advance the audio", 10_000) {
                    PlaybackRuntimeState.state.value.let { it.localUserTrackRefId == warm.value && it.positionMs > 10_000 && it.isPlaying }
                }
                org.junit.Assert.assertFalse(rhythm.isObserved)
                composeRule.onNodeWithContentDescription(strings.getString(R.string.player_collapse)).performClick()
            }
            waitForNavigation(strings.getString(R.string.nav_home)).performClick()
            if (pass == 1) {
                checkHome("Warm coast", true)
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    val token = androidx.media3.session.SessionToken(context,
                        android.content.ComponentName(context, AutPlayPlaybackService::class.java))
                    val controller = androidx.media3.session.MediaController.Builder(context, token)
                        .buildAsync().get(5, java.util.concurrent.TimeUnit.SECONDS)
                    try {
                        // The service checkpoint may be 15 seconds old. Compare to the live Media3 clock.
                        composeRule.waitUntil("Ring phase should match the new track position after reopening Home", 5_000) {
                            val turn = 2 * kotlin.math.PI
                            val position = composeRule.runOnUiThread { controller.currentPosition }
                            val expected = position * .00022 % turn
                            val difference = kotlin.math.abs(rhythm.state.value.phase - expected)
                            minOf(difference, turn - difference) < .35
                        }
                    } finally { composeRule.runOnUiThread { controller.release() } }
                }
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun playerBackdropFollowsArtworkAndThemeDuringPlayback() = runBlocking {
        // The library queue is newest first. All three entries play real local audio.
        val noCover = importPlayableSample("Тишина").value
        val warm = importPlayableSample("Вечерний свет").value
        val cool = importPlayableSample("Ночной берег").value
        val db = AutPlayRuntime.database(context)
        seedSunsetArtwork(context, db, "legacy-unscoped", cool)
        seedSunsetArtwork(context, db, "legacy-unscoped", warm, warm = true)
        val settings = applicationNonSecretSettingsStore(context)
        val strings = localizedAppContext(context, AppLanguage.Russian)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Tracks")
        val row = hasTestTag("library-track-$cool")
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(row).performClick()
        fun awaitPlayback(id: String) = composeRule.waitUntil(15_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == id }
        }
        awaitPlayback(cool)
        composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true).performTouchInput { click() }
        val panel = composeRule.onNodeWithTag("now-playing-panel")
        val next = composeRule.onNodeWithContentDescription(strings.getString(R.string.action_next))
        fun checkBackdrop(light: Boolean, label: String, matches: (Color) -> Boolean) {
            panel.assertIsDisplayed()
            var header = Color.Transparent
            var footer = Color.Transparent
            composeRule.waitUntil(10_000) {
                val pixels = panel.captureToImage().toPixelMap()
                header = pixels[2, 2]
                footer = pixels[2, pixels.height - 3]
                matches(header) && (if (light) footer.luminance() > .65f else footer.luminance() < .15f)
            }
            fun contrast(foreground: Color, background: Color): Float {
                val a = foreground.luminance() + .05f
                val b = background.luminance() + .05f
                return maxOf(a, b) / minOf(a, b)
            }
            val scheme = autPlayAndroidColorScheme(!light, AutPlayAccent.Coral)
            org.junit.Assert.assertTrue("$label header: $header", contrast(scheme.onSurface, header) >= 4.5f)
            org.junit.Assert.assertTrue("$label controls: $footer", contrast(scheme.onSurfaceVariant, footer) >= 4.5f)
            composeRule.onNodeWithTag("player-transport-controls").assertIsDisplayed()
            composeRule.onNodeWithContentDescription(strings.getString(R.string.player_seek_description)).assertIsDisplayed()
            saveUiScreenshot(label)
        }
        checkBackdrop(false, "player-cool-dark") { it.blue - it.red > .08f }
        next.performClick()
        awaitPlayback(warm)
        checkBackdrop(false, "player-warm-dark") { it.red - it.blue > .18f }
        settings.mutate { it.copy(appearanceMode = "LIGHT") }
        checkBackdrop(true, "player-warm-light") { it.red - it.blue > .1f }
        next.performClick()
        awaitPlayback(noCover)
        checkBackdrop(true, "player-no-cover") { it == autPlayAndroidColorScheme(false, AutPlayAccent.Coral).background }
        Unit
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun fullscreenArtworkOpensAndReturnsDuringPlayback() {
        val withoutArt = importPlayableSample("После заката").value
        val withArt = importPlayableSample("Ночной берег").value
        runBlocking { seedSunsetArtwork(context, AutPlayRuntime.database(context), "legacy-unscoped", withArt) }
        val strings = localizedAppContext(context, AppLanguage.Russian)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Tracks")
        val row = hasTestTag("library-track-$withArt")
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(row).performClick()
        composeRule.waitUntil(15_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == withArt }
        }
        val queue = PlaybackRuntimeState.state.value.queueSnapshotId
        composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true).performTouchInput { click() }
        val cover = composeRule.onNodeWithTag("player-cover")
        composeRule.waitUntil(10_000) {
            val pixels = cover.captureToImage().toPixelMap()
            val sun = pixels[pixels.width / 2, pixels.height / 2]
            sun.red > .9f && sun.green in 0.5f..0.8f
        }
        saveUiScreenshot("artwork-player")
        cover.performTouchInput { click() }
        val viewer = composeRule.onNodeWithTag("fullscreen-artwork")
        val image = composeRule.onNodeWithTag("fullscreen-artwork-image")
        viewer.assertIsDisplayed()
        image.assert(hasContentDescription("Ночной берег"))
        val screen = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        try {
            val frame = viewer.fetchSemanticsNode().boundsInRoot
            val art = image.fetchSemanticsNode().boundsInRoot
            org.junit.Assert.assertEquals(screen.width.toFloat(), frame.width, 1f)
            org.junit.Assert.assertEquals(screen.height.toFloat(), frame.height, 1f)
            org.junit.Assert.assertEquals(minOf(frame.width, frame.height), art.width, 1f)
            org.junit.Assert.assertEquals(art.width, art.height, 1f)
            org.junit.Assert.assertEquals(frame.center.y, art.center.y, 1f)
        } finally { screen.recycle() }
        val session = androidx.media3.session.SessionToken(context, android.content.ComponentName(context, AutPlayPlaybackService::class.java))
        val controller = androidx.media3.session.MediaController.Builder(context, session)
            .buildAsync().get(5, java.util.concurrent.TimeUnit.SECONDS)
        try {
            val start = composeRule.runOnUiThread { controller.currentPosition }
            composeRule.waitUntil(5_000) {
                composeRule.runOnUiThread { controller.isPlaying && controller.currentPosition >= start + 250 }
            }
        } finally { composeRule.runOnUiThread { controller.release() } }
        saveUiScreenshot("artwork-fullscreen")

        androidx.test.espresso.Espresso.pressBack()
        viewer.assertDoesNotExist()
        composeRule.onNodeWithTag("now-playing-panel").assertIsDisplayed()
        org.junit.Assert.assertTrue(PlaybackRuntimeState.state.value.isPlaying)
        org.junit.Assert.assertEquals(withArt, PlaybackRuntimeState.state.value.localUserTrackRefId)
        composeRule.onNodeWithContentDescription(strings.getString(R.string.action_pause)).performClick()
        composeRule.waitUntil(5_000) { !PlaybackRuntimeState.state.value.isPlaying }
        cover.performTouchInput { click() }
        viewer.assertIsDisplayed()
        // A media command can change the song while its artwork is being viewed.
        runBlocking { ServicePlaybackSessionOwner(context).dispatch(PlaybackCommand.Next) }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(hasTestTag("fullscreen-artwork-image") and hasContentDescription("После заката"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        image.performTouchInput { click() }
        viewer.assertDoesNotExist()
        cover.assertIsDisplayed()
        org.junit.Assert.assertEquals(withoutArt, PlaybackRuntimeState.state.value.localUserTrackRefId)
        org.junit.Assert.assertFalse(PlaybackRuntimeState.state.value.isPlaying)
        org.junit.Assert.assertEquals(queue, PlaybackRuntimeState.state.value.queueSnapshotId)
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun myWaveToFullscreenArtworkAcrossMusicScreens() = runBlocking {
        val binding = app.autplay.application.sync.ClientEventBinding(UserId(LocalId.random().value),
            DeviceId(LocalId.random().value), ServerProfileId(PROFILE))
        val titles = listOf("Обратный путь", "Тихий свет")
        val tracks = titles.map { importPlayableSample(it, binding).value }
        val db = AutPlayRuntime.database(context)
        val pages = seedCollectionPages(context, db, PROFILE, tracks, titles)
        tracks.forEach { db.refreshTrackSearch(it) }
        val strings = localizedAppContext(context, AppLanguage.Russian)

        fun node(tag: String) = composeRule.onNodeWithTag(tag)
        fun shown(tag: String) = node(tag).also {
            composeRule.waitUntil(15_000) { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            it.assertIsDisplayed()
        }
        fun awaitTrack(id: String) = composeRule.waitUntil(15_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == id }
        }
        fun back() = androidx.test.espresso.Espresso.pressBack()

        scenario = ActivityScenario.launch(MainActivity::class.java)
        val wave = hasTestTag("home-my-wave") and isEnabled()
        composeRule.waitUntil(15_000) { composeRule.onAllNodes(wave).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(wave).performClick()
        composeRule.waitUntil(20_000) {
            PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId in tracks }
        }
        val waveQueue = requireNotNull(PlaybackRuntimeState.state.value.queueSnapshotId)
        node("persistent-mini-player").assertDoesNotExist()
        saveUiScreenshot("journey-wave")
        val home = node("home-product-list")
        home.performScrollToNode(hasTestTag("home-recent"))
        composeRule.onAllNodesWithTag("home-recent")[0].assertIsDisplayed()
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Albums")
        shown("library-album:${pages.album}").performClick()
        shown("album-track-${pages.albumEntries.last()}")
        shown("collection-open-artist").performClick()
        shown("artist-track-${pages.recordings.last()}")
        shown("artist-album-${pages.serverAlbum}")
        back()
        shown("collection-listen")
        back()

        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        shown("unified-search-query").performTextInput("Тихий")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        val result = shown("local-result-${tracks.last()}")
        result.assert(hasText(strings.getString(R.string.search_source_phone_offline)))
        org.junit.Assert.assertEquals(waveQueue, PlaybackRuntimeState.state.value.queueSnapshotId)
        result.performClick()
        awaitTrack(tracks.last())

        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Tracks")
        shown("library-track-${tracks.last()}")
        shown("library-favorites")
        shown("library-sort")
        shown("library-add")
        shown("library-sections").performScrollToNode(hasTestTag("library-tab-Playlists"))
        node("library-tab-Playlists").performClick()
        shown("library-playlist:${pages.playlist}").performClick()
        shown("collection-listen").performClick()
        awaitTrack(tracks.first())
        val playlistQueue = requireNotNull(db.queueDao().activeSnapshotOnce())
        org.junit.Assert.assertEquals(pages.playlist, playlistQueue.sourceContextId)
        val mini = shown("persistent-mini-player")
        mini.performTouchInput { swipeLeft() }
        awaitTrack(tracks.last())
        mini.performTouchInput { swipeRight() }
        awaitTrack(tracks.first())
        mini.performTouchInput { swipeLeft() }
        awaitTrack(tracks.last())
        composeRule.onNodeWithTag("mini-player-track", useUnmergedTree = true).performTouchInput { click() }

        val panel = shown("now-playing-panel")
        val scroll = node("now-playing-scroll").fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        org.junit.Assert.assertEquals(0f, scroll.maxValue(), 0f)
        shown("player-transport-controls")
        shown("player-open-queue").performClick()
        shown("queue-editor")
        back()
        shown("player-sleep-timer")
        shown("player-add-to-playlist").performClick()
        composeRule.onNodeWithText(strings.getString(R.string.playlist_select_target)).assertIsDisplayed()
        back()
        composeRule.waitUntil(10_000) {
            val color = panel.captureToImage().toPixelMap()[2, 2]
            color.blue - color.red > .08f
        }
        saveUiScreenshot("journey-player")
        shown("player-cover").performTouchInput { click() }
        val image = shown("fullscreen-artwork-image").assert(hasContentDescription(titles.last()))
        val pixels = image.captureToImage().toPixelMap()
        val sun = pixels[pixels.width / 2, pixels.height / 2]
        org.junit.Assert.assertTrue(sun.red > .9f && sun.green in 0.5f..0.8f)
        saveUiScreenshot("journey-fullscreen")
        back()
        shown("now-playing-panel")
        awaitTrack(tracks.last())
        org.junit.Assert.assertEquals(playlistQueue.queueSnapshotId, PlaybackRuntimeState.state.value.queueSnapshotId)
    }

    @Test
    fun completedLocalSearchRestoresResultsAfterActivityRecreation() = runBlocking {
        seedLibraryTrack(PROFILE)
        AutPlayRuntime.database(context).refreshTrackSearch(TRACK)
        scenario = ActivityScenario.launch(MainActivity::class.java)

        waitForNavigation(defaultStrings.getString(R.string.nav_library)).performClick()
        composeRule.onNodeWithTag("unified-search-query").performTextInput("Offline sample")
        val row = hasTestTag("local-result-$TRACK") and hasText("Offline sample")
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }

        scenario?.recreate()

        composeRule.waitUntil(10_000) { composeRule.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("unified-search-query").assertTextContains("Offline sample")
        Unit
    }

    @Test
    fun importScreenExplainsAmbiguousCandidatesAndAppliesManualAccept() = runBlocking {
        val database = AutPlayDatabase.open(context)
        val repository = LocalImportReviewRepository(database)
        database.catalogProjectionDao().upsertRecordings(listOf(recording("71111111-1111-4111-8111-111111111111", "Studio"), recording("72111111-1111-4111-8111-111111111111", "Live")))
        val job = repository.createOrResume(
            CreateLocalImportCommand(
                serverProfileId = "51111111-1111-4111-8111-111111111111",
                adapterId = "ui-fixture",
                adapterVersion = "1",
                envelopeVersion = 1,
                inputSha256 = "c".repeat(64),
                rows = listOf(ImportRowInput("row:0", 0, "Ambiguous", "Artist", rawProvenanceJson = "{\"schema_version\":1}")),
                nowMs = 1,
            ),
        )
        val entry = repository.entriesOnce(job.importJobId).single()
        repository.recordShadowEvaluation(
            RecordShadowEvaluationCommand(
                importEntryId = entry.importEntryId,
                idempotencyKey = "ui-eval",
                resolverState = ImportResolverState.REVIEW_REQUIRED,
                evidenceMode = "METADATA_ONLY",
                matcherVersion = "ui-shadow/1",
                explanationJson = "{\"schema_version\":1,\"reason_code\":\"VERSION_CONFLICT\"}",
                candidates = listOf(candidate("71111111-1111-4111-8111-111111111111", 1, "Studio"), candidate("72111111-1111-4111-8111-111111111111", 2, "Live")),
                nowMs = 2,
            ),
        )
        database.close()

        scenario = ActivityScenario.launch(MainActivity::class.java)
        openLibrary()
        composeRule.onNodeWithTag("library-tab-Review").assertDoesNotExist()
        waitForNavigation(defaultStrings.getString(R.string.nav_home)).performClick()
        val openReview = hasText(defaultStrings.getString(R.string.home_problems_open)) and hasClickAction()
        composeRule.onNodeWithTag("home-product-list").performScrollToNode(openReview)
        composeRule.onNode(openReview).performClick()
        composeRule.onNodeWithTag("library-product-list").assertDoesNotExist()
        val importSummary = defaultStrings.getString(R.string.import_summary, 1)
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(importSummary).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(importSummary).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(defaultStrings.getString(R.string.import_review_item)).performScrollTo().performClick()
        val conflict = defaultStrings.getString(R.string.import_candidate_conflict)
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(conflict).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithText(conflict)[0]
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(defaultStrings.getString(R.string.import_accept_candidate, 1)).performScrollTo().performClick()
        val resolvedSummary = defaultStrings.getString(R.string.import_review_summary, 0, 1, 0, 0)
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(resolvedSummary).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun profileSettingsShareOneEntryAndReturnToTheirSource() = runBlocking {
        val language = AppLanguage.Russian
        applicationNonSecretSettingsStore(context).update(NonSecretSettings(
            onboardingRevision = CURRENT_ONBOARDING_REVISION,
            pendingPublicId = "meloman",
            appLanguage = language.storedValue,
        ))
        val strings = localizedAppContext(context, language)
        fun back() = composeRule.onNodeWithContentDescription(strings.getString(R.string.action_back)).performClick()
        fun row(route: String) = composeRule.onNodeWithTag("settings-row-$route")
        seedLibraryTrack("legacy-unscoped")
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForNavigation(strings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Albums")
        saveUiScreenshot("settings-entry")
        composeRule.onNodeWithContentDescription(strings.getString(R.string.action_open_profile_settings)).performClick()
        composeRule.onNodeWithContentDescription(strings.getString(R.string.action_open_settings)).assertDoesNotExist()
        row("profile").assertTextContains("meloman")
        row("settings-account").assertTextContains(strings.getString(R.string.settings_account_local_summary))
        row("settings-downloads").assertDoesNotExist()
        saveUiScreenshot("settings-hub")

        row("profile").performClick()
        composeRule.onNodeWithText(strings.getString(R.string.statistics_title)).assertIsDisplayed()
        composeRule.onNodeWithText(strings.getString(R.string.profile_friends)).assertExists()
        composeRule.onNodeWithText(strings.getString(R.string.portable_account_title)).assertDoesNotExist()
        saveUiScreenshot("settings-profile")
        back()
        row("settings-music").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription(strings.getString(R.string.settings_metered_downloads)).assertIsDisplayed()
        saveUiScreenshot("settings-music")
        composeRule.onNodeWithTag("settings-add-audio").performScrollTo().assertIsDisplayed()
        back()
        row("settings-playback").performScrollTo().performClick()
        composeRule.onNodeWithText(strings.getString(R.string.settings_smooth_track_transitions)).assertIsDisplayed()
        saveUiScreenshot("settings-sound")
        scenario?.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        row("profile").assertExists()
        back()
        composeRule.onNode(hasTestTag("library-tab-Albums") and isSelected()).assertIsDisplayed()

        waitForNavigation(strings.getString(R.string.nav_home)).performClick()
        waitForNavigation(strings.getString(R.string.nav_wave_rooms)).performClick()
        composeRule.onNodeWithTag("wave-connect").performClick()
        composeRule.onNodeWithText(strings.getString(R.string.settings_account_devices)).assertIsDisplayed()
        composeRule.onNodeWithText(strings.getString(R.string.portable_account_title)).assertExists()
        back()
        composeRule.onNodeWithTag("wave-connect").assertIsDisplayed()
        Unit
    }

    private fun waitForNavigation(label: String) = composeRule.onNodeWithContentDescription(label).also {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun candidate(id: String, rank: Int, title: String) = MatchCandidateInput(
        localRecordingId = id,
        rank = rank,
        rawScore = 0.9,
        confidence = 0.9,
        evidenceTier = "T1",
        titleSnapshot = title,
        artistSnapshot = "Artist",
        featureEvidenceJson = "[{\"feature\":\"title_similarity\",\"present\":true,\"value\":1.0,\"extractor_version\":\"title/1\"}]",
        hardConflictsJson = "[\"VERSION_MARKER_CONFLICT\"]",
        candidateOriginsJson = "[{\"generator\":\"metadata\",\"rank\":$rank}]",
        extractorVersionsJson = "{\"schema_version\":1}",
    )

    private fun openLibrary() {
        waitForNavigation(defaultStrings.getString(R.string.nav_library)).performClick()
        openLibraryOverviewSection("Tracks")
        composeRule.onNodeWithTag("library-product-list").assertIsDisplayed()
        composeRule.onNode(
            hasText(defaultStrings.getString(R.string.library_section_offline)) and hasClickAction(),
        ).assertDoesNotExist()
        composeRule.onNode(
            hasText(defaultStrings.getString(R.string.library_filter_unavailable)) and hasClickAction(),
        ).assertDoesNotExist()
    }

    private fun openLibraryOverviewSection(section: String) {
        val tile = "library-overview-$section"
        composeRule.onNodeWithTag("library-overview-list").performScrollToKey("sections")
        composeRule.onNodeWithTag(tile).assertIsDisplayed().performTouchInput { click() }
    }

    private fun scrollLibraryTo(matcher: SemanticsMatcher) {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            runCatching {
                composeRule.onNodeWithTag("library-product-list").performScrollToNode(matcher)
            }.isSuccess
        }
    }

    private fun assertEmptyLibrary() {
        val empty = defaultStrings.getString(R.string.library_empty_body)
        scrollLibraryTo(hasText(empty))
        composeRule.onNodeWithText(empty).assertIsDisplayed()
        composeRule.onAllNodesWithTag("library-track-$TRACK").assertCountEquals(0)
    }

    private fun assertSingleTrackVisible() {
        scrollLibraryTo(hasTestTag("library-track-$TRACK"))
        composeRule.onAllNodesWithTag("library-track-$TRACK").assertCountEquals(1)
        composeRule.onNodeWithTag("library-track-$TRACK")
            .assert(hasText("Offline sample"))
            .assert(hasText("AutPlay test"))
            .assertIsDisplayed()
    }

    private fun assertDownloadsRoute() {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag("downloads-list").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("downloads-list").assertIsDisplayed()
        val empty = defaultStrings.getString(R.string.downloads_empty)
        composeRule.onNodeWithTag("downloads-list").performScrollToNode(hasText(empty))
        composeRule.onNodeWithText(empty).assertIsDisplayed()
        composeRule.onNodeWithTag("library-product-list").assertDoesNotExist()
    }

    private suspend fun seedReleases(recordingId: String, titles: List<String>): List<Pair<String, String>> {
        val database = AutPlayRuntime.database(context)
        return titles.mapIndexed { i, title ->
            val id = LocalId.random().value
            database.catalogProjectionDao().upsertReleases(listOf(ReleaseProjectionEntity(
                id, null, null, title, "AutPlay test", "2020-03-%02d".format(java.util.Locale.ROOT, i + 1),
                "ALBUM", null, 1, (titles.size - i).toLong(), false)))
            database.catalogProjectionDao().upsertReleaseTracks(listOf(ReleaseTrackProjectionEntity(
                LocalId.random().value, null, id, recordingId, 1, 1, null, "Offline sample", "AutPlay test", null)))
            id to title
        }.reversed()
    }

    private suspend fun seedLibraryTrack(profileId: String, recordingId: String? = null) {
        val database = AutPlayRuntime.database(context)
        database.libraryDao().upsertTrackRef(
            UserTrackRefEntity(
                localUserTrackRefId = TRACK,
                serverUserTrackRefId = null,
                localRecordingId = recordingId,
                serverRecordingId = null,
                resolutionStatus = "UNRESOLVED",
                rawTitle = "Offline sample",
                rawArtist = "AutPlay test",
                rawAlbum = null,
                rawDurationMs = null,
                resolutionConfidence = null,
                syncState = "LOCAL_ONLY",
                serverRowVersion = null,
                lastLocalSequence = 0,
                createdAtMs = 1,
                updatedAtMs = 1,
                deletedAtMs = null,
                serverProfileId = profileId,
            ),
        )
        database.libraryDao().upsertEntry(
            LibraryEntryEntity(
                localLibraryEntryId = ENTRY,
                serverLibraryEntryId = null,
                localUserTrackRefId = TRACK,
                addedAtMs = 1,
                source = "TEST_FIXTURE",
                availabilityStatus = "UNAVAILABLE",
                syncState = "LOCAL_ONLY",
                serverRowVersion = null,
                lastLocalSequence = 0,
                removedAtMs = null,
                updatedAtMs = 1,
                serverProfileId = profileId,
            ),
        )
    }

    private fun recording(id: String, title: String) = RecordingProjectionEntity(
        localRecordingId = id,
        serverRecordingId = null,
        redirectServerRecordingId = null,
        title = title,
        normalizedTitle = title.lowercase(),
        displayArtist = "Artist",
        normalizedArtist = "artist",
        artistCreditJson = "{\"schema_version\":1}",
        durationMs = 180_000,
        recordingKind = "SONG",
        versionText = null,
        explicitState = 0,
        artworkRef = null,
        catalogVersion = 0,
        projectionUpdatedAtMs = 1,
    )

    private companion object {
        const val PROFILE = "51111111-1111-4111-8111-111111111111"
        const val TRACK = "91111111-1111-4111-8111-111111111111"
        const val ENTRY = "92111111-1111-4111-8111-111111111111"
    }
}
