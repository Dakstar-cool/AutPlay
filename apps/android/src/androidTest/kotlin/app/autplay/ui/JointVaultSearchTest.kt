package app.autplay.ui

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.data.security.CredentialStore
import app.autplay.domain.ServerProfileId
import app.autplay.playback.withJointVault
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Exercise the real bar, transport, artwork and Media3. Only the HTTP replies and acquisition worker are fixtures. */
@UnstableApi
class JointVaultSearchTest {
    @get:Rule val compose = createComposeRule()
    private val first = "agent-0123456789abcdef0123456789abcdef"
    private val second = "agent-1123456789abcdef0123456789abcdef"
    private val receipt = UUID.randomUUID().toString()
    private val query = "Joint Vault"
    private val requests = AtomicInteger()
    private val covers = CopyOnWriteArrayList<String>()
    private val reads = CopyOnWriteArrayList<Pair<Int, Long>>()

    private fun artwork(color: Int): Buffer {
        val image = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        return try {
            image.eraseColor(color)
            val bytes = ByteArrayOutputStream()
            check(image.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            Buffer().write(bytes.toByteArray())
        } finally { image.recycle() }
    }

    private fun response(request: RecordedRequest): MockResponse {
        val url = checkNotNull(request.requestUrl)
        val root = "/api/v1/music/internet/search"
        if (url.encodedPath == root && request.method == "POST") {
            val body = JSONObject(request.body.readUtf8())
            if (body.getString("query") != query || url.queryParameter("early_actions") != "true")
                return MockResponse().setResponseCode(400)
            requests.incrementAndGet()
            val id = body.getString("operation_id")
            fun row(key: String, title: String, provider: String) = JSONObject()
                .put("candidate_id", key).put("title", title).put("provider", provider)
                .put("artist", "QA").put("duration_ms", 60_000L).put("has_cover", true)
            fun page(complete: Boolean): String {
                val one = row(first, "North", "Hitmo")
                if (!complete) one.put("action_search_id", receipt)
                val candidates = JSONArray().put(one)
                if (complete) candidates.put(row(second, "South", "Zvyki"))
                return JSONObject().put("contract_version", "internet-music-v1").put("search_id", id)
                    .put("complete", complete).put("candidates", candidates).toString()
            }
            // One line per chunk. Keep the early selection observable before the final page.
            val preview = page(false).padEnd(1023) + "\n"
            return MockResponse().setHeader("Content-Type", "application/x-ndjson")
                .setBody(preview + page(true) + "\n").throttleBody(1024, 4, TimeUnit.SECONDS)
        }
        val key = url.pathSegments.last()
        if (request.method == "GET" && url.encodedPath.startsWith("$root/") &&
            url.encodedPath.endsWith("/covers/$key") && key in listOf(first, second)) {
            covers += key
            return MockResponse().setHeader("Content-Type", "image/png")
                .setBody(artwork(if (key == first) 0xff1166ee.toInt() else 0xffee5511.toInt()))
                .setBodyDelay(200, TimeUnit.MILLISECONDS)
        }
        return MockResponse().setResponseCode(404)
    }

    @Test fun liveSearchAndArtworkKeepVaultPlayingThroughSelectionSeekAndNext(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "app.autplay.qa.cold119")
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = response(request)
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            withJointVault(onRead = { i, offset -> reads += i to offset }) { f ->
                val origin = "http://127.0.0.1:${server.port}"
                val binding = f.binding()
                val credentials = object : CredentialStore {
                    override suspend fun read(profileId: ServerProfileId) =
                        if (profileId == binding.serverProfileId) "qa-search-only".toByteArray() else null
                    override suspend fun write(profileId: ServerProfileId, material: ByteArray) = error("Unexpected rotation")
                    override suspend fun clear(profileId: ServerProfileId) = error("Unexpected reset")
                }
                val api = ServerFeatureRepository(origin, origin, binding.serverProfileId, credentials)
                val choices = CopyOnWriteArrayList<String>()
                val work = object : InternetMusicUiWork {
                    override fun states(searchId: String, candidateId: String) = MutableStateFlow(InternetMusicWorkStatus())
                    override fun enqueue(profileId: String, searchId: String, candidateId: String, download: Boolean) {
                        check(profileId == binding.serverProfileId.value && !download && candidateId == first)
                        choices += searchId
                    }
                }
                val session = InternetMusicUiSession(binding, api, work)
                val state = mutableStateOf(SearchScreenUiState("", emptyList(), false, vaultAvailable = true,
                    kind = LibrarySearchKind.Track))
                compose.setContent {
                    AutPlayTheme {
                        CompositionLocalProvider(LocalInternetMusicSession provides session) {
                            Surface {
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
                field.performTextInput(query)
                check(requests.get() == 0)
                val player = checkNotNull(f.controller)
                val interruptions = AtomicInteger()
                val listener = object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) { if (!isPlaying) interruptions.incrementAndGet() }
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_BUFFERING) interruptions.incrementAndGet()
                    }
                }
                suspend fun position() = f.main {
                    check(player.isPlaying && player.currentMediaItem?.mediaId == f.entries.first().value &&
                        player.playerError == null)
                    player.currentPosition
                }
                fun visible(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true)
                    .fetchSemanticsNodes().any { it.boundsInRoot.height > 0f && it.boundsInRoot.width > 0f }
                fun waitFor(tag: String) = compose.waitUntil(12_000) { visible(tag) }
                val begin = position()
                val time = SystemClock.elapsedRealtime()
                f.main { player.addListener(listener) }
                try {
                    field.performImeAction()
                    waitFor("source-download-$first")
                    check(visible("internet-search-pending")) { "Missing early page" }
                    compose.onNodeWithTag("source-download-$first").assertIsEnabled().performClick()
                    waitFor("download-target-vault")
                    check(visible("internet-search-pending")) { "Action missed preview" }
                    compose.onNodeWithTag("download-target-vault").performClick()
                    check(choices == listOf(receipt)) { "Wrong selection receipt" }
                    waitFor("internet-cover-ready-$first")
                    waitFor("internet-cover-ready-$second")
                    check(!visible("internet-search-pending") && covers.containsAll(listOf(first, second)))
                    check(requests.get() == 1 && choices.size == 1)
                    val progress = position() - begin
                    val elapsed = SystemClock.elapsedRealtime() - time
                    check(interruptions.get() == 0 && progress >= elapsed - 500 && progress > 3_000) {
                        "Search interrupted playback: $progress of $elapsed, callbacks=${interruptions.get()}"
                    }
                    android.util.Log.i("JointSearch", "queries=1 early=1 covers=2 elapsed=$elapsed played=$progress interruptions=0")
                } finally { f.main { player.removeListener(listener) } }
                f.main { player.seekTo(48_000L) }
                f.await("Vault seek after search", 16_000) { f.main {
                    player.isPlaying && player.currentMediaItem?.mediaId == f.entries.first().value &&
                        player.currentPosition in 48_050L..51_000L && player.playerError == null
                } }
                check(reads.any { (i, start) -> i == 0 && start >= 4_000_000L }) { "Seek did not cross buffer" }
                f.main { player.seekToNextMediaItem() }
                f.await("Next Vault track", 16_000) { f.main {
                    player.isPlaying && player.currentMediaItem?.mediaId == f.entries.last().value &&
                        player.currentPosition > 0 && player.playerError == null
                } }
                check(reads.any { it.first == 1 })
                android.util.Log.i("JointSearch", "seekMs=48000 next=1 variants=2")
            }
        } finally { server.shutdown() }
    }
}
