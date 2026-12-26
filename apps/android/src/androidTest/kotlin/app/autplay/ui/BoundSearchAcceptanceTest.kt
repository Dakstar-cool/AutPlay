package app.autplay.ui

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
        val state = mutableStateOf(SearchScreenUiState("", emptyList(), false, vaultAvailable = true,
            kind = LibrarySearchKind.Track))
        compose.setContent {
            AutPlayTheme {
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
        fun status(value: String) = instrument.sendStatus(0, android.os.Bundle().apply { putString("stream", value) })
        fun capture(suffix: String) = compose.onRoot().captureToImage().asAndroidBitmap().let { bitmap ->
            context.openFileOutput("bound-search-$suffix.png", android.content.Context.MODE_PRIVATE).use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        val field = compose.onNodeWithTag("unified-search-query")
        field.performTextInput(query)
        compose.onNodeWithTag("internet-music-results").assertDoesNotExist()
        val started = android.os.SystemClock.elapsedRealtime()
        field.performImeAction()
        val details = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and
            hasAnyAncestor(hasTestTag("internet-music-results"))
        val labels = setOf("Hitmo", "Zvyki", "Zvukofon", "LightAudio", "MorsMusic",
            "SoundCloud", "Jamendo", "YouTube", "Bandcamp")
        fun providers() = compose.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.config[SemanticsProperties.Text] }.map { it.text.substringBefore(" · ") }
            .filter { it in labels }
        val rows = compose.onAllNodes(SemanticsMatcher("internet track") {
            it.config.contains(SemanticsProperties.TestTag) &&
                it.config[SemanticsProperties.TestTag].startsWith("internet-cover-")
        }, useUnmergedTree = true)
        fun tags() = rows.fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag] }
        try {
            compose.waitUntil(35_000) { providers().isNotEmpty() }
            status("List ms " + (android.os.SystemClock.elapsedRealtime() - started))
            val seen = providers()
            status("Search providers $seen")
            assertEquals(seen.size, tags().size)
            fun settled() = rows.fetchSemanticsNodes().none {
                it.boundsInRoot.height > 0f && it.config[SemanticsProperties.TestTag].startsWith("internet-cover-pending-")
            }
            compose.waitUntil(38_000) { settled() && tags().any { it.startsWith("internet-cover-ready-") } }
            capture("top")
            for (position in (listOf(14, 21, seen.lastIndex).distinct().filter { it in seen.indices })) {
                rows[position].performScrollTo()
                compose.waitForIdle()
                compose.waitUntil(38_000) { settled() }
                capture(position.toString())
            }
            val states = tags().map { it.removePrefix("internet-cover-").substringBefore("-") }
            status("Cover states $states")
            assertEquals(seen, providers())
            assertFalse("Unvisited row", "pending" in states)
            assertEquals(seen.size, tags().map { it.substringAfter("-agent-") }.distinct().size)
            val after = runBlocking { store.settings.first() }
            check(before.activeServerProfileId == after.activeServerProfileId && before.activeUserId == after.activeUserId &&
                before.deviceId == after.deviceId && before.serverBaseUrl == after.serverBaseUrl)
            status("Bound profile unchanged")
        } catch (failure: Throwable) {
            runCatching { capture("error") }
            throw failure
        }
    }
}
