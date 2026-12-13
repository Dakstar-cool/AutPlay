package app.autplay.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.library.YandexArtistCandidate
import app.autplay.application.library.YandexArtistResults
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.localizedAppContext
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Only the installed QA package and a loopback server. Never confirms an import. */
class YandexArtistLookupTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Before fun requireQa() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("yandexArtist") == "true")
        check(context.packageName == "app.autplay.qa.musicshare")
        check(instrumentation.context.packageName == context.packageName + ".test")
    }

    private fun waitFor(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        compose.waitUntil(15_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
        return compose.onNode(matcher)
    }

    @Test fun explicitSearchRetriesOldServerAndPreviewsOnlyTheSelectedArtist(): Unit = runBlocking {
        assertTrue(hasExactArtist(NAME, listOf("  " + NAME.lowercase() + "  ")))
        assertFalse(hasExactArtist(NAME, listOf("$NAME Band")))
        val settings = applicationNonSecretSettingsStore(context)
        val before = settings.settings.first()
        val credentials = AndroidKeystoreCredentialStore(context)
        val binding = freshBinding()
        val profile = binding.serverProfileId
        val token = "qa-yandex-${UUID.randomUUID()}"
        val fixture = Fixture(token)
        val query = mutableStateOf(NAME)
        val mounted = mutableStateOf(true)
        val strings = localizedAppContext(context, AppLanguage.English)
        MockWebServer().use { server ->
            server.dispatcher = fixture
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                credentials.write(profile, SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope(token, null, 0)))
                settings.update(NonSecretSettings(
                    activeServerProfileId = profile, activeUserId = binding.userId,
                    deviceId = binding.deviceId, serverBaseUrl = "http://127.0.0.1:${server.port}",
                    appLanguage = AppLanguage.English.storedValue,
                ))
                compose.setContent {
                    // Mirror AppLanguageProvider in the dialog's separate window without
                    // synchronizing the device's framework language from a QA test.
                    if (mounted.value) CompositionLocalProvider(
                        LocalContext provides strings,
                        LocalConfiguration provides strings.resources.configuration,
                        LocalResources provides strings.resources,
                    ) {
                        AutPlayTheme {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                                InternetMetadataDiscoverySection(query.value, LibrarySearchKind.Artist, 1)
                            }
                        }
                    }
                }
                val search = hasTestTag("yandex-artist-search") and isEnabled()
                val choice = hasTestTag("yandex-artist-25240370")
                waitFor(search).performScrollTo().assertIsDisplayed()
                assertEquals(1, fixture.catalogue.get())
                assertEquals(0, fixture.lookups.get())
                assertEquals(0, fixture.previews.get())
                compose.onNode(search).performClick()
                waitFor(hasTestTag("yandex-artist-error") and hasText(strings.getString(R.string.yandex_artist_update)))
                    .performScrollTo().assertIsDisplayed()
                assertEquals(1, fixture.lookups.get())
                compose.onNode(choice).assertDoesNotExist()
                waitFor(search).performScrollTo().performClick()
                waitFor(hasTestTag("yandex-artist-987654") and hasText("Other sample"))
                    .performScrollTo().assertIsDisplayed()
                compose.onNodeWithTag("yandex-artist-truncated").assertExists()
                assertEquals(2, fixture.lookups.get())
                assertEquals(0, fixture.previews.get())
                waitFor(choice and hasText("Chosen sample")).performScrollTo().assertIsDisplayed().performClick()
                waitFor(hasTestTag("external-link") and hasText(LINK)).assertIsDisplayed()
                compose.onNodeWithTag("external-favorites").assertDoesNotExist()
                compose.waitUntil(10_000) { fixture.recent.get() == 1 }
                assertEquals(0, fixture.previews.get())
                waitFor(hasTestTag("external-preview") and isEnabled()).assertIsDisplayed().performClick()
                compose.waitUntil(10_000) { fixture.previews.get() + fixture.unexpected.get() > 0 }
                assertEquals("Unexpected call or invalid request body", 0, fixture.unexpected.get())
                waitFor(hasText("Preview recording", substring = true)).performScrollTo().assertIsDisplayed()
                val confirm = waitFor(hasTestTag("external-confirm") and isEnabled()).assertIsDisplayed()
                confirm.assertTextEquals(strings.getString(R.string.yandex_artist_confirm))
                assertEquals(1, fixture.previews.get())
                assertEquals(0, fixture.unexpected.get())

                // Change the underlying search while the preview is open. No confirmation or new provider call.
                compose.runOnIdle { query.value = NEXT_QUERY }
                waitFor(search).performScrollTo().assertIsDisplayed()
                compose.onNodeWithTag("external-confirm").assertDoesNotExist()
                compose.onNode(choice).assertDoesNotExist()
                assertEquals(2, fixture.catalogue.get())
                assertEquals(2, fixture.lookups.get())
                assertEquals(1, fixture.previews.get())
                assertEquals(0, fixture.unexpected.get())
            } finally {
                try {
                    compose.runOnIdle { mounted.value = false }
                    compose.waitForIdle()
                } finally {
                    try {
                        settings.update(before)
                    } finally {
                        credentials.clear(profile)
                    }
                    val cache = AutPlayRuntime.database(context).catalogProjectionDao()
                    for (name in listOf(NAME, NEXT_QUERY)) {
                        cache.deleteCatalogPage(profile.value, "${binding.userId.value}:search:artist:0:$name")
                    }
                }
            }
        }
    }

    @Test fun switchingAccountsDiscardsALateReply() {
        val owner = mutableStateOf(freshBinding())
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        compose.setContent {
            AutPlayTheme {
                YandexArtistLookup(NAME, 1, owner.value, lookup = {
                    calls.incrementAndGet()
                    withContext(NonCancellable) {
                        release.await()
                        returned.complete(Unit)
                    }
                    YandexArtistResults(listOf(YandexArtistCandidate("25240370", NAME, listOf("Old result"))), false)
                }, onSelected = { error("Unexpected auto-selection") })
            }
        }
        try {
            compose.onNodeWithTag("yandex-artist-search").performClick()
            waitFor(hasTestTag("yandex-artist-loading")).assertExists()
            compose.runOnIdle { owner.value = freshBinding() }
            waitFor(hasTestTag("yandex-artist-search") and isEnabled()).assertIsDisplayed()
            release.complete(Unit)
            compose.waitUntil(5_000) { returned.isCompleted }
            compose.waitForIdle()
            compose.onNodeWithTag("yandex-artist-25240370").assertDoesNotExist()
            compose.onNodeWithTag("yandex-artist-loading").assertDoesNotExist()
            assertEquals(1, calls.get())
        } finally {
            release.complete(Unit)
        }
    }

    private fun freshBinding() = ClientEventBinding(
        UserId(UUID.randomUUID().toString()), DeviceId(UUID.randomUUID().toString()),
        ServerProfileId(UUID.randomUUID().toString()),
    )

    private class Fixture(private val token: String) : Dispatcher() {
        val catalogue = AtomicInteger()
        val lookups = AtomicInteger()
        val recent = AtomicInteger()
        val previews = AtomicInteger()
        val unexpected = AtomicInteger()

        override fun dispatch(request: RecordedRequest): MockResponse = try {
            check(request.getHeader("Authorization") == "Bearer $token")
            val url = checkNotNull(request.requestUrl)
            when (request.method to url.encodedPath) {
                "GET" to "/api/v1/music/discovery/search" -> {
                    check(url.queryParameter("kind") == "artist" && url.queryParameter("q") in listOf(NAME, NEXT_QUERY))
                    catalogue.incrementAndGet()
                    MockResponse().setBody("""{"contract_version":"music-discovery-v1","source":"MusicBrainz",
                        "source_scope":"INTERNET","availability":"METADATA_ONLY","acquisition_allowed":false,
                        "capabilities":{"direct_acquisition":false,"track_source_search":true},"items":[],
                        "limit":25,"offset":0,"total_count":0,"next_offset":null,"truncated":false}""")
                }
                "POST" to "/api/v1/music/discovery/yandex/artists" -> {
                    val body = JSONObject(request.body.readUtf8())
                    check(body.length() == 1 && body.getString("name") == NAME)
                    if (lookups.incrementAndGet() == 1) MockResponse().setResponseCode(404).setBody("{}")
                    else MockResponse().setBody("""{"artists":[
                        {"id":"987654","name":"$NAME","tracks":["Other sample"]},
                        {"id":"25240370","name":"$NAME","tracks":["Chosen sample"]}
                    ],"truncated":true}""")
                }
                "GET" to "/api/v1/collection-imports" -> {
                    recent.incrementAndGet()
                    MockResponse().setBody("""{"imports":[]}""")
                }
                "POST" to "/api/v1/collection-imports" -> {
                    val body = JSONObject(request.body.readUtf8())
                    check(body.getString("url") == LINK && body.get("favorites") == false && body.get("new_copy") == false)
                    val operation = UUID.fromString(body.getString("operation_id"))
                    previews.incrementAndGet()
                    MockResponse().setBody("""{"operation_id":"$operation","revision":1,"state":"PREVIEW",
                        "name":"$NAME","action":"PLAYLIST","expected":1,"read":1,"identified":1,
                        "playable":0,"complete":true,"entries":[{"artist":"$NAME","title":"Preview recording"}]}""")
                }
                else -> error("Unexpected HTTP operation")
            }
        } catch (_: Exception) {
            unexpected.incrementAndGet()
            MockResponse().setResponseCode(400).setBody("{}")
        }
    }

    private companion object {
        const val NAME = "ФОКСИН"
        const val NEXT_QUERY = "Another artist"
        const val LINK = "https://music.yandex.ru/artist/25240370"
    }
}
