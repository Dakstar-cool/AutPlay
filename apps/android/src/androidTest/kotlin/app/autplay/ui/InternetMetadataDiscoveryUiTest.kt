package app.autplay.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import app.autplay.R
import app.autplay.localizedAppContext
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.server.*
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.security.CredentialStore
import app.autplay.data.settings.NonSecretSettings
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import app.autplay.ui.core.LibrarySection
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Presentation proofs with injected private transport and worker boundaries; no server or acquisition runs. */
class InternetMetadataDiscoveryUiTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** Opt in only with a disposable search API behind adb reverse. No acquisition or profile writes. */
    @Test fun qaLibrarySearchBarShowsMultipleProvidersOverHttp() {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("searchQaPort")?.toIntOrNull()
        org.junit.Assume.assumeTrue(context.packageName == "app.autplay.qa.musicshare" &&
            port != null && port in 1024..65535)
        val origin = "http://127.0.0.1:$port"
        val credentials = object : CredentialStore {
            override suspend fun read(profileId: ServerProfileId): ByteArray? =
                if (profileId == BINDING.serverProfileId) "qa-search-only".toByteArray() else null
            override suspend fun write(profileId: ServerProfileId, material: ByteArray) = error("Unexpected rotation")
            override suspend fun clear(profileId: ServerProfileId) = error("Unexpected clear")
        }
        val api = ServerFeatureRepository(origin, origin, BINDING.serverProfileId, credentials)
        val work = FakeWork()
        val session = InternetMusicUiSession(BINDING, api, work)
        val state = mutableStateOf(SearchScreenUiState("", emptyList(), false, vaultAvailable = true,
            kind = LibrarySearchKind.Track))
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalInternetMusicSession provides session) {
                    androidx.compose.material3.Surface {
                        Column {
                            LibrarySearchField(state.value.query,
                                { state.value = state.value.copy(query = it, searched = false) },
                                { state.value = state.value.copy(searched = true) },
                                Modifier.fillMaxWidth(), LibrarySearchCategory.Track, {})
                            SearchProductScreen(state.value, PaddingValues(0.dp), {}, {}, {},
                                showQueryField = false, automaticInternet = true)
                        }
                    }
                }
            }
        }
        val field = compose.onNodeWithTag("unified-search-query")
        field.performTextInput(args.getString("searchQaQuery") ?: "Test Tone")
        compose.onNodeWithTag("internet-music-results").assertDoesNotExist()
        field.performImeAction()
        val labels = listOf("Hitmo", "Zvyki", "Zvukofon", "LightAudio", "MorsMusic",
            "SoundCloud", "Jamendo", "YouTube", "Bandcamp")
        val details = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and
            hasAnyAncestor(SemanticsMatcher.keyIsDefined(InternetResultIndex))
        fun providers() = compose.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.config[SemanticsProperties.Text] }.map { it.text.substringBefore(" · ") }
            .filter { it in labels }
        // A valid first preview can contain just one provider. Check the finished list.
        compose.waitUntil(25_000) {
            providers().isNotEmpty() &&
                compose.onAllNodesWithTag("internet-search-pending").fetchSemanticsNodes().isEmpty()
        }
        var seen = providers()
        val verifyCovers = args.getString("verifySearchCovers") == "true"
        fun coverNodes(state: String) = compose.onAllNodes(SemanticsMatcher("cover $state") {
            (if (it.config.contains(SemanticsProperties.TestTag)) it.config[SemanticsProperties.TestTag] else "").startsWith("internet-cover-$state-") == true
        }, useUnmergedTree = true)
        if (verifyCovers) {
            compose.waitUntil(22_000) {
                coverNodes("ready").fetchSemanticsNodes().isNotEmpty() &&
                    coverNodes("pending").fetchSemanticsNodes().none { it.boundsInRoot.height > 0f }
            }
        }
        assertTrue(work.requests.isEmpty())
        fun capture(file: String) = compose.onRoot().captureToImage().asAndroidBitmap().let { bitmap ->
            context.openFileOutput(file, android.content.Context.MODE_PRIVATE).use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        capture("qa-search-bar.png")
        if (verifyCovers && args.getString("scrollSearchCovers") == "true") {
            val tracks = compose.readInternetTracks(labels.toSet()) { capture("qa-search-bar-$it.png") }
            seen = tracks.map { it.provider }
            val rendered = tracks.count { it.cover == "ready" }
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                putString("stream", "Decoded covers $rendered")
            })
        }
        assertTrue("Unexpected providers $seen", seen.distinct().size >= 2 && (verifyCovers || seen.first() in labels.take(5)))
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("stream", "Search providers $seen")
        })
    }

    @Test fun confirmedEditionOpensByIdFromTheArtistPageWithoutAnAudioOperation() {
        val port = FakePort()
        val work = FakeWork()
        port.releaseTracks = { id, offset ->
            assertEquals(RELEASE, id)
            page(listOf(track(TRACK_ONE, 1)), offset)
        }
        val card = page(listOf(release()), 0).items.single()
        val album = artistAlbums(emptyList(), listOf(card)).single()
        assertEquals(RELEASE, album.target?.stableId)
        compose.setContent {
            AutPlayTheme {
                InternetMetadataDiscoverySection(RELEASE, LibrarySearchKind.Album, 1,
                    InternetMusicUiSession(BINDING, port, work), initialTarget = card.browseTarget)
            }
        }
        waitTag("catalogue-card-musicbrainz:release_track:$TRACK_ONE")
        compose.onNodeWithTag("catalogue-back").assertDoesNotExist()
        assertTrue(port.pages.isEmpty() && port.searches.isEmpty() && work.requests.isEmpty())
    }

    @Test fun hidingArtistProgressKeepsTheSelectedAlbumsAndTheirPendingRequest() {
        val loading = mutableStateOf(true)
        val response = CompletableDeferred<InternetMetadataDiscoveryPage>()
        val requests = CopyOnWriteArrayList<String>()
        val port = FakePort().apply {
            artistTracks = { artist, offset ->
                requests += "tracks/$artist/$offset"
                page(emptyList())
            }
            artistReleases = { artist, offset ->
                requests += "albums/$artist/$offset"
                response.await()
            }
        }
        val session = InternetMusicUiSession(BINDING, port, FakeWork())
        val target = DetailTarget(DetailKind.CatalogArtistTracks, ARTIST)
        compose.setContent {
            CompositionLocalProvider(LocalInternetMusicSession provides session) {
                AutPlayTheme(interfaceAnimationsEnabled = false) {
                    CoreProductDetailScreen(CoreProductDetailUiState(target, recordingsLoading = loading.value))
                }
            }
        }
        val albums = context.getString(R.string.library_section_albums)
        val tracks = context.getString(R.string.catalog_popular_tracks)
        val status = context.getString(R.string.detail_loading)
        compose.onNodeWithText(context.getString(R.string.music_internet_empty)).assertExists()
        compose.onNode(hasText(albums) and hasClickAction()).performClick()
        compose.onNodeWithTag("artist-metadata-progress").assertIsDisplayed()
        compose.onNodeWithText(status).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(2, requests.size)
            loading.value = false
        }
        compose.onNodeWithTag("artist-metadata-progress").assertDoesNotExist()
        compose.onNodeWithText(status).assertIsDisplayed()
        compose.onNode(hasText(tracks) and hasClickAction()).assertExists()
        response.complete(page(listOf(release("Pending album"))))
        waitTag("catalogue-card-musicbrainz:release:$RELEASE")
        compose.onNodeWithText(status).assertDoesNotExist()
        compose.onNodeWithText("Pending album").assertExists()
        assertEquals(listOf("tracks/$ARTIST/0", "albums/$ARTIST/0"), requests.toList())
    }

    @Test fun artistCardsKeepRankButHideKnownZeroAndMissingCountsInBothLanguages() {
        val name = "Lewis Del Mar"
        val port = FakePort()
        val session = InternetMusicUiSession(BINDING, port, FakeWork())
        val songs = listOf(RECORDING to "High tide", TRACK_ONE to "Evening", TRACK_TWO to "Arrival")
        port.artistTracks = { _, offset ->
            page(songs.reversed().map { (id, title) ->
                JsonObject(card("recording", id, title, null, id, null) + ("artist" to JsonPrimitive(name)))
            }, offset)
        }
        val language = mutableStateOf(AppLanguage.Russian)
        compose.setContent {
            key(language.value) {
                val localized = localizedAppContext(context, language.value)
                CompositionLocalProvider(LocalContext provides localized, LocalResources provides localized.resources,
                    LocalConfiguration provides localized.resources.configuration) {
                    AutPlayTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            InternetMetadataDiscoverySection(name, LibrarySearchKind.Artist, 1, session,
                                initialTarget = InternetMetadataBrowseTarget(InternetMetadataDiscoveryEntity.ARTIST, ARTIST),
                                artistPublicCounts = mapOf(RECORDING to 19L, TRACK_ONE to 0L))
                        }
                    }
                }
            }
        }
        for (locale in listOf(AppLanguage.Russian, AppLanguage.English)) {
            compose.runOnIdle { language.value = locale }
            waitTag("catalogue-card-musicbrainz:recording:$RECORDING")
            val positions = songs.map { (id, title) ->
                val card = hasTestTag("catalogue-card-musicbrainz:recording:$id")
                val texts = compose.onAllNodes(hasAnyAncestor(card) and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and !hasAnyAncestor(hasClickAction()),
                    useUnmergedTree = true).fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].single().text }
                assertEquals(listOf(title, name, "2001"), texts)
                compose.onNode(card).fetchSemanticsNode().positionInRoot.y
            }
            assertTrue(positions.zipWithNext().all { (first, next) -> first < next })
        }
    }

    @Test fun pickerSelectsEveryKindWithoutStartingInternetWork() {
        val chosen = CopyOnWriteArrayList<LibrarySearchKind>()
        val kind = mutableStateOf(LibrarySearchKind.All)
        compose.setContent { AutPlayTheme { LibrarySearchKindPicker(kind.value) { chosen += it; kind.value = it } } }
        LibrarySearchKind.entries.forEach { option ->
            compose.onNodeWithTag("search-kind-picker").performClick()
            waitTag("search-kind-${option.wireValue}")
            compose.onNodeWithTag("search-kind-${option.wireValue}").performClick()
            compose.runOnIdle { assertEquals(option, kind.value) }
        }
        assertEquals(LibrarySearchKind.entries, chosen.toList())
        compose.onNodeWithTag("internet-music-results").assertDoesNotExist()
        compose.onNodeWithTag("internet-metadata-discovery").assertDoesNotExist()
    }

    @Test fun repeatedReleaseOccurrencesRemainSelectableAndExpiredReceiptRehydratesSameSelection() {
        val port = FakePort()
        val work = FakeWork()
        port.discovery = { _, kind, offset -> assertEquals(InternetMetadataDiscoveryKind.ALBUM, kind); page(listOf(release()), offset) }
        port.releaseTracks = { id, offset -> assertEquals(RELEASE, id); page(listOf(track(TRACK_ONE, 1), track(TRACK_TWO, 2)), offset) }
        port.hydrate = { request -> receipt(request, if (port.selections.size == 1) CONTEXT_ONE else CONTEXT_TWO) }
        port.source = { _, _, _ ->
            if (port.searches.size == 1) throw expired()
            InternetMusicSearch("source-search", listOf(InternetMusicCandidate("source-candidate", "Actual audio", "Performer", "YouTube", 180000)))
        }
        mount(port, work, LibrarySearchKind.Album)
        click("catalogue-browse-musicbrainz:release:$RELEASE")
        waitTag("catalogue-source-musicbrainz:release_track:$TRACK_TWO")
        compose.onNodeWithTag("catalogue-source-musicbrainz:release_track:$TRACK_ONE").assertExists()
        assertTrue(port.selections.isEmpty()); assertTrue(port.searches.isEmpty()); assertTrue(work.requests.isEmpty())
        click("catalogue-source-musicbrainz:release_track:$TRACK_TWO")
        waitTag("catalogue-context-rehydrate")
        assertEquals(1, port.selections.size); assertEquals(1, port.searches.size)
        click("catalogue-context-rehydrate")
        compose.waitUntil(5_000) { port.searches.size == 2 }
        compose.onNodeWithText("Actual audio").performScrollTo().assertIsDisplayed()
        assertEquals(2, port.selections.size)
        assertEquals(port.selections[0], port.selections[1])
        assertEquals(buildJsonObject { put("entity_type", "release_track"); put("entity_id", TRACK_TWO); put("release_id", RELEASE) }, port.selections[0])
        assertEquals(CONTEXT_ONE, port.searches[0].contextId); assertEquals(CONTEXT_TWO, port.searches[1].contextId)
        assertNotEquals(port.searches[0].operationId, port.searches[1].operationId)
        assertTrue(port.searches.all { it.query == "Performer Song (Live)" })
        assertTrue(work.requests.isEmpty())
        click("source-actions-source-candidate")
        compose.onNodeWithText(context.getString(R.string.music_add_vault)).performClick()
        click("source-actions-source-candidate")
        compose.onNodeWithText(context.getString(R.string.music_add_download)).performClick()
        assertEquals(listOf(WorkRequest(BINDING.serverProfileId.value, "source-search", "source-candidate", false),
            WorkRequest(BINDING.serverProfileId.value, "source-search", "source-candidate", true)), work.requests.toList())
    }

    @Test fun lostHttpResponseRetainsOperationAndFailedAcquisitionRetryCreatesFreshOperation() {
        val port = FakePort()
        val work = FakeWork()
        val terminalResponse = CompletableDeferred<InternetMusicSearch>()
        work.values["first-source"] = MutableStateFlow(InternetMusicWorkStatus(listOf(WorkInfo.State.FAILED)))
        port.source = { _, _, _ -> when (port.searches.size) {
            1 -> throw IOException("lost response")
            2 -> InternetMusicSearch("first-source", listOf(InternetMusicCandidate("candidate", "Failed source", "Performer", "YouTube", 180000)))
            else -> terminalResponse.await()
        } }
        compose.setContent { AutPlayTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            InternetMusicSearchSection("Performer Song", 1, LibrarySearchKind.Track, CONTEXT_ONE, InternetMusicUiSession(BINDING, port, work))
        } } }
        click("source-http-retry")
        val failureText = context.getString(R.string.music_internet_add_failed)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(failureText, substring = true).fetchSemanticsNodes().isNotEmpty() }
        click("source-actions-candidate")
        waitTag("source-acquisition-retry")
        compose.onNodeWithText(context.getString(R.string.music_add_vault)).assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.music_add_download)).assertIsNotEnabled()
        assertEquals(port.searches[0], port.searches[1])
        compose.onNodeWithTag("source-acquisition-retry").performClick()
        compose.waitUntil(5_000) { port.searches.size == 3 }
        compose.onNodeWithText("Failed source").assertDoesNotExist()
        assertNotEquals(port.searches[1].operationId, port.searches[2].operationId)
        assertTrue(port.searches.all { it.contextId == CONTEXT_ONE && it.query == "Performer Song" })
        terminalResponse.complete(InternetMusicSearch("fresh-source", listOf(InternetMusicCandidate("fresh-candidate", "Fresh source", "Performer", "YouTube", 180000))))
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Fresh source").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Failed source").assertDoesNotExist()
        assertTrue(work.requests.isEmpty())
    }

    @Test fun earlySelectionRetainsTheCoverAndWorkWhenTheFinalPageArrives() {
        val port = SearchPagesPort()
        val work = FakeWork()
        val status = MutableStateFlow(InternetMusicWorkStatus())
        work.values[CONTEXT_ONE] = status
        mountPages(port, work)
        waitTag("internet-cover-ready-$AGENT")
        compose.onNodeWithTag("internet-search-pending").assertExists()
        compose.onNodeWithTag("source-download-$AGENT").assertIsEnabled().performClick()
        waitTag("download-target-vault-phone")
        compose.onNodeWithTag("download-target-vault-phone").performClick()
        assertEquals(listOf(WorkRequest(BINDING.serverProfileId.value, CONTEXT_ONE, AGENT, true)), work.requests.toList())
        status.value = InternetMusicWorkStatus(listOf(WorkInfo.State.RUNNING))
        waitTag("source-progress-$AGENT")
        port.finish()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("internet-search-pending").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("source-progress-$AGENT").assertExists()
        compose.onNodeWithTag("internet-cover-ready-$AGENT").assertExists()
        status.value = InternetMusicWorkStatus(listOf(WorkInfo.State.SUCCEEDED))
        waitTag("source-ready-$AGENT")
        assertEquals(listOf(CONTEXT_ONE to AGENT), port.covers.toList())
        assertEquals(1, work.requests.size)
    }

    @Test fun earlyDialogSurvivesFinalPageAndOnlyMissingArtRetries() {
        val port = SearchPagesPort(missFirst = true)
        val work = FakeWork()
        mountPages(port, work)
        waitTag("internet-cover-missing-$AGENT")
        compose.onNodeWithTag("source-download-$AGENT").performClick()
        waitTag("download-target-vault")
        assertTrue(work.requests.isEmpty())
        port.finish()
        waitTag("internet-cover-ready-$AGENT")
        compose.onNodeWithTag("download-target-vault").performClick()
        assertEquals(listOf(WorkRequest(BINDING.serverProfileId.value, CONTEXT_ONE, AGENT, false)), work.requests.toList())
        assertEquals(listOf(CONTEXT_ONE to AGENT, CONTEXT_TWO to AGENT), port.covers.toList())
    }

    @Test fun confirmedVersionsSharePreviewArtButDownloadTheirOwnTracks() {
        val port = SearchPagesPort(missing = setOf(AGENT_THREE))
        val work = FakeWork()
        mountPages(port, work)
        waitTag("internet-cover-ready-$AGENT")
        val original = InternetMusicCandidate(AGENT, "Song", "Artist", "Hitmo", 180000, hasCover = true)
        val remix = InternetMusicCandidate(AGENT_TWO, "Song Remix", "Remixer", "Bandcamp", 220000,
            originalCoverCandidateId = AGENT)
        port.finishWith(remix, remix.copy(id = AGENT_THREE, title = "Song Edit", hasCover = true), original)
        waitTag("internet-cover-original-$AGENT_TWO")
        waitTag("internet-cover-original-$AGENT_THREE")
        compose.onNodeWithTag("internet-cover-ready-$AGENT").assertExists()
        val description = context.getString(R.string.music_original_cover)
        compose.onAllNodes(hasContentDescription(description) or hasText(description),
            useUnmergedTree = true).assertCountEquals(2)
        compose.onNodeWithText("Song Remix").assertExists()
        compose.onNodeWithTag("source-download-$AGENT_TWO").assertIsEnabled().performClick()
        waitTag("download-target-vault")
        compose.onNodeWithTag("download-target-vault").performClick()
        assertEquals(listOf(WorkRequest(BINDING.serverProfileId.value, CONTEXT_TWO, AGENT_TWO, false)),
            work.requests.toList())
        assertEquals(listOf(CONTEXT_ONE to AGENT, CONTEXT_TWO to AGENT_THREE), port.covers.toList())
    }

    @Test fun finalExactArtWinsAndFailedOriginalNeverGetsALabel() {
        val port = SearchPagesPort(missFirst = true, missing = setOf(AGENT_TWO))
        mountPages(port, FakeWork())
        waitTag("internet-cover-missing-$AGENT")
        val exact = InternetMusicCandidate(AGENT, "Song", "Artist", "Hitmo", 180000,
            hasCover = true, originalCoverCandidateId = AGENT_TWO)
        port.finishWith(exact, exact.copy(id = AGENT_THREE, title = "Song Edit", hasCover = false),
            exact.copy(id = AGENT_TWO, title = "Original Song", originalCoverCandidateId = null))
        waitTag("internet-cover-ready-$AGENT")
        waitTag("internet-cover-missing-$AGENT_THREE")
        waitTag("internet-cover-missing-$AGENT_TWO")
        compose.onNodeWithTag("internet-search-pending").assertDoesNotExist()
        val description = context.getString(R.string.music_original_cover)
        compose.onAllNodes(hasContentDescription(description) or hasText(description),
            useUnmergedTree = true).assertCountEquals(0)
        assertEquals(1, port.covers.count { it == CONTEXT_TWO to AGENT_TWO })
        assertEquals(1, port.covers.count { it == CONTEXT_TWO to AGENT })
    }

    @Test fun legacyPreviewWaitsForFinalReceiptBeforeCoverAndDownload() {
        val port = SearchPagesPort(early = false)
        val work = FakeWork()
        mountPages(port, work)
        waitTag("internet-preview-$AGENT")
        compose.onNodeWithTag("source-download-$AGENT").assertDoesNotExist()
        compose.onNodeWithTag("source-actions-$AGENT").assertDoesNotExist()
        assertTrue(work.requests.isEmpty() && port.covers.isEmpty())
        port.finish()
        waitTag("internet-cover-ready-$AGENT")
        compose.onNodeWithTag("source-download-$AGENT").assertIsEnabled()
        assertEquals(listOf(CONTEXT_TWO to AGENT), port.covers.toList())
    }

    @Test fun scrollingAwayAndBackKeepsTheAdmittedCoverRequest() {
        val release = CompletableDeferred<Unit>()
        val port = SearchPagesPort(early = false, releaseCover = release)
        val session = InternetMusicUiSession(BINDING, port, FakeWork())
        compose.setContent { AutPlayTheme {
            Column(Modifier.height(260.dp).verticalScroll(rememberScrollState())) {
                InternetMusicSearchSection("Song", 1, session = session, fromSearchBar = true)
                Spacer(Modifier.height(520.dp))
                Spacer(Modifier.fillMaxWidth().height(8.dp).testTag("cover-scroll-end"))
            }
        } }
        waitTag("internet-preview-$AGENT")
        port.finish()
        compose.waitUntil(5_000) { port.covers.isNotEmpty() }
        val pending = compose.onNodeWithTag("internet-cover-pending-$AGENT")
        pending.assertIsDisplayed()
        compose.onNodeWithTag("cover-scroll-end").performScrollTo().assertIsDisplayed()
        pending.assertExists().assertIsNotDisplayed()
        pending.performScrollTo().assertIsDisplayed()
        release.complete(Unit)
        waitTag("internet-cover-ready-$AGENT")
        assertEquals(listOf(CONTEXT_TWO to AGENT), port.covers.toList())
    }

    @Test fun changingTheCandidateDismissesEarlySelectionWithoutEnqueueing() {
        val port = SearchPagesPort()
        val work = FakeWork()
        mountPages(port, work)
        waitTag("source-download-$AGENT")
        compose.onNodeWithTag("source-download-$AGENT").performClick()
        waitTag("download-target-vault")
        port.finish(AGENT_TWO)
        waitTag("source-download-$AGENT_TWO")
        compose.onNodeWithTag("download-target-vault").assertDoesNotExist()
        assertTrue(work.requests.isEmpty())
    }

    @Test fun completionIndicatorFollowsVaultAndDeviceDownload() {
        val port = FakePort()
        val work = FakeWork()
        val status = MutableStateFlow(InternetMusicWorkStatus())
        work.values["search"] = status
        port.source = { _, _, _ -> InternetMusicSearch("search", listOf(InternetMusicCandidate("song", "Song", "Artist", "YouTube", 180000))) }
        compose.setContent { AutPlayTheme {
            InternetMusicSearchSection("Song", 1, session = InternetMusicUiSession(BINDING, port, work))
        } }
        waitTag("source-actions-song")
        compose.onNodeWithContentDescription(context.getString(R.string.music_add_download)).performClick()
        waitTag("download-target-vault-phone")
        compose.onNodeWithTag("download-target-vault-phone").performClick()
        assertEquals(listOf(WorkRequest(BINDING.serverProfileId.value, "search", "song", true)), work.requests.toList())
        status.value = InternetMusicWorkStatus(listOf(WorkInfo.State.RUNNING))
        waitTag("source-progress-song")
        compose.onNodeWithTag("source-ready-song").assertDoesNotExist()
        status.value = InternetMusicWorkStatus(listOf(WorkInfo.State.SUCCEEDED))
        waitTag("source-ready-song")
        compose.onNodeWithText(context.getString(R.string.music_internet_added), substring = true).assertIsDisplayed()
        status.value = status.value.copy(downloadState = "DOWNLOADING")
        waitTag("source-progress-song")
        compose.onNodeWithTag("source-ready-song").assertDoesNotExist()
        status.value = status.value.copy(downloadState = "COMPLETED")
        waitTag("source-ready-song")
        compose.onNodeWithText(context.getString(R.string.music_device_ready), substring = true).assertIsDisplayed()
    }

    @Test fun artistNavigationAdmitsRecordingWithoutInventingReleaseMembership() {
        val port = FakePort()
        val work = FakeWork()
        port.discovery = { _, kind, offset -> assertEquals(InternetMetadataDiscoveryKind.ARTIST, kind); page(listOf(artist("Performer")), offset) }
        port.artistTracks = { id, offset -> assertEquals(ARTIST, id); page(listOf(card("recording", RECORDING, "Song (Live)", null, RECORDING, null)), offset) }
        port.hydrate = { receipt(it, CONTEXT_ONE) }
        port.source = { _, _, _ -> InternetMusicSearch("artist-source", listOf(InternetMusicCandidate("actual-candidate", "Actual recording audio", "Performer", "YouTube", 180000))) }
        mount(port, work, LibrarySearchKind.Artist, query = "Performer")
        click("catalogue-browse-musicbrainz:artist:$ARTIST")
        waitTag("catalogue-source-musicbrainz:recording:$RECORDING")
        assertTrue(port.selections.isEmpty()); assertTrue(port.searches.isEmpty())
        click("catalogue-source-musicbrainz:recording:$RECORDING")
        compose.waitUntil(5_000) { port.searches.size == 1 }
        compose.onNodeWithText("Actual recording audio").performScrollTo().assertIsDisplayed()
        assertEquals(buildJsonObject { put("entity_type", "recording"); put("entity_id", RECORDING); put("release_id", JsonNull) }, port.selections.single())
        assertEquals(CONTEXT_ONE, port.searches.single().contextId)
        assertEquals("Performer Song (Live)", port.searches.single().query)
        click("source-actions-actual-candidate")
        compose.onNodeWithText(context.getString(R.string.music_add_download)).performClick()
        assertEquals(listOf(WorkRequest(BINDING.serverProfileId.value, "artist-source", "actual-candidate", true)), work.requests.toList())
    }

    @Test fun queryKindRequestAndSameProfileOwnerChangesFenceLatePrivatePages() {
        val port = FakePort()
        val stale = CompletableDeferred<InternetMetadataDiscoveryPage>()
        port.discovery = { query, kind, offset ->
            if (query == "old") withContext(NonCancellable) { withTimeout(10_000) { stale.await() } }
            else { assertEquals(InternetMetadataDiscoveryKind.ARTIST, kind); page(listOf(artist("Current artist")), offset) }
        }
        val query = mutableStateOf("old")
        val kind = mutableStateOf(LibrarySearchKind.Album)
        val request = mutableStateOf(1)
        val owner = mutableStateOf(BINDING)
        compose.setContent { AutPlayTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            InternetMetadataDiscoverySection(query.value, kind.value, request.value, InternetMusicUiSession(owner.value, port, FakeWork()))
        } } }
        compose.waitUntil(5_000) { port.pages.size == 1 }
        compose.runOnIdle {
            query.value = "Current"; kind.value = LibrarySearchKind.Artist; request.value = 2
            owner.value = BINDING.copy(userId = UserId(OTHER_USER), deviceId = DeviceId(OTHER_DEVICE))
        }
        waitTag("catalogue-browse-musicbrainz:artist:$ARTIST")
        stale.complete(page(listOf(release("Late private edition"))))
        compose.waitForIdle()
        compose.onNodeWithText("Late private edition").assertDoesNotExist()
        compose.onNodeWithText("Current artist").assertExists()
        assertTrue(port.selections.isEmpty()); assertTrue(port.searches.isEmpty())
    }

    @Test fun ownerSwitchWhileContextHydratesCannotStartSourceFromOldSelection() {
        val port = FakePort()
        val stale = CompletableDeferred<MusicCatalogueContext>()
        port.discovery = { _, _, offset -> page(listOf(release()), offset) }
        port.releaseTracks = { _, offset -> page(listOf(track(TRACK_ONE, 1)), offset) }
        port.hydrate = { withContext(NonCancellable) { withTimeout(10_000) { stale.await() } } }
        val owner = mutableStateOf(BINDING)
        compose.setContent { AutPlayTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            InternetMetadataDiscoverySection("edition", LibrarySearchKind.Album, 1, InternetMusicUiSession(owner.value, port, FakeWork()))
        } } }
        click("catalogue-browse-musicbrainz:release:$RELEASE")
        click("catalogue-source-musicbrainz:release_track:$TRACK_ONE")
        compose.waitUntil(5_000) { port.selections.size == 1 }
        compose.runOnIdle { owner.value = BINDING.copy(deviceId = DeviceId(OTHER_DEVICE)) }
        waitTag("catalogue-browse-musicbrainz:release:$RELEASE")
        stale.complete(receipt(MusicCatalogueContextRequest.releaseTrack(TRACK_ONE, RELEASE), CONTEXT_ONE))
        compose.waitForIdle()
        assertTrue(port.searches.isEmpty())
        compose.onNodeWithTag("internet-music-results").assertDoesNotExist()
    }

    @Test fun mismatchedReceiptRequiresSameSelectionRetryBeforeAnySourceSearch() {
        val port = FakePort()
        port.discovery = { _, _, offset -> page(listOf(release()), offset) }
        port.releaseTracks = { _, offset -> page(listOf(track(TRACK_ONE, 1)), offset) }
        port.hydrate = { request -> if (port.selections.size == 1)
            receipt(MusicCatalogueContextRequest.releaseTrack(TRACK_TWO, RELEASE), CONTEXT_ONE) else receipt(request, CONTEXT_TWO) }
        port.source = { _, _, _ -> InternetMusicSearch("source-search", emptyList()) }
        mount(port, FakeWork(), LibrarySearchKind.Album)
        click("catalogue-browse-musicbrainz:release:$RELEASE")
        click("catalogue-source-musicbrainz:release_track:$TRACK_ONE")
        waitTag("catalogue-context-retry")
        assertTrue(port.searches.isEmpty())
        click("catalogue-context-retry")
        compose.waitUntil(5_000) { port.searches.size == 1 }
        assertEquals(port.selections[0], port.selections[1])
        assertEquals(CONTEXT_TWO, port.searches.single().contextId)
    }

    @Test fun rawPaginationOffsetAndOccurrenceIdsSurviveDuplicateCardsAndTruncation() {
        val port = FakePort()
        port.discovery = { _, _, offset -> page(listOf(release()), offset) }
        port.releaseTracks = { _, offset -> if (offset == 0)
            page(listOf(track(TRACK_ONE, 1)), 0, total = 26, next = 25)
            else page(listOf(track(TRACK_ONE, 1), track(TRACK_TWO, 2)), 25, total = 27, truncated = true) }
        mount(port, FakeWork(), LibrarySearchKind.Album)
        click("catalogue-browse-musicbrainz:release:$RELEASE")
        click("catalogue-more")
        waitTag("catalogue-source-musicbrainz:release_track:$TRACK_TWO")
        assertEquals(listOf(0, 25), port.releaseOffsets.toList())
        assertEquals(1, compose.onAllNodesWithTag("catalogue-card-musicbrainz:release_track:$TRACK_ONE").fetchSemanticsNodes().size)
        compose.onNodeWithText(context.getString(R.string.music_catalogue_truncated)).performScrollTo().assertIsDisplayed()
        assertTrue(port.selections.isEmpty()); assertTrue(port.searches.isEmpty())
    }

    @Test fun preparingSearchJoinsSubmitAndCancelsTheReplacedBinding() {
        val first = SearchPagesPort()
        val second = SearchPagesPort()
        val settings = mutableStateOf(NonSecretSettings(BINDING.serverProfileId, BINDING.userId,
            BINDING.deviceId, serverBaseUrl = "https://first.example"))
        val query = mutableStateOf("So")
        val submitted = mutableStateOf(false)
        val preparations = CopyOnWriteArrayList<String>()
        val firstBlocked = CompletableDeferred<Unit>()
        val firstCancelled = CompletableDeferred<Unit>()
        val secondBlocked = CompletableDeferred<Unit>()
        compose.setContent {
            AutPlayTheme {
                val client = rememberSearchBarClient(settings.value) { owner, admitted ->
                    check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
                    check(owner == BINDING)
                    preparations += requireNotNull(admitted.serverBaseUrl)
                    if (admitted.serverBaseUrl == "https://first.example") {
                        try { firstBlocked.await() } finally { firstCancelled.complete(Unit) }
                        first
                    } else {
                        secondBlocked.await()
                        second
                    }
                }
                if (submitted.value) InternetMusicSearchSection(query.value, 1, LibrarySearchKind.Track,
                    fromSearchBar = true, searchBarClient = client)
            }
        }
        compose.waitUntil(5_000) { preparations.isNotEmpty() }
        compose.runOnIdle {
            query.value = "Song"
            settings.value = settings.value.copy(appLanguage = "RU")
        }
        compose.onNodeWithTag("internet-music-results").assertDoesNotExist()
        compose.runOnIdle { submitted.value = true }
        compose.onNodeWithTag("internet-music-results").assertExists()
        compose.runOnIdle { settings.value = settings.value.copy(serverBaseUrl = "https://second.example") }
        compose.waitUntil(5_000) { firstCancelled.isCompleted && preparations.size >= 2 }
        secondBlocked.complete(Unit)
        compose.waitUntil(5_000) { second.starts.isNotEmpty() }
        compose.runOnIdle { settings.value = settings.value.copy(appearanceMode = "LIGHT") }
        compose.runOnIdle {
            assertEquals(listOf("https://first.example", "https://second.example"), preparations.toList())
            assertTrue(first.starts.isEmpty())
            assertEquals(listOf("Song"), second.starts.toList())
        }
    }

    @Test fun submittedTrackSearchStartsOnceBeforeLocalAndVaultResults() {
        val port = SearchPagesPort()
        val session = InternetMusicUiSession(BINDING, port, FakeWork())
        val state = mutableStateOf(SearchScreenUiState("Song", emptyList(), false, vaultAvailable = true,
            kind = LibrarySearchKind.Track))
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalInternetMusicSession provides session) {
                    androidx.compose.material3.Surface {
                        SearchProductScreen(state.value, PaddingValues(0.dp), {}, {}, {},
                            showQueryField = false, automaticInternet = true)
                    }
                }
            }
        }
        compose.runOnIdle {
            assertTrue(port.starts.isEmpty())
            state.value = state.value.copy(loading = true, vaultLoading = true)
        }
        compose.waitUntil(5_000) { port.starts.isNotEmpty() }
        compose.runOnIdle { state.value = state.value.copy(loading = false, searched = true) }
        compose.runOnIdle { state.value = state.value.copy(vaultLoading = false, vaultSearched = true) }
        compose.runOnIdle { assertEquals(listOf("Song"), port.starts.toList()) }
    }

    @Test fun vaultAutoKeepsOneTrackRequestAcrossLateHitsAndManualTrackSelection() {
        val port = SearchPagesPort()
        val session = InternetMusicUiSession(BINDING, port, FakeWork())
        val category = mutableStateOf(LibrarySearchCategory.Auto)
        val state = mutableStateOf(SearchScreenUiState("nebo7", emptyList(), false, vaultAvailable = true,
            kind = LibrarySearchKind.All))
        val plays = mutableListOf<String>()
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalInternetMusicSession provides session) {
                    Column {
                        LibrarySearchField(state.value.query, {}, {}, Modifier.fillMaxWidth(), category.value, { selected ->
                            category.value = selected
                            state.value = state.value.copy(kind = requireNotNull(selected.field))
                        }, vaultAvailable = true)
                        SearchProductScreen(state.value, PaddingValues(0.dp), {}, {}, {},
                            onPlayVault = { plays += it }, showQueryField = false, automaticInternet = true,
                            vaultAuto = category.value == LibrarySearchCategory.Auto)
                    }
                }
            }
        }
        compose.runOnIdle {
            assertTrue(port.starts.isEmpty())
            state.value = state.value.copy(loading = true, vaultLoading = true)
        }
        compose.waitUntil(5_000) { port.starts.isNotEmpty() }
        val row = VaultSearchUiItem("a", "Signal", "nebo7", "VAULT", "VAULT", true)
        compose.runOnIdle {
            state.value = state.value.copy(loading = false, vaultLoading = false, searched = true,
                vaultSearched = true, vaultResults = listOf(row, row.copy(id = "b", title = "Sun", artist = "Nebo7")))
        }
        waitTag("vault-auto-artist")
        compose.onAllNodesWithTag("vault-auto-artist").assertCountEquals(1)
        compose.onNodeWithTag("vault-auto-artist").assertIsDisplayed().performClick()
        waitTag("vault-result-a")
        compose.onNodeWithTag("vault-result-a").performClick()
        for (kind in listOf("track", "auto")) {
            compose.onNodeWithTag("search-kind-picker").performClick()
            waitTag("search-kind-$kind")
            compose.onNodeWithTag("search-kind-$kind").performClick()
            compose.onNodeWithTag("unified-search-query").assertTextContains("nebo7")
            if (kind == "track") compose.onNodeWithTag("vault-auto-artist").assertDoesNotExist()
            else waitTag("vault-auto-artist")
        }
        compose.runOnIdle {
            assertEquals(listOf("a"), plays)
            assertEquals(listOf("nebo7"), port.starts.toList())
        }
    }

    @Test fun internetAutoNeedsOneExplicitTapAndRetriesOnlyTheFailedCategory() {
        val port = FakePort()
        val calls = CopyOnWriteArrayList<InternetMetadataDiscoveryKind>()
        val visited = mutableListOf<String>()
        port.source = { _, _, _ -> InternetMusicSearch(CONTEXT_ONE, emptyList()) }
        port.discovery = { query, field, offset ->
            assertEquals("Signal", query)
            assertEquals(0, offset)
            calls += field
            when (field) {
                InternetMetadataDiscoveryKind.ARTIST -> page(listOf(artist(query)))
                InternetMetadataDiscoveryKind.ALBUM -> {
                    if (calls.count { it == field } == 1) throw IOException("offline")
                    page(listOf(release(query)))
                }
            }
        }
        val session = InternetMusicUiSession(BINDING, port, FakeWork())
        val state = mutableStateOf(SearchScreenUiState("Signal", emptyList(), true, vaultAvailable = true))
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalInternetMusicSession provides session) {
                    SearchProductScreen(state.value, PaddingValues(0.dp), {}, {}, {},
                        onOpenCatalog = { visited += it.stableId }, showQueryField = false,
                        automaticInternet = true, vaultAuto = true)
                }
            }
        }
        waitTag("internet-auto-start")
        compose.runOnIdle { assertTrue(calls.isEmpty()) }
        click("internet-auto-start")
        waitTag("vault-auto-artist")
        click("internet-auto-retry-album")
        click("vault-auto-artist")
        click("vault-auto-album")
        compose.runOnIdle {
            state.value = state.value.copy(vaultSearched = true, vaultResults = listOf(
                VaultSearchUiItem("a", "One", "Signal", "VAULT", "VAULT", true)))
        }
        compose.onNodeWithTag("search-product-list").performScrollToIndex(0)
        click("internet-auto-stop")
        waitTag("internet-auto-start")
        compose.runOnIdle {
            assertEquals(listOf(ARTIST, RELEASE), visited)
            assertEquals(1, calls.count { it == InternetMetadataDiscoveryKind.ARTIST })
            assertEquals(2, calls.count { it == InternetMetadataDiscoveryKind.ALBUM })
            assertEquals(listOf("Signal"), port.searches.map { it.query })
            assertTrue(port.selections.isEmpty())
        }
        compose.onNodeWithTag("vault-auto-album").assertDoesNotExist()
        compose.onNodeWithTag("catalogue-card-musicbrainz:artist:$ARTIST").assertDoesNotExist()
    }

    @Test fun routeKeepsOnlyTheExplicitTrialAcrossDetailAndBack() {
        val port = FakePort()
        val pendingAlbum = CompletableDeferred<Unit>()
        port.source = { _, _, _ -> InternetMusicSearch(CONTEXT_ONE, emptyList()) }
        port.discovery = { query, field, _ ->
            if (field == InternetMetadataDiscoveryKind.ARTIST) page(listOf(artist(query)))
            else { pendingAlbum.await(); page(listOf(release(query))) }
        }
        val session = mutableStateOf(InternetMusicUiSession(BINDING, port, FakeWork()))
        val selected = mutableStateOf<DetailTarget?>(null)
        val actions = CoreProductRouteActions(
            searchCategory = LibrarySearchCategory.Auto, resumeHomeQueue = {}, changeQuery = {}, submitSearch = {},
            playSearchResult = {}, changeVaultScope = {}, changeSearchAnchor = {}, addLocal = {}, selectTrack = {},
            removeOrRestore = {}, likeTrack = {}, changeLibrarySection = {}, changeLibrarySort = {},
            changeLibraryFilter = {}, openCollection = { _, _ -> }, openDetail = { selected.value = it },
            openReview = {}, changeLibraryAnchor = {}, playTrack = {}, playPlaylistEntry = {}, downloadTrack = {},
            repairAccess = {},
        )
        val state = SearchScreenUiState("Signal", emptyList(), true, vaultAvailable = true,
            artistMatches = listOf(CoreArtistUiItem("library", "Signal", null)))
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalInternetMusicSession provides session.value) {
                    CoreProductRouteRenderer(UiDestination.Library, UiWidthClass.Compact, PaddingValues(),
                        HomeScreenUiState(false, false, false, emptyList(), emptyList()), state,
                        LibraryScreenUiState(false, emptyList(), section = LibrarySection.Overview),
                        CoreProductDetailUiState(selected.value, loading = true), selected.value, null, null, actions)
                }
            }
        }
        click("internet-auto-start")
        waitTag("catalogue-card-musicbrainz:artist:$ARTIST")
        click("vault-auto-artist")
        compose.onNodeWithTag("search-product-list").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals("library", selected.value?.stableId)
            pendingAlbum.complete(Unit)
        }
        compose.runOnIdle { selected.value = null }
        waitTag("internet-auto-stop")
        waitTag("catalogue-card-musicbrainz:artist:$ARTIST")
        waitTag("vault-auto-album")
        compose.runOnIdle {
            assertEquals(2, port.pages.size)
            assertEquals(1, port.searches.size)
        }
        // A different owner cannot inherit the trial, even with identical text.
        click("vault-auto-artist")
        compose.onNodeWithTag("search-product-list").assertDoesNotExist()
        compose.runOnIdle { session.value = session.value.copy(binding = BINDING.copy(userId = UserId(OTHER_USER))) }
        compose.runOnIdle {
            assertEquals(1, port.searches.size)
            selected.value = null
        }
        waitTag("internet-auto-start")
        compose.waitUntil(5_000) { port.searches.size == 2 }
        compose.onNodeWithTag("vault-auto-album").assertDoesNotExist()
        click("vault-auto-artist")
        compose.onNodeWithTag("search-product-list").assertDoesNotExist()
        compose.runOnIdle { selected.value = null }
        compose.waitUntil(5_000) { port.searches.size == 3 }
        assertEquals(2, port.pages.size)
    }

    @Test fun changingTheQueryCancelsTheTrialWithoutStartingAnother() {
        val port = FakePort()
        val waiting = CompletableDeferred<Unit>()
        val cancelled = CopyOnWriteArrayList<InternetMetadataDiscoveryKind>()
        port.source = { _, _, _ -> InternetMusicSearch(CONTEXT_ONE, emptyList()) }
        port.discovery = { _, kind, _ ->
            try { waiting.await(); page(emptyList()) } finally { cancelled += kind }
        }
        val session = InternetMusicUiSession(BINDING, port, FakeWork())
        val state = mutableStateOf(SearchScreenUiState("Signal", emptyList(), true, vaultAvailable = true))
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalInternetMusicSession provides session) {
                    SearchProductScreen(state.value, PaddingValues(0.dp), {}, {}, {},
                        onOpenCatalog = {}, showQueryField = false, automaticInternet = true, vaultAuto = true)
                }
            }
        }
        click("internet-auto-start")
        compose.waitUntil(5_000) { port.pages.size == 2 }
        compose.runOnIdle { state.value = state.value.copy(query = "New") }
        waitTag("internet-auto-start")
        compose.waitUntil(5_000) { cancelled.size == 2 }
        compose.runOnIdle { state.value = state.value.copy(kind = LibrarySearchKind.Track) }
        compose.onNodeWithTag("internet-auto-start").assertDoesNotExist()
        assertEquals(listOf("Signal", "Signal"), port.pages.toList())
        assertEquals(listOf("Signal", "New"), port.searches.map { it.query })
    }

    private fun mountSearchScreen(port: SearchPagesPort, work: FakeWork) {
        val session = InternetMusicUiSession(BINDING, port, work)
        val state = SearchScreenUiState("Song", emptyList(), true, vaultAvailable = true, kind = LibrarySearchKind.Track)
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalInternetMusicSession provides session) {
                    SearchProductScreen(state, PaddingValues(0.dp), {}, {}, {}, showQueryField = false, automaticInternet = true)
                }
            }
        }
        waitTag("internet-cover-ready-$AGENT")
    }

    @Test fun lateArtistResultsEnrichOneLocalRowAcrossPagesAndScaling() {
        val port = FakePort()
        val session = InternetMusicUiSession(BINDING, port, FakeWork())
        val pending = CompletableDeferred<Unit>()
        val visited = mutableListOf<String>()
        val font = mutableStateOf(1f)
        val local = listOf(CoreArtistUiItem("library", "Nebo7", null),
            CoreArtistUiItem("two", "Nebo7 Trio", "DE"), CoreArtistUiItem("three", "Nebo7 Jazz", "UK"))
        val state = SearchScreenUiState("nebo7", emptyList(), true, vaultAvailable = true,
            kind = LibrarySearchKind.Artist, artistMatches = local)
        val sparse = JsonObject(artist("nebo7") + ("country" to JsonPrimitive("RU")))
        val rich = JsonObject(card("artist", RECORDING, "Nebo7", null, null, null) + mapOf(
            "country" to JsonPrimitive("RU"), "disambiguation" to JsonPrimitive("russian abstract hip-hop artist")))
        port.discovery = { _, _, offset ->
            pending.await()
            if (offset == 0) page(listOf(sparse, rich), total = 3, next = 2)
            else page(listOf(sparse), offset, total = 3)
        }
        port.artistTracks = { id, offset -> visited += id; page(listOf(release()), offset) }
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalInternetMusicSession provides session,
                    LocalDensity provides Density(LocalDensity.current.density, font.value)) {
                    SearchProductScreen(state, PaddingValues(bottom = 80.dp), {}, {}, {},
                        onOpenArtist = { visited += it }, showQueryField = false, automaticInternet = true)
                }
            }
        }
        click("artist-open-library")
        pending.complete(Unit)
        waitTag("artist-albums-$RECORDING")
        val viewport = compose.onNodeWithTag("search-product-list").getUnclippedBoundsInRoot()
        for (tag in listOf("catalogue-browse-musicbrainz:artist:$RECORDING", "artist-open-two", "artist-open-three")) {
            val row = compose.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(row.top >= viewport.top && row.bottom <= viewport.bottom - 80.dp)
            assertTrue(row.bottom - row.top >= 48.dp)
        }
        click("catalogue-more")
        compose.waitUntil(5_000) { port.pages.size == 2 && compose.onAllNodesWithTag("catalogue-more").fetchSemanticsNodes().isEmpty() }
        compose.onAllNodesWithText("Nebo7", useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithTag("catalogue-browse-musicbrainz:artist:$ARTIST").assertDoesNotExist()
        compose.runOnIdle { font.value = 2f }
        val primary = compose.onNodeWithTag("catalogue-browse-musicbrainz:artist:$RECORDING")
            .assertTextContains("Nebo7").getUnclippedBoundsInRoot()
        val albums = compose.onNodeWithTag("artist-albums-$RECORDING").getUnclippedBoundsInRoot()
        assertTrue(albums.top >= primary.bottom && albums.bottom - albums.top >= 48.dp)
        click("catalogue-browse-musicbrainz:artist:$RECORDING")
        click("artist-albums-$RECORDING")
        waitTag("catalogue-browse-musicbrainz:release:$RELEASE")
        compose.runOnIdle {
            assertEquals(listOf("library", "library", RECORDING), visited)
            assertTrue(port.searches.isEmpty())
        }
    }

    @Test fun editionButtonsOpenIndependentTrackListsWithBonusTracks() {
        val port = FakePort()
        val visited = mutableListOf<String>()
        fun edition(id: String, title: String) = JsonObject(card("release", id, title, id, null, null) +
            ("release_group_id" to JsonPrimitive(ARTIST)))
        port.discovery = { _, _, offset -> page(listOf(edition(RELEASE, "Album"), edition(CONTEXT_ONE, "Deluxe")), offset) }
        port.releaseTracks = { id, offset ->
            visited += id
            val songs = listOf(card("release_track", TRACK_ONE, "Song", id, RECORDING, 1))
            page(if (id == RELEASE) songs else songs + card("release_track", TRACK_TWO, "Bonus", id, CONTEXT_TWO, 2), offset)
        }
        mount(port, FakeWork(), LibrarySearchKind.Album)
        click("catalogue-browse-musicbrainz:release:$RELEASE")
        waitTag("catalogue-card-musicbrainz:release_track:$TRACK_ONE")
        compose.onNodeWithText("Bonus").assertDoesNotExist()
        click("catalogue-back")
        click("album-editions-musicbrainz:release:$RELEASE")
        click("catalogue-browse-musicbrainz:release:$CONTEXT_ONE")
        waitTag("catalogue-card-musicbrainz:release_track:$TRACK_TWO")
        compose.onNodeWithText("Bonus").performScrollTo().assertIsDisplayed()
        assertEquals(listOf(RELEASE, CONTEXT_ONE), visited)
        assertTrue(port.searches.isEmpty())
    }

    @Test fun compactEditionsKeepLibraryAndCatalogueRoutesAtLargeFont() {
        fun edition(id: String, note: String) = JsonObject(card("release", id, "Album", id, null, null) +
            mapOf("release_group_id" to JsonPrimitive(ARTIST), "disambiguation" to JsonPrimitive(note)))
        val cards = page(listOf(edition(RELEASE, "Studio"), edition(CONTEXT_ONE, "Deluxe"))).items
        val local = CoreCollectionUiItem("owned", "Album", "Performer", releaseMbid = RELEASE)
        val album = mergeSearchAlbums(listOf(local, local.copy(id = "copy")), cards).single()
        val visits = mutableListOf<String>()
        val scale = mutableStateOf(1f)
        compose.setContent {
            val language = if (scale.value == 1f) AppLanguage.Russian else AppLanguage.English
            val localized = localizedAppContext(context, language)
            CompositionLocalProvider(LocalContext provides localized, LocalResources provides localized.resources,
                LocalConfiguration provides localized.resources.configuration,
                LocalDensity provides Density(LocalDensity.current.density, scale.value)) {
                AutPlayTheme {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        SearchAlbumCard(album, { visits += it }, fixture = true) { visits += it.entityId }
                    }
                }
            }
        }
        val toggle = "album-editions-library:owned"
        val alternative = "catalogue-browse-musicbrainz:release:$RELEASE"
        val deluxe = "catalogue-browse-musicbrainz:release:$CONTEXT_ONE"
        val menu = "edition-actions-library:owned"
        compose.onNodeWithTag(deluxe).assertDoesNotExist()
        click(toggle)
        val row = compose.onNodeWithTag("edition-library-owned").assert(hasText("Studio"))
            .assert(hasText("2001 · Медиатека")).assertHeightIsAtLeast(48.dp)
        val bounds = row.getUnclippedBoundsInRoot()
        assertTrue(bounds.bottom - bounds.top <= 64.dp)
        assertTrue(bounds.right <= compose.onNodeWithTag(menu).assertWidthIsAtLeast(48.dp).getUnclippedBoundsInRoot().left)
        row.performClick()
        compose.onNodeWithTag(alternative).assertDoesNotExist()
        click(menu)
        compose.onNodeWithTag(alternative).performClick()
        click(menu)
        compose.onNodeWithTag("edition-library-copy").performClick()
        compose.runOnIdle { scale.value = 2f }
        compose.onNodeWithTag(deluxe).performScrollTo().assertHasClickAction().assertHeightIsAtLeast(48.dp)
            .assert(hasText("Deluxe")).assert(hasText("2001 · Catalogue")).performClick()
        click(toggle)
        compose.onNodeWithTag(deluxe).assertDoesNotExist()
        assertEquals(listOf("owned", RELEASE, "copy", CONTEXT_ONE), visits)
    }

    @Test fun mergedOfflineTrackKeepsPlaybackAndBothProviderActions() = checkMergedOfflineTrack(auto = false)

    @Test fun vaultAutoKeepsOneBestHitWithLocalPlaybackAndBothProviderActions() = checkMergedOfflineTrack(auto = true)

    private fun checkMergedOfflineTrack(auto: Boolean) {
        val port = SearchPagesPort()
        val work = FakeWork()
        val session = InternetMusicUiSession(BINDING, port, work)
        val played = mutableListOf<String>()
        val state = mutableStateOf(SearchScreenUiState("Song", listOf(CoreTrackUiItem("local", "Song", "Artist", durationMs = 180000)),
            true, vaultAvailable = true, kind = if (auto) LibrarySearchKind.All else LibrarySearchKind.Track,
            offlineTrackIds = setOf("local")))
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalInternetMusicSession provides session) {
                    SearchProductScreen(state.value, PaddingValues(0.dp), {}, {}, { played += it },
                        showQueryField = false, automaticInternet = true, vaultAuto = auto)
                }
            }
        }
        waitTag("source-actions-$AGENT")
        compose.runOnIdle {
            val vault = VaultSearchUiItem("entry", "Song", "Artist", "VAULT", "VAULT", true, "local", 180000)
            state.value = state.value.copy(vaultResults = listOf(vault, vault.copy(id = "more")), vaultSearched = true)
        }
        val source = InternetMusicCandidate(AGENT, "Song", "Artist", "Hitmo", 180000)
        val finalSource = source.copy(id = AGENT_TWO, provider = "Other")
        if (auto) {
            port.finishWith(finalSource, source)
            waitTag("source-actions-$AGENT_TWO")
            val label = context.getString(R.string.vault_auto_track)
            compose.waitUntil(5_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(label).assertIsDisplayed()
        } else {
            port.finishWith(source, finalSource)
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("internet-search-pending").fetchSemanticsNodes().isEmpty() }
        }
        compose.onAllNodesWithText("Song", useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithText("Song").performClick()
        val primary = if (auto) AGENT_TWO else AGENT
        val alternate = if (auto) AGENT else AGENT_TWO
        click("source-actions-$primary")
        compose.onNodeWithText(context.getString(R.string.playlist_add_selected)).assertExists()
        compose.onNodeWithTag("source-switch-$alternate").performClick()
        click("source-download-$alternate")
        compose.onNodeWithTag("download-target-vault").performClick()
        assertEquals(listOf("local"), played)
        assertEquals(listOf(WorkRequest(BINDING.serverProfileId.value, CONTEXT_TWO, alternate, false)), work.requests.toList())
        assertEquals(listOf("Song"), port.starts.toList())
    }

    @Test fun duplicateSourceIdsHaveDistinctLazyRows() {
        val port = SearchPagesPort()
        mountSearchScreen(port, FakeWork())
        val row = InternetMusicCandidate(AGENT, "First", "Artist", "Hitmo", 180000)
        port.finishWith(row, row.copy(title = "Second"))
        compose.waitUntil(5_000) { compose.internetTrackCount() == 2 }
        compose.onNodeWithText("First").assertIsDisplayed()
        compose.onNodeWithText("Second").assertIsDisplayed()
    }

    @Test fun lazyTrackSearchKeepsSelectionAndCoverAcrossFinalPageAndScrolling() {
        val port = SearchPagesPort()
        val work = FakeWork()
        mountSearchScreen(port, work)
        compose.onNodeWithTag("source-download-$AGENT").assertIsEnabled().performClick()
        waitTag("download-target-vault")
        val rows = List(25) { index ->
            InternetMusicCandidate(if (index == 0) AGENT else "agent-$index", "Song $index", "Artist", "Hitmo",
                180000, hasCover = true)
        }
        port.finishWith(*rows.toTypedArray())
        compose.waitUntil(5_000) { compose.internetTrackCount() == 25 }
        compose.onNodeWithTag("download-target-vault").performClick()
        assertEquals(listOf(WorkRequest(BINDING.serverProfileId.value, CONTEXT_ONE, AGENT, false)), work.requests.toList())
        work.values.getValue(CONTEXT_ONE).value = InternetMusicWorkStatus(listOf(WorkInfo.State.RUNNING))
        waitTag("source-progress-$AGENT")
        assertTrue(compose.internetTrackNodes().fetchSemanticsNodes().size < 25)
        val rendered = compose.readInternetTracks(setOf("Hitmo")) {}
        assertEquals(rows.map { it.id }, rendered.map { it.id })
        assertTrue(rendered.all { it.cover == "ready" })
        compose.onNodeWithTag("search-product-list").performScrollToIndex(0)
        waitTag("source-progress-$AGENT")
        compose.onNodeWithTag("internet-cover-ready-$AGENT").assertIsDisplayed()
        assertEquals(listOf("Song"), port.starts.toList())
        assertEquals(25, port.covers.size)
        assertEquals(1, work.requests.size)
    }

    private fun mountPages(port: SearchPagesPort, work: FakeWork) {
        compose.setContent { AutPlayTheme {
            InternetMusicSearchSection("Song", 1, session = InternetMusicUiSession(BINDING, port, work), fromSearchBar = true)
        } }
    }

    private class SearchPagesPort(early: Boolean = true, private val missFirst: Boolean = false,
        private val releaseCover: CompletableDeferred<Unit>? = null,
        private val missing: Set<String> = emptySet()) :
        InternetMetadataDiscoveryPort by FakePort() {
        private val row = InternetMusicCandidate(AGENT, "Song", "Artist", "Hitmo", 180000,
            hasCover = true, actionSearchId = CONTEXT_ONE.takeIf { early })
        private val updates = MutableStateFlow(InternetMusicSearch(CONTEXT_TWO, listOf(row), complete = false))
        val covers = CopyOnWriteArrayList<Pair<String, String>>()
        val starts = CopyOnWriteArrayList<String>()
        override fun internetSearchPages(query: String, operationId: String): Flow<InternetMusicSearch> {
            starts += query
            return updates
        }
        fun finish(id: String = AGENT) {
            updates.value = InternetMusicSearch(CONTEXT_TWO, listOf(row.copy(id = id, actionSearchId = null)))
        }
        fun finishWith(vararg rows: InternetMusicCandidate) {
            updates.value = InternetMusicSearch(CONTEXT_TWO, rows.toList())
        }
        override suspend fun internetSearchCover(searchId: String, candidateId: String): ByteArray? {
            covers += searchId to candidateId
            releaseCover?.await()
            if (candidateId in missing || missFirst && searchId == CONTEXT_ONE) return null
            val bitmap = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
            return java.io.ByteArrayOutputStream().use { output ->
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)
                bitmap.recycle()
                output.toByteArray()
            }
        }
    }

    private fun mount(port: FakePort, work: FakeWork, kind: LibrarySearchKind, query: String = "edition") {
        compose.setContent { AutPlayTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            InternetMetadataDiscoverySection(query, kind, 1, InternetMusicUiSession(BINDING, port, work))
        } } }
    }
    private fun waitTag(tag: String) { compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() } }
    private fun click(tag: String) { waitTag(tag); compose.onNodeWithTag(tag).performScrollTo().performClick() }

    private data class SourceRequest(val query: String, val operationId: String, val contextId: String?)
    private data class WorkRequest(val profile: String, val search: String, val candidate: String, val download: Boolean)
    private class FakeWork : InternetMusicUiWork {
        val requests = CopyOnWriteArrayList<WorkRequest>()
        val values = mutableMapOf<String, MutableStateFlow<InternetMusicWorkStatus>>()
        override fun states(searchId: String, candidateId: String): Flow<InternetMusicWorkStatus> = values.getOrPut(searchId) { MutableStateFlow(InternetMusicWorkStatus()) }
        override fun enqueue(profileId: String, searchId: String, candidateId: String, download: Boolean) { requests += WorkRequest(profileId, searchId, candidateId, download) }
    }
    private class FakePort : InternetMetadataDiscoveryPort {
        override suspend fun catalogueTrackReference(contextId: String): CatalogueTrackReference = error("unexpected materialization")
        val selections = CopyOnWriteArrayList<JsonObject>()
        val searches = CopyOnWriteArrayList<SourceRequest>()
        val pages = CopyOnWriteArrayList<String>()
        val releaseOffsets = CopyOnWriteArrayList<Int>()
        var discovery: suspend (String, InternetMetadataDiscoveryKind, Int) -> InternetMetadataDiscoveryPage = { _, _, _ -> error("Unexpected discovery") }
        var releaseTracks: suspend (String, Int) -> InternetMetadataDiscoveryPage = { _, _ -> error("Unexpected release navigation") }
        var artistTracks: suspend (String, Int) -> InternetMetadataDiscoveryPage = { _, _ -> error("Unexpected artist navigation") }
        var artistReleases: suspend (String, Int) -> InternetMetadataDiscoveryPage = { id, offset -> artistTracks(id, offset) }
        var hydrate: suspend (MusicCatalogueContextRequest) -> MusicCatalogueContext = { error("Unexpected context admission") }
        var source: suspend (String, String, String?) -> InternetMusicSearch = { _, _, _ -> error("Unexpected source search") }
        override suspend fun discoverMusic(query: String, kind: InternetMetadataDiscoveryKind, limit: Int, offset: Int): InternetMetadataDiscoveryPage {
            assertEquals(25, limit); pages += query; return discovery(query, kind, offset)
        }
        override suspend fun discoveryArtistReleases(id: String, limit: Int, offset: Int): InternetMetadataDiscoveryPage {
            assertEquals(25, limit)
            return artistReleases(id, offset)
        }

        override suspend fun discoveryArtistTracks(id: String, limit: Int, offset: Int): InternetMetadataDiscoveryPage {
            assertEquals(25, limit); return artistTracks(id, offset)
        }
        override suspend fun discoveryReleaseTracks(id: String, limit: Int, offset: Int): InternetMetadataDiscoveryPage {
            assertEquals(25, limit); releaseOffsets += offset; return releaseTracks(id, offset)
        }
        override suspend fun createMusicCatalogueContext(selection: MusicCatalogueContextRequest): MusicCatalogueContext {
            selections += selection.document(); return hydrate(selection)
        }
        override suspend fun searchInternetMusic(query: String, operationId: String, catalogueContextId: String?): InternetMusicSearch {
            searches += SourceRequest(query, operationId, catalogueContextId); return source(query, operationId, catalogueContextId)
        }
    }

    private fun release(title: String = "Selected edition"): JsonObject = card("release", RELEASE, title, RELEASE, null, null)
    private fun artist(title: String): JsonObject = card("artist", ARTIST, title, null, null, null)
    private fun track(id: String, position: Int): JsonObject = card("release_track", id, "Song", RELEASE, RECORDING, position)
    private fun card(entity: String, id: String, title: String, releaseId: String?, recordingId: String?, position: Int?): JsonObject = buildJsonObject {
        put("id", "musicbrainz:$entity:$id"); put("entity_type", entity); put("entity_id", id); put("title", title)
        put("artist", if (entity == "artist") JsonNull else JsonPrimitive("Performer"))
        put("release_id", releaseId?.let(::JsonPrimitive) ?: JsonNull); put("recording_id", recordingId?.let(::JsonPrimitive) ?: JsonNull)
        put("release_date", if (entity == "artist") JsonNull else JsonPrimitive("2001")); put("country", JsonNull); put("disambiguation", JsonNull)
        put("duration_ms", JsonNull); put("disc_number", position?.let { JsonPrimitive(1) } ?: JsonNull)
        put("track_number", position?.let(::JsonPrimitive) ?: JsonNull)
        put("recording_title", if (entity == "release_track") JsonPrimitive("Song (Live)") else JsonNull)
        put("source", "MusicBrainz"); put("availability", "METADATA_ONLY"); put("acquisition_allowed", false)
        put("can_browse_tracks", entity in setOf("release", "artist"))
        put("download_search_query", if (entity in setOf("release_track", "recording")) JsonPrimitive("Performer Song (Live)") else JsonNull)
    }
    private fun page(cards: List<JsonObject>, offset: Int = 0, total: Int = cards.size, next: Int? = null,
        truncated: Boolean = false): InternetMetadataDiscoveryPage = InternetMetadataDiscoveryCodec.decode(buildJsonObject {
        put("contract_version", "music-discovery-v1"); put("source", "MusicBrainz"); put("source_scope", "INTERNET")
        put("availability", "METADATA_ONLY"); put("acquisition_allowed", false)
        put("capabilities", buildJsonObject { put("direct_acquisition", false); put("track_source_search", true) })
        put("items", JsonArray(cards)); put("limit", 25); put("offset", offset); put("total_count", total)
        put("next_offset", next?.let(::JsonPrimitive) ?: JsonNull); put("truncated", truncated)
    })
    private fun receipt(request: MusicCatalogueContextRequest, id: String): MusicCatalogueContext = MusicCatalogueContextCodec.decode(buildJsonObject {
        put("contract_version", "music-catalogue-context-v1"); put("catalogue_context_id", id)
        put("expires_at", Instant.now().plusSeconds(3600).toString()); put("source", "MusicBrainz")
        put("availability", "METADATA_ONLY"); put("acquisition_allowed", false)
        put("lookup_metadata", buildJsonObject {
            put("schema_version", 1); put("entity_type", request.entity.wireValue); put("entity_id", request.entityId)
            put("recording_mbid", RECORDING); put("release_mbid", request.releaseId?.let(::JsonPrimitive) ?: JsonNull)
            put("title", "Song (Live)"); put("artist", "Performer")
            put("album", if (request.releaseId == null) JsonNull else JsonPrimitive("Selected edition"))
            put("release_date", if (request.releaseId == null) JsonNull else JsonPrimitive("2001"))
            put("duration_ms", JsonNull); put("disc_number", if (request.releaseId == null) JsonNull else JsonPrimitive(1))
            put("track_number", if (request.releaseId == null) JsonNull else JsonPrimitive(if (request.entityId == TRACK_TWO) 2 else 1))
            put("recording_title", "Song (Live)"); put("disambiguation", JsonNull)
        })
    })
    private fun expired(): ServerFeatureHttpException = ServerFeatureHttpException.from(409,
        """{"error":{"code":"music_catalogue_context_expired","retryable":false}}""")
    private companion object {
        const val AGENT_THREE = "agent-2123456789abcdef0123456789abcdef"
        const val AGENT_TWO = "agent-1123456789abcdef0123456789abcdef"
        const val AGENT = "agent-0123456789abcdef0123456789abcdef"
        const val ARTIST = "00000000-0000-0000-0000-000000000001"
        const val RELEASE = "00000000-0000-0000-0000-000000000002"
        const val RECORDING = "00000000-0000-0000-0000-000000000003"
        const val TRACK_ONE = "00000000-0000-0000-0000-000000000004"
        const val TRACK_TWO = "00000000-0000-0000-0000-000000000005"
        const val CONTEXT_ONE = "00000000-0000-0000-0000-000000000011"
        const val CONTEXT_TWO = "00000000-0000-0000-0000-000000000012"
        const val OTHER_USER = "00000000-0000-0000-0000-000000000024"
        const val OTHER_DEVICE = "00000000-0000-0000-0000-000000000025"
        val BINDING = ClientEventBinding(UserId("00000000-0000-0000-0000-000000000021"),
            DeviceId("00000000-0000-0000-0000-000000000022"), ServerProfileId("00000000-0000-0000-0000-000000000023"))
    }
}
