package app.autplay.ui

import app.autplay.data.network.SearchTiming

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.search.LibrarySearchKind
import app.autplay.data.settings.applicationNonSecretSettingsStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Explicit opt-in on a paired QA phone. No injected client, token, or acquisition. */
class BoundSearchAcceptanceTest {
    @org.junit.After fun stopTiming() {
        if (SearchTiming.enabled) SearchTiming.observe(null)
    }

    @get:Rule val compose = createComposeRule()

    @Test fun liveSearchWithActiveProfile() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val context = instrument.targetContext
        assumeTrue(context.packageName == "app.autplay.qa" && args.getString("boundSearch") == "true")
        val query = requireNotNull(args.getString("query")).trim()
        require(query.isNotEmpty() && query.length <= 200)
        val store = applicationNonSecretSettingsStore(context)
        val before = runBlocking { store.settings.first() }
        check(before.activeServerProfileId != null && before.activeUserId != null && before.deviceId != null)
        check(before.serverBaseUrl?.startsWith("https://") == true && before.serverBaseUrl == args.getString("expectedOrigin"))
        val stages = java.util.concurrent.ConcurrentHashMap<String, Long>()
        SearchTiming.observe { stage ->
            stages.putIfAbsent(stage, android.os.SystemClock.elapsedRealtime())
        }
        val state = mutableStateOf(SearchScreenUiState("", emptyList(), false, vaultAvailable = true,
            kind = LibrarySearchKind.Track))
        compose.setContent {
            AutPlayTheme {
                androidx.compose.material3.Surface {
                    Column {
                        LibrarySearchField(state.value.query,
                            { state.value = state.value.copy(query = it, searched = false) },
                            { SearchTiming.mark("ime"); state.value = state.value.copy(searched = true) },
                            Modifier.fillMaxWidth(), LibrarySearchCategory.Track, {})
                        SearchProductScreen(state.value, PaddingValues(0.dp), {}, {}, {},
                            showQueryField = false, automaticInternet = true)
                    }
                }
            }
        }
        fun status(value: String) = instrument.sendStatus(0, android.os.Bundle().apply { putString("stream", value) })
        fun capture(suffix: String, node: SemanticsNodeInteraction = compose.onRoot()) = node.captureToImage().asAndroidBitmap().let { bitmap ->
            context.openFileOutput("bound-search-$suffix.png", android.content.Context.MODE_PRIVATE).use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        val field = compose.onNodeWithTag("unified-search-query")
        field.performTextInput(query)
        compose.onNodeWithTag("internet-music-results").assertDoesNotExist()
        val started = android.os.SystemClock.elapsedRealtime()
        fun reportStages() = status("Stages " + stages.entries.sortedBy { it.value }
            .joinToString(" ") { "${it.key}=${it.value - started}" })
        field.performImeAction()
        val details = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and
            hasAnyAncestor(SemanticsMatcher.keyIsDefined(InternetResultIndex))
        val labels = setOf("Hitmo", "Zvyki", "Zvukofon", "LightAudio", "MorsMusic",
            "SoundCloud", "Jamendo", "YouTube", "Bandcamp")
        fun providers() = compose.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.config[SemanticsProperties.Text] }.map { it.text.substringBefore(" · ") }
            .filter { it in labels }
        val rows = compose.internetTrackNodes()
        try {
            compose.waitUntil(35_000) { providers().isNotEmpty() }
            val first = android.os.SystemClock.elapsedRealtime() - started
            val preview = compose.onAllNodesWithTag("internet-search-pending")
            val sizes = mutableListOf<Int>()
            var initial = emptyList<String>()
            val observed = mutableMapOf<Int, String>()
            val buttons = compose.onAllNodes(SemanticsMatcher("enabled download") {
                it.config.contains(SemanticsProperties.TestTag) &&
                    it.config[SemanticsProperties.TestTag].startsWith("source-download-") &&
                    !it.config.contains(SemanticsProperties.Disabled)
            } and hasClickAction(), useUnmergedTree = true)
            var buttonMs = -1L
            var coverMs = -1L
            var firstActions = 0
            var earlyReady = 0
            var proof = false
            fun elapsed() = android.os.SystemClock.elapsedRealtime() - started
            compose.waitUntil(35_000) {
                if (preview.fetchSemanticsNodes().isEmpty()) stages.containsKey("draw_final") else {
                    val nodes = rows.fetchSemanticsNodes().sortedBy { it.config[InternetResultIndex] }
                    val batch = nodes.map { it.config[SemanticsProperties.TestTag] }
                    val ids = batch.map { it.removePrefix("internet-cover-").substringAfter("-") }
                    val buttonsNow = buttons.fetchSemanticsNodes()
                        .map { it.config[SemanticsProperties.TestTag].removePrefix("source-download-") }
                    val ready = batch.count { it.startsWith("internet-cover-ready-") }
                    if (preview.fetchSemanticsNodes().isEmpty()) return@waitUntil stages.containsKey("draw_final")
                    // A lazy list may expose only part of the preview, including during remeasurement.
                    nodes.zip(ids).forEach { (node, id) ->
                        val position = node.config[InternetResultIndex]
                        check(observed.getOrPut(position) { id } == id) { "Preview changed at $position" }
                    }
                    if (initial.isEmpty() && ids.isNotEmpty()) {
                        initial = ids
                        firstActions = ids.count { it in buttonsNow }
                    }
                    if (ids.isNotEmpty() && sizes.lastOrNull() != ids.size) sizes.add(ids.size)
                    if (buttonMs < 0 && buttonsNow.isNotEmpty()) buttonMs = elapsed()
                    if (coverMs < 0 && ready > 0) coverMs = elapsed()
                    earlyReady = maxOf(earlyReady, ready)
                    if (!proof && args.getString("previewShot") == "true" && buttonsNow.isNotEmpty() && ready > 0) {
                        capture("preview")
                        compose.onNodeWithTag("source-download-" + buttonsNow.first(), useUnmergedTree = true)
                            .assertIsEnabled().performClick()
                        compose.onNodeWithTag("download-target-vault").assertIsEnabled()
                        compose.onNodeWithTag("download-target-vault-phone").assertIsEnabled()
                        preview[0].assertExists()
                        status("Early dialog confirmed")
                        capture("dialog", compose.onNode(isDialog()))
                        instrument.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        compose.waitUntil(3_000) { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
                        proof = true
                    }
                    false
                }
            }
            val full = android.os.SystemClock.elapsedRealtime() - started
            status("List ms $first")
            status("Full ms $full")
            status("Button ms $buttonMs")
            status("Cover ms $coverMs")
            status("First actions $firstActions/${initial.size}")
            status("Early ready $earlyReady")
            if (args.getString("previewShot") == "true") assertTrue("No early cover and dialog", proof)
            status("Preview counts $sizes")
            // The final list is applied and drawn. Scroll only after stopping both clocks.
            val rendered = compose.readInternetTracks(labels) { capture(it) }
            val retained = observed.count { (index, id) -> rendered.getOrNull(index)?.id == id }
            status("Preview retained $retained/${observed.size}")
            val moved = observed.count { (index, id) ->
                rendered.getOrNull(index)?.id != id && rendered.any { it.id == id }
            }
            status("Preview moved $moved missing ${observed.size - retained - moved}")
            assertEquals(observed.size, retained)
            status("Search providers ${rendered.map { it.provider }}")
            status("Cover states ${rendered.map { it.cover }}")
            assertTrue(rendered.any { it.cover == "ready" })
            val after = runBlocking { store.settings.first() }
            check(before.activeServerProfileId == after.activeServerProfileId && before.activeUserId == after.activeUserId &&
                before.deviceId == after.deviceId && before.serverBaseUrl == after.serverBaseUrl)
            status("Bound profile unchanged")
            reportStages()
        } catch (failure: Throwable) {
            reportStages()
            runCatching { capture("error") }
            throw failure
        }
    }
}
