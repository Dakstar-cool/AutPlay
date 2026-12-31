package app.autplay.ui

import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.ArtistCatalogIssue
import app.autplay.R
import app.autplay.artistRankingCacheKey
import app.autplay.localizedAppContext
import app.autplay.rememberArtistRanking
import app.autplay.application.artist.*
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.entity.CatalogPage
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.UserId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import app.autplay.domain.ServerId
import app.autplay.domain.ServerProfileId
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import app.autplay.application.server.InternetMetadataDiscoveryCodec
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.first
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CatalogArtistScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun artistLoadingUsesOnlyTheUpperProgressBar() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val profile = ServerProfileId(UUID.randomUUID().toString())
        val id = UUID.randomUUID().toString()
        val summary = ArtistSummary(ArtistKey(profile, ArtistId(id)), "Artist", null, null, null, null, null)
        var state by mutableStateOf(CoreProductDetailUiState(DetailTarget(DetailKind.Artist, id), loading = true))
        compose.setContent { AutPlayTheme { CoreProductDetailScreen(state) } }
        fun assertOnlyProgress() {
            compose.onAllNodesWithTag("artist-metadata-progress").assertCountEquals(1)
            compose.onNodeWithText(context.getString(R.string.artist_metadata_loading)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.detail_loading)).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.state_loading_title)).assertDoesNotExist()
        }
        assertOnlyProgress()
        for (kind in listOf(DetailKind.Artist, DetailKind.ArtistTracks, DetailKind.ArtistCollaborations, DetailKind.ArtistAlbums)) {
            compose.runOnIdle {
                state = CoreProductDetailUiState(DetailTarget(kind, id), artist = ArtistDetail(summary, emptyList()),
                    recordingsLoading = true, albumsLoading = true)
            }
            assertOnlyProgress()
        }
        compose.runOnIdle { state = state.copy(recordingsLoading = false, albumsLoading = false) }
        compose.onNodeWithTag("artist-metadata-progress").assertDoesNotExist()
        compose.runOnIdle { state = CoreProductDetailUiState(DetailTarget(DetailKind.Release, id), loading = true) }
        compose.onNodeWithTag("artist-metadata-progress").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.detail_loading)).assertIsDisplayed()
    }

    @Test fun explicitArtistSubscriptionSurvivesReopeningWithoutHistory() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        org.junit.Assume.assumeTrue(context.packageName == "app.autplay.qa.musicshare")
        val settings = applicationNonSecretSettingsStore(context)
        val before = runBlocking { settings.settings.first() }
        check(before.activeServerProfileId == null)
        val credentials = AndroidKeystoreCredentialStore(context)
        fun id() = UUID.randomUUID().toString()
        val profile = ServerProfileId(id())
        val owner = UserId(id())
        val device = DeviceId(id())
        val artist = id()
        val revision = id()
        val binding = ClientEventBinding(owner, device, profile)
        val visible = mutableStateOf(true)
        val following = java.util.concurrent.atomic.AtomicBoolean()
        val writes = java.util.concurrent.atomic.AtomicInteger()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl?.encodedPath != "/api/v1/music/discovery/artist-subscriptions/$artist" ||
                        request.getHeader("Authorization") != "Bearer qa-follow") {
                        return MockResponse().setResponseCode(404)
                    }
                    if (request.method == "PUT") {
                        val change = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        val add = change.getValue("subscribed").jsonPrimitive.boolean
                        if (!add && change["expected"] != JsonPrimitive(revision)) {
                            return MockResponse().setResponseCode(409)
                        }
                        following.set(add)
                        writes.incrementAndGet()
                    }
                    return MockResponse().setBody(buildJsonObject {
                        put("artist_mbid", artist)
                        put("subscription_id", if (following.get()) JsonPrimitive(revision) else JsonNull)
                    }.toString())
                }
            }
            val profileSettings = NonSecretSettings(activeServerProfileId = profile, activeUserId = owner,
                deviceId = device, serverBaseUrl = server.url("/").toString().trimEnd('/'))
            val summary = ArtistSummary(ArtistKey(profile, ArtistId(artist)), "QA Artist", null, null, null, null, null)
            val button = hasTestTag("artist-subscription")
            fun waitFor(subscribed: Boolean) {
                val match = button and isEnabled() and (if (subscribed) isSelected() else isNotSelected())
                compose.waitUntil(8_000) { compose.onAllNodes(match).fetchSemanticsNodes().size == 1 }
                compose.onNode(match).assertIsDisplayed()
            }
            try {
                runBlocking {
                    credentials.write(profile, SessionCredentialEnvelopeCodec.encode(
                        SessionCredentialEnvelope("qa-follow", null, 0)))
                    settings.update(profileSettings)
                }
                compose.setContent {
                    if (visible.value) AutPlayTheme(artworkSettings = profileSettings) {
                        val follow = app.autplay.rememberArtistSubscription(context, binding, artist)
                        CoreProductDetailScreen(CoreProductDetailUiState(
                            DetailTarget(DetailKind.Artist, artist), artist = ArtistDetail(summary, emptyList()),
                            artistSubscription = follow,
                        ))
                    }
                }
                waitFor(false)
                assertEquals(0, writes.get())
                compose.onNode(button).performClick()
                waitFor(true)
                compose.runOnIdle { visible.value = false }
                compose.onNode(button).assertDoesNotExist()
                compose.runOnIdle { visible.value = true }
                waitFor(true)
                assertEquals(1, writes.get())
                compose.onNode(button).performClick()
                waitFor(false)
                assertEquals(2, writes.get())
                assertTrue(!following.get())
            } finally {
                compose.runOnIdle { visible.value = false }
                runBlocking {
                    settings.update(before)
                    credentials.clear(profile)
                }
            }
        }
    }

    @Test fun memberFixesASavedCoverAndOwnerSeesTheLockedPortrait() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = applicationNonSecretSettingsStore(context)
        val previous = runBlocking { preferences.settings.first() }
        val credentials = AndroidKeystoreCredentialStore(context)
        val artist = UUID.randomUUID().toString()
        val track = UUID.randomUUID().toString()
        val width = 640
        val random = kotlin.random.Random(1)
        val pixels = IntArray(width * width) { random.nextInt() or 0xff000000.toInt() }
        val bytes = java.io.ByteArrayOutputStream().use { output ->
            android.graphics.Bitmap.createBitmap(pixels, width, width, android.graphics.Bitmap.Config.ARGB_8888)
                .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)
            output.toByteArray()
        }
        assertTrue(bytes.size in 1_048_577..2_097_152)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        val chosen = java.util.concurrent.atomic.AtomicBoolean()
        val ownerRead = java.util.concurrent.atomic.AtomicBoolean()
        val prefix = "/api/v1/music/discovery/artist-portraits"
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val token = request.getHeader("Authorization")
                    return when (request.method to request.requestUrl?.encodedPath) {
                        "GET" to "$prefix/access" -> MockResponse().setBody(
                            """{"can_edit":${!chosen.get()},"locked":${chosen.get()}}""",
                        )
                        "GET" to "$prefix/$artist/choices" -> MockResponse().setBody(
                            buildJsonObject {
                                putJsonArray("items") {
                                    add(buildJsonObject {
                                        put("track_ref_id", track)
                                        put("sha256", sha)
                                        put("title", "Saved track cover")
                                    })
                                }
                                put("selected_sha256", if (chosen.get()) JsonPrimitive(sha) else JsonNull)
                                put("locked", chosen.get())
                                put("next_offset", JsonNull)
                            }.toString(),
                        )
                        "GET" to "/api/v1/music/user-tracks/$track/artwork/$sha" ->
                            MockResponse().setBody(Buffer().write(bytes))
                        "PUT" to "$prefix/$artist" -> {
                            val document = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                            if (token != "Bearer portrait-member" || document["sha256"]?.jsonPrimitive?.content != sha) {
                                return MockResponse().setResponseCode(403)
                            }
                            if (chosen.compareAndSet(false, true)) MockResponse().setResponseCode(204)
                            else MockResponse().setResponseCode(409)
                        }
                        "GET" to "$prefix/$artist/image" -> if (chosen.get()) {
                            if (token == "Bearer portrait-owner") ownerRead.set(true)
                            MockResponse().setBody(Buffer().write(bytes))
                        } else MockResponse().setResponseCode(204)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            fun profile() = NonSecretSettings(
                activeServerProfileId = ServerProfileId(UUID.randomUUID().toString()),
                activeUserId = UserId(UUID.randomUUID().toString()),
                deviceId = DeviceId(UUID.randomUUID().toString()),
                serverBaseUrl = server.url("/").toString().trimEnd('/'),
            )
            val owner = profile()
            val member = profile()
            val active = mutableStateOf(member)
            fun bind(settings: NonSecretSettings, token: String) = runBlocking {
                credentials.write(requireNotNull(settings.activeServerProfileId),
                    SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope(token, null, 0)))
                preferences.update(settings)
            }

            try {
                bind(member, "portrait-member")
                compose.setContent {
                    AutPlayTheme(artworkSettings = active.value) {
                        ArtistHeader("Fixture Artist", libraryArtistId = artist)
                    }
                }
                compose.waitUntil(8_000) {
                    compose.onAllNodesWithTag("artist-portrait-menu").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("artist-portrait-menu").assertIsDisplayed().performClick()
                compose.onNodeWithTag("artist-portrait-edit").assertIsDisplayed().performClick()
                compose.waitUntil(8_000) {
                    compose.onAllNodes(hasText("Saved track cover") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Saved track cover").performClick()
                compose.onNodeWithTag("artist-portrait-save").performClick()
                compose.waitUntil(8_000) {
                    chosen.get() && compose.onAllNodesWithTag("artist-banner-art").fetchSemanticsNodes().isNotEmpty()
                }

                compose.onNodeWithTag("artist-portrait-menu").assertDoesNotExist()

                bind(owner, "portrait-owner")
                compose.runOnIdle { active.value = owner }
                compose.waitUntil(8_000) {
                    ownerRead.get() && compose.onAllNodesWithTag("artist-banner-art").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("artist-banner-art").assertIsDisplayed()
                compose.onNodeWithTag("artist-portrait-menu").assertDoesNotExist()
            } finally {
                runBlocking {
                    preferences.update(previous)
                    credentials.clear(requireNotNull(owner.activeServerProfileId))
                    credentials.clear(requireNotNull(member.activeServerProfileId))
                }
            }
        }
    }

    @Test fun slowAlbumLookupDisplaysTheFirstResponseWithoutRetrying() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = applicationNonSecretSettingsStore(context)
        val previous = runBlocking { settings.settings.first() }
        val credentials = AndroidKeystoreCredentialStore(context)
        val profile = ServerProfileId(UUID.randomUUID().toString())
        val binding = app.autplay.application.sync.ClientEventBinding(
            UserId(UUID.randomUUID().toString()), DeviceId(UUID.randomUUID().toString()), profile,
        )
        val release = UUID.randomUUID().toString()
        val key = app.autplay.albumDocumentKey(binding, release, null, null, null, null)
        val dao = app.autplay.AutPlayRuntime.database(context).catalogProjectionDao()
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val mounted = mutableStateOf(true)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl?.encodedPath != "/api/v1/music/discovery/album-tracklist") {
                        return MockResponse().setResponseCode(404)
                    }
                    requests.incrementAndGet()
                    return MockResponse().setHeadersDelay(12, java.util.concurrent.TimeUnit.SECONDS)
                        .setBody("""{"source":"musicbrainz","id":"$release","tracks":[{"title":"Edition track"}]}""")
                }
            }
            server.start()
            try {
                runBlocking {
                    credentials.write(profile, SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("album-test", null, 0)))
                    settings.update(NonSecretSettings(activeServerProfileId = profile, activeUserId = binding.userId,
                        deviceId = binding.deviceId, serverBaseUrl = server.url("/").toString().trimEnd('/')))
                }
                compose.setContent {
                    if (mounted.value) {
                        val album = rememberAlbumTracklist(context, binding, release, release, null, null, null)
                        if (album?.failed == true) androidx.compose.material3.Text("Lookup failed")
                        album?.result?.tracks?.forEach { androidx.compose.material3.Text(it.title) }
                    }
                }
                compose.waitUntil(22_000) {
                    compose.onAllNodes(hasText("Edition track") or hasText("Lookup failed")).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Lookup failed").assertDoesNotExist()
                compose.onNodeWithText("Edition track").assertIsDisplayed()
                assertEquals(1, requests.get())
            } finally {
                compose.runOnIdle { mounted.value = false }
                compose.waitForIdle()
                runBlocking {
                    settings.update(previous)
                    credentials.clear(profile)
                    dao.deleteCatalogPage(profile.value, key)
                }
            }
        }
    }

    @Test fun reopenedIceNineKillsAlbumShowsStoredTracksWithNoServerConnection() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val profile = ServerProfileId(UUID.randomUUID().toString())
        val owner = app.autplay.domain.UserId(UUID.randomUUID().toString())
        val binding = app.autplay.application.sync.ClientEventBinding(owner,
            app.autplay.domain.DeviceId(UUID.randomUUID().toString()), profile)
        val dao = app.autplay.AutPlayRuntime.database(context).catalogProjectionDao()
        val release = UUID.randomUUID().toString()
        val key = "${owner.value}:tracklist:" + app.autplay.application.server.albumTracklistKey(release, null, null, null, null)
        val mounted = mutableStateOf(true)
        kotlinx.coroutines.runBlocking {
            val revision = dao.observeAlbumLibraryRevision(profile.value).first()
            val page = buildJsonObject {
                put("revision", revision)
                putJsonObject("page") {
                    put("source", "musicbrainz"); put("id", release)
                    putJsonArray("tracks") { addJsonObject { put("title", "Carol of the Bells") } }
                }
            }
            dao.putCatalogPage(app.autplay.data.local.entity.CatalogPage(profile.value, key, page.toString(), System.currentTimeMillis()))
        }
        try {
            compose.setContent {
                if (mounted.value) {
                    val state = rememberAlbumTracklist(context, binding, release, release, "A Very Vicious Christmas", "Ice Nine Kills", null)
                    state?.result?.tracks?.forEach { androidx.compose.material3.Text(it.title) }
                }
            }
            repeat(2) { visit ->
                if (visit > 0) compose.runOnIdle { mounted.value = true }
                compose.waitUntil(8_000) { compose.onAllNodesWithText("Carol of the Bells").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Carol of the Bells").assertIsDisplayed()
                compose.runOnIdle { mounted.value = false }
                compose.waitForIdle()
            }
        } finally { kotlinx.coroutines.runBlocking { dao.deleteCatalogPage(profile.value, key) } }
    }

    @Test fun iceNineKillsPortraitUsesInitialsThenSurvivesARepeatOpen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString()
        val file = java.io.File(context.filesDir, "artist-portraits/$id")
        val mounted = mutableStateOf(true)
        val catalogId = mutableStateOf(id)
        val pageKey = mutableStateOf(id)
        val settings = app.autplay.data.settings.NonSecretSettings(
            activeServerProfileId = ServerProfileId(UUID.randomUUID().toString()),
            activeUserId = app.autplay.domain.UserId(UUID.randomUUID().toString()),
            deviceId = app.autplay.domain.DeviceId(UUID.randomUUID().toString()))
        try {
            compose.setContent { AutPlayTheme(artworkSettings = settings) {
                if (mounted.value) ArtistHeader(
                    "Ice Nine Kills", artistMbid = catalogId.value, artistKey = pageKey.value,
                )
            } }
            compose.onNodeWithText("IN").assertIsDisplayed()
            compose.runOnIdle { mounted.value = false }
            compose.waitForIdle()
            file.parentFile!!.mkdirs()
            val image = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
            val bytes = java.io.ByteArrayOutputStream().use { output ->
                image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)
                output.toByteArray()
            }
            val credit = """{"provider":"Wikimedia Commons","source":"https://commons.wikimedia.org/wiki/File:Portrait.jpg","author":"Test photographer","license":"CC BY-SA 4.0","license_url":"https://creativecommons.org/licenses/by-sa/4.0/"}"""
            java.io.DataOutputStream(file.outputStream()).use {
                it.writeLong(System.currentTimeMillis())
                it.writeUTF(java.util.Base64.getEncoder().encodeToString(credit.toByteArray()))
                it.writeInt(bytes.size)
                it.write(bytes)
            }
            compose.runOnIdle { mounted.value = true }
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("artist-banner-art").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("artist-banner-art").assertIsDisplayed()
            compose.onNodeWithText("Test photographer").assertIsDisplayed()
            compose.runOnIdle { catalogId.value = UUID.randomUUID().toString() }
            compose.onNodeWithTag("artist-banner-art").assertIsDisplayed()
            compose.onNodeWithText("Test photographer").assertIsDisplayed()
            compose.runOnIdle { pageKey.value = UUID.randomUUID().toString() }
            compose.onNodeWithTag("artist-banner-art").assertDoesNotExist()
            compose.runOnIdle {
                catalogId.value = id
                pageKey.value = id
                mounted.value = false
            }
            compose.waitForIdle()
            compose.runOnIdle { mounted.value = true }
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("artist-banner-art").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("artist-banner-art").assertIsDisplayed()
        } finally { file.delete() }
    }

    @Test fun albumCoverSurvivesLeavingCompositionWithoutReadingTheFileAgain() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString()
        val file = java.io.File(context.cacheDir, "catalog-art/$id")
        file.parentFile!!.mkdirs()
        val image = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
        file.outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        val visible = mutableStateOf(true)
        val result = java.util.concurrent.atomic.AtomicReference<android.graphics.Bitmap?>()
        val settings = app.autplay.data.settings.NonSecretSettings(
            activeServerProfileId = ServerProfileId(UUID.randomUUID().toString()),
            activeUserId = app.autplay.domain.UserId(UUID.randomUUID().toString()),
            deviceId = app.autplay.domain.DeviceId(UUID.randomUUID().toString()))
        try {
            compose.setContent { AutPlayTheme(artworkSettings = settings) {
                if (visible.value) {
                    val bitmap = rememberCatalogBitmap(id)
                    SideEffect { result.set(bitmap) }
                }
            } }
            compose.waitUntil(8_000) { result.get() != null }
            val first = result.get()
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            org.junit.Assert.assertTrue(file.delete())
            result.set(null)
            compose.runOnIdle { visible.value = true }
            compose.runOnIdle { org.junit.Assert.assertSame(first, result.get()) }
        } finally { file.delete() }
    }

    @Test fun artistActionsOverlayTheCoverAndPopularTracksComeFirst() {
        val id = UUID.randomUUID().toString()
        val profile = ServerProfileId(UUID.randomUUID().toString())
        val artist = ArtistSummary(ArtistKey(profile, ArtistId(id)), "Example Artist", null, null, null, null, null)
        val album = UUID.randomUUID().toString()
        val recording = UUID.randomUUID().toString()
        val tracks = listOf(
            ArtistAppearance(null, "RECORDING", ServerId(recording), "Heard track",
                ArtistLocalTarget.Track("local-track"), listenCount = 1),
            ArtistAppearance(null, "RELEASE", ServerId(album), "Example album",
                ArtistLocalTarget.Release(album), releaseDate = "2024"),
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var collapsed = false
        compose.setContent { AutPlayTheme {
            CoreProductDetailScreen(CoreProductDetailUiState(
                DetailTarget(DetailKind.Artist, id), artist = ArtistDetail(artist, emptyList()),
                artistAppearances = tracks, collectionLiked = false, artistPlaybackTracks = listOf("local-track"),
            ), onArtistCollapsed = { collapsed = it })
        } }
        val details = compose.onNodeWithTag("collection-details")
        val banner = compose.onNodeWithTag("artist-banner").getUnclippedBoundsInRoot()
        val title = compose.onNode(hasText("Example Artist") and hasAnyAncestor(hasTestTag("artist-header")))
            .getUnclippedBoundsInRoot()
        val play = compose.onNodeWithTag("collection-listen").getUnclippedBoundsInRoot()
        val like = compose.onNodeWithTag("collection-like").getUnclippedBoundsInRoot()
        org.junit.Assert.assertTrue(banner.top < title.top && title.bottom <= play.top && play.bottom <= banner.bottom)
        assertEquals(play.top, like.top)
        val download = hasContentDescription(context.getString(R.string.catalog_download_artist), substring = true)
        compose.waitUntil(5_000) { compose.onAllNodes(download).fetchSemanticsNodes().size == 1 }
        org.junit.Assert.assertTrue(compose.onNode(download).getUnclippedBoundsInRoot().top >= title.bottom)
        app.autplay.saveUiScreenshot("m52-artist-test")
        val sections = listOf(R.string.catalog_popular_tracks, R.string.catalog_latest_release,
            R.string.library_section_albums, R.string.detail_artist_popular)
        for ((index, section) in sections.withIndex()) {
            details.performScrollToIndex(index * 2 + 1)
            compose.onNodeWithText(context.getString(section)).assertIsDisplayed()
        }
        compose.runOnIdle { org.junit.Assert.assertTrue(collapsed) }
        details.performScrollToIndex(0)
        compose.runOnIdle { org.junit.Assert.assertFalse(collapsed) }
    }

    @Test fun artworkUsesThePortraitWhenTheTrackCoverIsMissing() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val artistId = UUID.randomUUID().toString()
        val releaseId = UUID.randomUUID().toString()
        val directory = java.io.File(context.cacheDir, "catalog-art").apply { mkdirs() }
        val portrait = java.io.File(directory, "artist-$artistId")
        val cover = java.io.File(directory, releaseId)
        fun writeImage(file: java.io.File, color: Int) {
            val bitmap = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        writeImage(portrait, android.graphics.Color.BLUE)
        writeImage(cover, android.graphics.Color.RED)
        val settings = app.autplay.data.settings.NonSecretSettings(
            activeServerProfileId = ServerProfileId(UUID.randomUUID().toString()),
            activeUserId = app.autplay.domain.UserId(UUID.randomUUID().toString()),
            deviceId = app.autplay.domain.DeviceId(UUID.randomUUID().toString()))
        var release by mutableStateOf<String?>(null)
        val pixel = java.util.concurrent.atomic.AtomicReference<Int?>()
        try {
            compose.setContent { AutPlayTheme(artworkSettings = settings) {
                val art = rememberTrackOrArtistArtworkBitmap(null, "Example Artist",
                    artistMbid = artistId, releaseMbid = release)
                SideEffect { pixel.set(art?.getPixel(0, 0)) }
            } }
            compose.waitUntil(5_000) { pixel.get() == android.graphics.Color.BLUE }
            compose.runOnIdle { release = releaseId }
            compose.waitUntil(5_000) { pixel.get() == android.graphics.Color.RED }
        } finally {
            portrait.delete()
            cover.delete()
        }
    }

    @Test fun keygenChurchLightAt320dp() = verify("KEYGEN CHURCH", AutPlayThemeMode.Light)
    @Test fun jointArtistDarkAt320dp() = verify("SVRGN", AutPlayThemeMode.Dark)
    @Test fun keygenChurchDarkAt320dp() = verify("KEYGEN CHURCH", AutPlayThemeMode.Dark)
    @Test fun jointArtistLightAt320dp() = verify("RAGETRAIN", AutPlayThemeMode.Light)

    @Test fun artistAlbumsKeepLocalCardsAndDistinguishPartialRefreshFromAnUnavailableCatalogue() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val artist = UUID.randomUUID().toString()
        val album = UUID.randomUUID().toString()
        val profile = ServerProfileId(UUID.randomUUID().toString())
        val summary = ArtistSummary(ArtistKey(profile, ArtistId(artist)), "Artist", null, null, null, null, null)
        val failure = ArtistCatalogIssue.Failure("music_discovery_unavailable")
        val saved = ArtistAppearance(null, "RELEASE", ServerId(album), "Saved album", ArtistLocalTarget.Release(album))
        var retries = 0
        var state by mutableStateOf(CoreProductDetailUiState(
            DetailTarget(DetailKind.Artist, artist), artist = ArtistDetail(summary, emptyList()),
            artistAppearances = listOf(saved), albumIssue = failure, retryAlbums = { retries++ },
        ))
        compose.setContent {
            AutPlayTheme {
                CoreProductDetailScreen(state, onOpenDetail = { state = state.copy(target = it) })
            }
        }
        val details = compose.onNodeWithTag("collection-details")
        val partial = context.getString(R.string.artist_catalogue_refresh_failed)
        val unavailable = context.getString(R.string.music_catalogue_unavailable)
        val retry = context.getString(R.string.music_retry)
        val albums = context.getString(R.string.library_section_albums)
        details.performScrollToNode(hasTestTag("artist-album-$album"))
        compose.onNodeWithTag("artist-album-$album").assertIsDisplayed()
        details.performScrollToNode(hasText(partial))
        compose.onNodeWithText(unavailable).assertDoesNotExist()
        compose.onNodeWithText(retry).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, retries)
            state = state.copy(albumIssue = null, moreArtistAlbums = true)
        }
        compose.onNodeWithText(partial).assertDoesNotExist()
        details.performScrollToNode(hasText(albums))
        compose.onNodeWithText(albums).performClick()
        compose.runOnIdle {
            assertEquals(DetailKind.ArtistAlbums, state.target?.kind)
            state = state.copy(albumIssue = ArtistCatalogIssue.Truncated, moreArtistAlbums = false)
        }
        details.performScrollToNode(hasText(context.getString(R.string.music_catalogue_truncated)))
        compose.onNodeWithText(retry).assertDoesNotExist()
        compose.runOnIdle { state = state.copy(albumIssue = failure, artistAppearances = emptyList()) }
        details.performScrollToNode(hasText(unavailable))
        compose.onNodeWithText(retry).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(2, retries) }
    }

    @Test fun albumCardsKeepTheirSizeWithLongTitlesAndMissingYears() {
        val artist = UUID.randomUUID().toString()
        val profile = ServerProfileId(UUID.randomUUID().toString())
        val summary = ArtistSummary(ArtistKey(profile, ArtistId(artist)), "Artist", null, null, null, null, null)
        val shortId = UUID.randomUUID().toString()
        val longId = UUID.randomUUID().toString()
        val albums = listOf(
            ArtistAppearance(null, "RELEASE", ServerId(shortId), "Тепло",
                ArtistLocalTarget.Release(shortId), releaseDate = "2021"),
            ArtistAppearance(null, "RELEASE", ServerId(longId), "Психи попадают в топ",
                ArtistLocalTarget.Release(longId)),
        )
        compose.setContent {
            AutPlayTheme {
                Box(Modifier.width(320.dp)) {
                    CoreProductDetailScreen(CoreProductDetailUiState(
                        DetailTarget(DetailKind.Artist, artist),
                        artist = ArtistDetail(summary, emptyList()),
                        artistAppearances = albums,
                    ))
                }
            }
        }
        val details = compose.onNodeWithTag("collection-details")
        details.performScrollToNode(hasTestTag("artist-album-$shortId"))
        val short = compose.onNodeWithTag("artist-album-$shortId").getUnclippedBoundsInRoot()
        val long = compose.onNodeWithTag("artist-album-$longId").getUnclippedBoundsInRoot()
        assertEquals(short.width, long.width)
        assertEquals(short.height, long.height)
        assertEquals(short.top, long.top)
    }

    @Test fun popularTrackCreditsFitOneLineAndOpenTheTappedArtist() {
        val profile = ServerProfileId(UUID.randomUUID().toString())
        fun performer(name: String) = ArtistSummary(ArtistKey(profile, ArtistId(UUID.randomUUID().toString())),
            name, null, null, null, null, null)
        val apashe = performer("Apashe")
        val panther = performer("Panther")
        val recording = ArtistAppearance(null, "RECORDING", null, "Battle Royale (VIP)",
            ArtistLocalTarget.Track("track"), performers = listOf(apashe, panther))
        var opened: DetailTarget? = null
        compose.setContent {
            AutPlayTheme {
                Box(Modifier.width(320.dp)) {
                    CoreProductDetailScreen(CoreProductDetailUiState(DetailTarget(DetailKind.Artist, apashe.key.artistId.value),
                        artist = ArtistDetail(apashe, emptyList()), artistAppearances = listOf(recording)), onOpenDetail = { opened = it })
                }
            }
        }
        compose.onNodeWithTag("collection-details").performScrollToNode(hasTestTag("artist-track-preview"))
        val credit = compose.onNodeWithText("Apashe, Panther", useUnmergedTree = true)
        credit.assertIsDisplayed()
        val text = credit.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].single()
        val links = text.getLinkAnnotations(0, text.length)
        assertEquals(2, links.size)
        links.forEach { link ->
            assertEquals(androidx.compose.ui.text.style.TextDecoration.None, link.item.styles?.style?.textDecoration)
        }
        credit.performTouchInput { click(percentOffset(.2f, .5f)) }
        compose.runOnIdle { assertEquals(DetailTarget(DetailKind.Artist, apashe.key.artistId.value), opened) }
        credit.performTouchInput { click(percentOffset(.8f, .5f)) }
        compose.runOnIdle { assertEquals(DetailTarget(DetailKind.Artist, panther.key.artistId.value), opened) }
    }

    @Test fun cachedArtistRankingKeepsOrderWithoutPlayLabelsAcrossReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun id() = UUID.randomUUID().toString()
        val profile = ServerProfileId(id())
        val binding = ClientEventBinding(UserId(id()), DeviceId(id()), profile)
        // Keep this binding inactive so even a cache miss fails before creating a server adapter.
        check(applicationNonSecretSettingsStore(context).settings.first().activeServerProfileId != profile)
        val artist = id()
        val summary = ArtistSummary(ArtistKey(profile, ArtistId(artist)), "Lewis Del Mar", null, null, null, null, null)
        fun track(title: String, listens: Int) = ArtistAppearance(null, "RECORDING", ServerId(id()),
            title, ArtistLocalTarget.Track(id()), listenCount = listens)
        val known = track("High tide", 12)
        val personal = track("Sunrise", 7)
        val zero = track("Evening", 99)
        val unknown = track("Arrival", 0)
        val expected = listOf(known, personal, zero, unknown)
        val knownMbid = id()
        val zeroMbid = id()
        // A partial page forces both lookup paths. The unrelated MBID must never supply a row.
        val document = buildJsonObject {
            put("source", "ListenBrainz")
            put("artist_mbid", id())
            put("library_recordings", buildJsonObject {
                put(knownMbid, known.displayKey)
                put(zeroMbid, zero.displayKey)
            })
            put("recording_counts", buildJsonObject { put(knownMbid, 19); put(id(), 500) })
            put("counts", buildJsonObject { put(zero.displayKey, 0) })
        }
        val dao = AutPlayRuntime.database(context).catalogProjectionDao()
        val cacheKey = artistRankingCacheKey(binding.userId.value, artist)
        var language by mutableStateOf(AppLanguage.Russian)
        try {
            dao.putCatalogPage(CatalogPage(profile.value, cacheKey, document.toString(), System.currentTimeMillis()))
            compose.setContent {
                // Recreate the ranking reader as well as the UI to bypass its in-memory cache.
                key(language) {
                    val localized = remember { localizedAppContext(context, language) }
                    val rank = rememberArtistRanking(context, binding, artist, summary)
                    var target by remember { mutableStateOf(DetailTarget(DetailKind.Artist, artist)) }
                    if (!rank.loading) CompositionLocalProvider(
                        LocalContext provides localized,
                        LocalResources provides localized.resources,
                        LocalConfiguration provides localized.resources.configuration,
                    ) {
                        AutPlayTheme(artworkSettings = NonSecretSettings()) {
                            CoreProductDetailScreen(CoreProductDetailUiState(target, artist = ArtistDetail(summary, emptyList()),
                                artistMbid = rank.artistMbid, artistAppearances = expected.reversed(),
                                publicCounts = rank.publicCounts, libraryRecordings = rank.libraryRecordings, ranking = rank.counts),
                                onOpenDetail = { target = it })
                        }
                    }
                }
            }
            for (locale in listOf(AppLanguage.Russian, AppLanguage.English)) {
                compose.runOnIdle { language = locale }
                val strings = localizedAppContext(context, locale)
                val heights = mutableSetOf<Int>()
                fun verifyRow(song: ArtistAppearance, section: String = "artist"): Float {
                    val node = compose.onNodeWithTag("$section-track-${song.displayKey}").assertIsDisplayed().fetchSemanticsNode()
                    assertEquals(listOfNotNull(song.title, summary.name), node.config[SemanticsProperties.Text].map { it.text })
                    heights += node.size.height
                    return node.positionInRoot.y
                }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("artist-header").fetchSemanticsNodes().isNotEmpty() }
                val details = compose.onNodeWithTag("collection-details")
                details.performScrollToNode(hasTestTag("artist-track-preview"))
                val preview = compose.onNodeWithTag("artist-track-preview").performScrollTo()
                val firstColumn = expected.take(3).map { verifyRow(it) }
                assertTrue(firstColumn.zipWithNext().all { (a, b) -> a < b })
                preview.performScrollToIndex(1)
                verifyRow(unknown)
                val heard = strings.getString(R.string.detail_artist_popular)
                details.performScrollToNode(hasText(heard))
                compose.onNodeWithText(heard).assertIsDisplayed()
                val history = listOf(zero, known, personal)
                details.performScrollToNode(hasTestTag("personal-track-${personal.displayKey}"))
                val positions = history.map { verifyRow(it, "personal") }
                assertTrue(positions.zipWithNext().all { (a, b) -> a < b })
                val heading = strings.getString(R.string.catalog_popular_tracks)
                details.performScrollToNode(hasText(heading))
                compose.onNodeWithText(heading).performClick()
                compose.onNodeWithTag("artist-track-preview").assertDoesNotExist()
                val fullList = expected.map { verifyRow(it) }
                assertTrue(fullList.zipWithNext().all { (a, b) -> a < b })
                assertEquals("All short rows must use the same two-line layout", 1, heights.size)
            }
        } finally {
            dao.deleteCatalogPage(profile.value, cacheKey)
            assertNull(dao.catalogPage(profile.value, cacheKey))
        }
    }

    @Test fun libraryAndPublicPagesShareTheFirstTwelveAndPreserveGuestCredits() {
        val artist = UUID.randomUUID().toString()
        val localId = UUID.randomUUID().toString()
        val profile = ServerProfileId(UUID.randomUUID().toString())
        val summary = ArtistSummary(ArtistKey(profile, ArtistId(artist)), "Guest", null, null, null, null, null)
        fun mbid(i: Int) = UUID(0, i.toLong()).toString()
        fun page(indices: List<Int>, offset: Int) = InternetMetadataDiscoveryCodec.decode(buildJsonObject {
            put("contract_version", "music-discovery-v1"); put("source", "MusicBrainz")
            put("source_scope", "INTERNET"); put("availability", "METADATA_ONLY"); put("acquisition_allowed", false)
            put("capabilities", buildJsonObject { put("direct_acquisition", false); put("track_source_search", true) })
            put("limit", 25); put("offset", offset); put("total_count", 33); put("truncated", false)
            put("next_offset", if (offset == 0) JsonPrimitive(25) else JsonNull)
            put("items", buildJsonArray {
                indices.forEach { i -> add(buildJsonObject {
                    put("id", "musicbrainz:recording:${mbid(i)}"); put("entity_type", "recording")
                    put("entity_id", mbid(i)); put("recording_id", mbid(i))
                    put("title", if (i > 16) "Same title" else "Song $i"); put("artist", "Main & Guest")
                    put("guest_artist_ids", buildJsonArray { add(artist) })
                    put("source", "MusicBrainz"); put("availability", "METADATA_ONLY"); put("acquisition_allowed", false)
                    put("can_browse_tracks", false); put("download_search_query", "Main Song $i")
                }) }
            })
        }).items
        val cards = page((1..25).toList(), 0) + page((25..32).toList(), 25)
        val local = ArtistAppearance(null, "RECORDING", ServerId(localId), "Local title",
            ArtistLocalTarget.Track(localId))
        val state = CoreProductDetailUiState(DetailTarget(DetailKind.Artist, artist),
            artist = ArtistDetail(summary, emptyList()), artistMbid = artist, artistAppearances = listOf(local),
            publicRecordings = cards, libraryRecordings = mapOf(mbid(16) to localId),
            publicCounts = (1..16).associate { mbid(it) to it.toLong() })
        val expected = listOf(localId) + (15 downTo 1).map(::mbid) + (17..32).map(::mbid)
        assertEquals(expected, artistRecordings(state).map { it.displayKey })
        assertEquals(32, artistRecordings(state).count { it.guest })
        var target by mutableStateOf(state.target)
        compose.setContent { AutPlayTheme { CoreProductDetailScreen(state.copy(target = target), onOpenDetail = { target = it }) } }
        val details = compose.onNodeWithTag("collection-details")
        details.performScrollToNode(hasTestTag("artist-track-preview"))
        val preview = compose.onNodeWithTag("artist-track-preview")
        val guestSection = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.catalog_guest_tracks)
        compose.onNodeWithText(guestSection).assertDoesNotExist()
        expected.take(12).chunked(3).forEachIndexed { col, keys ->
            preview.performScrollToIndex(col)
            val positions = keys.map { id ->
                compose.onNodeWithTag("artist-track-$id").fetchSemanticsNode().positionInRoot.y
            }
            assertEquals(positions.sorted(), positions)
            assertEquals(3, positions.distinct().size)
        }
        val header = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.catalog_popular_tracks)
        details.performScrollToNode(hasText(header))
        compose.onNodeWithText(header).performClick()
        expected.take(12).forEachIndexed { index, id ->
            details.performScrollToIndex(index + 1)
            compose.onNodeWithTag("artist-track-$id").assertIsDisplayed()
        }
        details.performScrollToNode(hasTestTag("artist-tracks-more"))
        compose.onNodeWithTag("artist-tracks-more").performClick()
        details.performScrollToNode(hasTestTag("artist-track-${expected.last()}"))
        compose.onNodeWithTag("artist-track-${expected.last()}").assertIsDisplayed()
    }

    private fun verify(name: String, mode: AutPlayThemeMode) {
        val artist = UUID.randomUUID().toString()
        val key = ArtistKey(ServerProfileId(UUID.randomUUID().toString()), ArtistId(artist))
        val summary = ArtistSummary(key, name, name, "PERSON", null, null, "ACTIVE")
        val tracks = (1..16).map { index ->
            val id = UUID.randomUUID().toString()
            ArtistAppearance(null, "RECORDING", ServerId(id), if (index == 16) "BASS PESADÃO" else "Track $index",
                ArtistLocalTarget.Track(id), guest = index == 3)
        }
        val heading = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.catalog_popular_tracks)
        var target by mutableStateOf(DetailTarget(DetailKind.Artist, artist))
        var played: String? = null
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.5f)) {
                AutPlayTheme(AutPlayAppearance(mode = mode)) {
                    Box(Modifier.width(320.dp)) {
                        CoreProductDetailScreen(CoreProductDetailUiState(target, artist = ArtistDetail(summary, emptyList()),
                            artistAppearances = tracks, ranking = tracks.mapIndexed { i, track -> track.displayKey to i.toLong() }.toMap()),
                            onOpenDetail = { target = it }, onPlayTrack = { played = it })
                    }
                }
            }
        }
        compose.onNode(hasText(name) and isHeading()).assertIsDisplayed()
        compose.onNodeWithTag("collection-details").performScrollToNode(hasText(heading))
        compose.onNodeWithText(heading).performClick()
        val top = tracks.last()
        compose.onNodeWithTag("artist-track-${top.displayKey}").performClick()
        compose.runOnIdle { assertEquals(top.displayKey, played); assertEquals(DetailKind.ArtistTracks, target.kind) }
        compose.onNodeWithTag("collection-details").performScrollToNode(hasTestTag("artist-track-${tracks.first().displayKey}"))
        compose.onNodeWithTag("artist-track-${tracks.first().displayKey}").assertIsDisplayed()
        compose.runOnIdle { target = DetailTarget(DetailKind.Artist, artist) }
        compose.onNodeWithText(heading).assertExists()
    }
}
