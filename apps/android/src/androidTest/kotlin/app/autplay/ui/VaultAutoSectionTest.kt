package app.autplay.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.search.LibrarySearchKind
import app.autplay.ui.core.LibrarySection
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class VaultAutoSectionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun changingTermsReusesRoomSubscriptionButChangingOwnerDiscardsItsRows() {
        val owner = mutableStateOf("a")
        val submitted = mutableStateOf<String?>(null)
        val reads = CopyOnWriteArrayList<String>()
        compose.setContent {
            val current = owner.value
            val albums = key(current) {
                rememberVaultMatches(submitted.value, {
                    flow {
                        reads += current
                        emit(listOf(CoreCollectionUiItem(current, "Signal", "nebo7")))
                    }
                }, ::vaultMatchingAlbums)
            }
            Text(albums.singleOrNull()?.id ?: "empty")
        }
        compose.runOnIdle {
            assertTrue(reads.isEmpty())
            submitted.value = "Signal"
        }
        fun awaitText(value: String) = compose.waitUntil(5_000) {
            compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty()
        }
        awaitText("a")
        compose.runOnIdle { submitted.value = null }
        awaitText("empty")
        compose.runOnIdle { submitted.value = "Nebo7 Signal" }
        awaitText("a")
        compose.runOnIdle { owner.value = "b" }
        awaitText("b")
        compose.onNodeWithText("a").assertDoesNotExist()
        assertEquals(listOf("a", "b"), reads.toList())
    }

    @Test fun ambiguousTitleHasTwoLabelsAndTwoTargetsAtLargeFont() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val opened = mutableListOf<String>()
        val album = CoreCollectionUiItem("release", "Signal", "nebo7")
        val state = SearchScreenUiState("Signal", emptyList(), true, vaultAvailable = true, vaultSearched = true,
            kind = LibrarySearchKind.All, vaultResults = listOf(
                VaultSearchUiItem("song", "Signal", "nebo7", "VAULT", "VAULT", true, album = "Signal")))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                AutPlayTheme {
                    SearchProductScreen(state, PaddingValues(0.dp), {}, {}, {},
                        onPlayVault = { opened += it }, showQueryField = false, vaultAuto = true,
                        personalAlbums = listOf(album), onOpenCollection = { section, id ->
                            assertEquals(LibrarySection.Albums, section)
                            opened += id
                        })
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("vault-result-song").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(context.getString(R.string.vault_auto_track)).assertIsDisplayed()
        compose.onNodeWithTag("vault-result-song").assertHasClickAction().performClick()
        compose.onNodeWithTag("search-product-list").performScrollToNode(hasTestTag("vault-auto-album"))
        compose.onNodeWithTag("vault-auto-album")
            .assertTextContains(context.getString(R.string.vault_auto_album)).assertHasClickAction().performClick()
        assertEquals(listOf("song", "release"), opened)
    }

    @Test fun fullVaultPageDoesNotRequestAnotherPageWhileRankingOrEnriching() {
        val requests = CopyOnWriteArrayList<Unit>()
        val page = List(60) { index ->
            VaultSearchUiItem("row-$index", "Signal $index", "Artist", "VAULT", "VAULT", true)
        }
        val state = mutableStateOf(SearchScreenUiState("Signal", emptyList(), true, vaultAvailable = true,
            vaultSearched = true, kind = LibrarySearchKind.All, vaultResults = page, vaultNextCursor = "next"))
        compose.setContent {
            AutPlayTheme {
                SearchProductScreen(state.value, PaddingValues(0.dp), {}, {}, {}, showQueryField = false,
                    vaultAuto = true, onMoreVault = { requests.add(Unit) })
            }
        }
        fun waitFor(tag: String) = compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        waitFor("vault-result-row-0")
        compose.runOnIdle {
            assertTrue(requests.isEmpty())
            state.value = state.value.copy(vaultResults = page + page.first().copy(id = "late", title = "Signal"))
        }
        waitFor("vault-result-late")
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
        compose.onNodeWithTag("search-product-list").performScrollToNode(hasTestTag("vault-next-page"))
        compose.waitUntil(5_000) { requests.isNotEmpty() }
        compose.runOnIdle { assertEquals(1, requests.size) }
    }
}
