package app.autplay.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.albumDocumentKey
import app.autplay.application.artist.ArtistAppearance
import app.autplay.application.artist.ArtistDetail
import app.autplay.application.artist.ArtistId
import app.autplay.application.artist.ArtistKey
import app.autplay.application.artist.ArtistLocalTarget
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.sync.ClientEventBinding
import app.autplay.artistOverviewCacheKey
import app.autplay.artistRankingCacheKey
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.ListeningEventEntity
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.rememberArtistOverview
import app.autplay.rememberArtistRanking
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Two processes on a disposable QA install. Disconnect the fixture before the cached phase. */
class DiscoveryHttpDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun id(number: Int): String = "11700000-0000-4000-8000-" + number.toString().padStart(12, '0')
    private val owner = ClientEventBinding(UserId(id(91)), DeviceId(id(92)), ServerProfileId(id(93)))
    private val artist = id(1)
    private val album = id(2)
    private val artistTitle = "Nova Atlas"
    private val albumTitle = "Nova Passage"
    private val search = mutableStateOf(LibrarySearchKind.Artist)
    private val detail = mutableStateOf<DetailTarget?>(null)
    private val artistTag = "catalogue-card-musicbrainz:artist:$artist"
    private val albumTag = "catalogue-card-musicbrainz:release:$album"

    @Test fun searchOpensRankedArtistAndTheSameEditionFromBothResults() {
        val phase = InstrumentationRegistry.getArguments().getString("discoveryHttp")
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" && phase in setOf("live", "cached"))
        val settings = applicationNonSecretSettingsStore(context)
        val profile = owner.serverProfileId
        val origin = "http://127.0.0.1:18542"
        val current = runBlocking { settings.settings.first() }
        val fresh = phase == "live"
        if (fresh) {
            check(current.activeServerProfileId == null && current.activeUserId == null &&
                current.portableAccountId == null && !context.getDatabasePath(AutPlayDatabase.DATABASE_NAME).exists())
            runBlocking {
                AndroidKeystoreCredentialStore(context).write(profile,
                    SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("qa-discovery", null, 0)))
                settings.update(NonSecretSettings(activeServerProfileId = profile, activeUserId = owner.userId,
                    deviceId = owner.deviceId, serverBaseUrl = origin, streamBaseUrl = origin))
            }
        } else {
            check(current.activeServerProfileId == profile && current.activeUserId == owner.userId &&
                current.deviceId == owner.deviceId && current.serverBaseUrl == origin)
        }
        val db = AutPlayRuntime.database(context)
        if (fresh) runBlocking {
            val now = System.currentTimeMillis()
            db.libraryDao().upsertTrackRef(UserTrackRefEntity(id(51), null, null, null, "UNRESOLVED",
                "Saved Northbound", artistTitle, null, 183_000, null, "CLEAN", 1, 0, 1, 1, null, profile.value))
            val metadata = """{"revision":1,"state":"READY","fields":{"mb_recording_id":"${id(11)}"}}"""
            db.trackMetadataDao().upsert(TrackMetadataEntity(profile.value, id(51), 1, metadata, null, now))
            db.historyDao().insert(ListeningEventEntity(id(61), id(51), null, now, 45_000, 183_000, null,
                "ORGANIC", "GENERAL", null, "NONE", false, "CLEAN", now, serverProfileId = profile.value))
        }
        val dao = db.catalogProjectionDao()
        val user = owner.userId.value
        val keys = listOf("$user:search:artist:0:Nova", "$user:search:album:0:Nova",
            app.autplay.artistCatalogCacheKey(user, artist, true, 0),
            artistRankingCacheKey(user, artist), artistRankingCacheKey(user, id(31)), artistOverviewCacheKey(user, artist),
            albumDocumentKey(owner, album, null, albumTitle, artistTitle, null))
        fun pages() = runBlocking { keys.associateWith { dao.catalogPage(profile.value, it) } }
        val before = pages()
        check(before.values.all { (it == null) == fresh })
        compose.setContent {
            AutPlayTheme(artworkSettings = NonSecretSettings()) {
                Surface(Modifier.fillMaxSize()) {
                    val target = detail.value
                    val open: (DetailTarget) -> Unit = { detail.value = it }
                    key(target, search.value) {
                        if (target == null) {
                            SearchProductScreen(
                                SearchScreenUiState("Nova", emptyList(), searched = true,
                                    vaultAvailable = true, kind = search.value),
                                PaddingValues(0.dp), onQueryChange = {}, onSearch = {}, onPlay = {},
                                showQueryField = false, automaticInternet = true, onOpenCatalog = open)
                        } else if (target.kind == DetailKind.Artist || target.kind == DetailKind.ArtistTracks) {
                            LibraryArtist(target, open)
                        } else {
                            val mbid = target.stableId.takeIf { target.kind == DetailKind.CatalogArtistTracks }
                            val release = target.stableId.takeIf { target.kind == DetailKind.CatalogRelease }
                            val ranking = rememberArtistRanking(context, owner, mbid, name = target.label)
                            val overview = rememberArtistOverview(context, owner, mbid)
                            val edition = rememberAlbumTracklist(context, owner, release, release,
                                target.label, target.albumArtist, null)
                            CoreProductDetailScreen(CoreProductDetailUiState(target,
                                publicCounts = ranking.publicCounts.takeIf { ranking.artistMbid == mbid }.orEmpty(),
                                serverOverview = overview.page, overviewLoading = overview.loading,
                                albumTracklist = edition), onOpenDetail = open)
                        }
                    }
                }
            }
        }

        waitFor(hasTestTag(artistTag))
        browse("artist", artist)
        compose.runOnIdle {
            assertEquals(DetailKind.CatalogArtistTracks, detail.value?.kind)
            assertEquals(artist, detail.value?.stableId)
            assertEquals(artistTitle, detail.value?.label)
        }
        verifyRanking()
        compose.runOnIdle { detail.value = DetailTarget(DetailKind.Artist, id(31), artistTitle) }
        verifyPreviewAndFullList()
        compose.runOnIdle { detail.value = null }
        waitFor(hasTestTag(artistTag))
        val albums = hasText(context.getString(R.string.library_section_albums)) and hasAnyAncestor(hasTestTag(artistTag))
        compose.onNode(albums).performScrollTo().performClick()
        verifyEdition()
        compose.runOnIdle { detail.value = null; search.value = LibrarySearchKind.Album }
        verifyEdition()

        runBlocking {
            withTimeout(8_000) {
                for (key in keys) while (dao.catalogPage(profile.value, key) == null) delay(100)
            }
        }
        if (!fresh) assertEquals(before, pages())
    }

    @Composable
    private fun LibraryArtist(target: DetailTarget, open: (DetailTarget) -> Unit) {
        val summary = ArtistSummary(ArtistKey(owner.serverProfileId, ArtistId(target.stableId)),
            artistTitle, null, null, null, null, null)
        val rank = rememberArtistRanking(context, owner, target.stableId, summary)
        val overview = rememberArtistOverview(context, owner, rank.artistMbid)
        val page = overview.page ?: return
        check(page.libraryArtistId == target.stableId)
        val local = listOf(
            ArtistAppearance(null, "RECORDING", ServerId(id(42)), "Daybreak", ArtistLocalTarget.Track(id(52))),
            ArtistAppearance(null, "RECORDING", ServerId(id(41)), "Northbound", ArtistLocalTarget.Track(id(51))),
        )
        check(rank.libraryRecordings == mapOf(id(11) to id(41), id(12) to id(42)))
        CoreProductDetailScreen(CoreProductDetailUiState(target, artist = ArtistDetail(summary, emptyList()),
            artistMbid = rank.artistMbid, artistAppearances = local, publicRecordings = page.tracks.items,
            publicCounts = rank.publicCounts, libraryRecordings = rank.libraryRecordings, ranking = rank.counts),
            onOpenDetail = open)
    }

    private fun verifyPreviewAndFullList() {
        val list = compose.onNodeWithTag("collection-details")
        val expected = listOf("Northbound", "Daybreak", "After Hours")
        fun checkRows() {
            val positions = expected.mapIndexed { i, title ->
                val tag = "artist-track-${id(listOf(41, 42, 13)[i])}"
                val row = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode()
                // A catalogue-only row has no play action to merge its descendants.
                val texts = compose.onAllNodes(hasAnyAncestor(hasTestTag(tag)) and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
                    .fetchSemanticsNodes().flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }
                    .filterNot { it == context.getString(R.string.ui_library_refresh_track_actions) }
                assertEquals(listOf(title, artistTitle), texts)
                row.positionInRoot.y
            }
            assertTrue(positions.zipWithNext().all { (first, next) -> first < next })
        }
        waitFor(hasTestTag("artist-header"))
        list.performScrollToNode(hasTestTag("artist-track-preview"))
        compose.onNodeWithTag("artist-track-preview").performScrollTo()
        checkRows()
        val heading = context.getString(R.string.catalog_popular_tracks)
        list.performScrollToNode(hasText(heading))
        compose.onNodeWithText(heading).performClick()
        compose.runOnIdle { assertEquals(DetailKind.ArtistTracks, detail.value?.kind) }
        // Opening the full list remounts both readers. Wait for Room and the new layout.
        waitFor(hasTestTag("collection-details"))
        list.performScrollToIndex(0)
        compose.waitUntil(10_000) {
            listOf(41, 42, 13).all { compose.onNodeWithTag("artist-track-${id(it)}").isDisplayed() }
        }
        compose.onNodeWithTag("artist-track-preview").assertDoesNotExist()
        checkRows()
    }

    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(20_000) { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun browse(kind: String, stableId: String) {
        val button = "catalogue-browse-musicbrainz:$kind:$stableId"
        waitFor(hasTestTag(button) and isEnabled())
        compose.onNodeWithTag(button).performScrollTo().assertIsEnabled().performClick()
    }

    private fun verifyRanking() {
        // Make sure Room has supplied the matching history before checking for redundant badges.
        waitFor(hasText(context.getString(R.string.detail_artist_popular)))
        waitFor(hasText("Saved Northbound"))
        compose.onNodeWithText("Saved Northbound").performScrollTo().assertIsDisplayed()
        // The overview can arrive before the ranking. The fixture returns the reverse order.
        val expected = listOf("Northbound", "Daybreak", "After Hours")
        val songs = compose.onAllNodes(hasText("Northbound") or hasText("Daybreak") or hasText("After Hours"),
            useUnmergedTree = true)
        compose.waitUntil(20_000) {
            songs.fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].single().text } == expected
        }
        for ((index, title) in expected.withIndex()) {
            val card = hasTestTag("catalogue-card-musicbrainz:recording:${id(11 + index)}")
            compose.onNode(card).performScrollTo()
            compose.onNode(hasText(title) and hasAnyAncestor(card), useUnmergedTree = true).assertIsDisplayed()
            val metadata = compose.onAllNodes(hasAnyAncestor(card) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and !hasAnyAncestor(hasClickAction()),
                useUnmergedTree = true).fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].single().text }
            assertEquals(listOf(title, artistTitle), metadata.filterNot { it == "2025" })
        }
    }

    private fun verifyEdition() {
        waitFor(hasTestTag(albumTag))
        browse("release", album)
        compose.runOnIdle {
            assertEquals(DetailKind.CatalogRelease, detail.value?.kind)
            assertEquals(album, detail.value?.stableId)
            assertEquals(albumTitle, detail.value?.label)
            assertEquals(artistTitle, detail.value?.albumArtist)
        }
        val list = compose.onNodeWithTag("collection-details")
        waitFor(hasTestTag("edition-position-0"))
        list.performScrollToIndex(0)
        compose.onNodeWithTag("collection-artwork").assertIsDisplayed()
        for ((index, title) in listOf("Northbound", "Daybreak", "Northbound").withIndex()) {
            val row = hasTestTag("edition-position-$index")
            list.performScrollToNode(row)
            compose.onNode(hasText(title) and hasAnyAncestor(row), useUnmergedTree = true).assertIsDisplayed()
        }
        compose.onNodeWithTag("edition-position-3").assertDoesNotExist()
    }
}
