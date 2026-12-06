package app.autplay.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.download.CollectionDownloadStore
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Uses the chosen artist's real paired session and stored discography result. */
class CatalogDiscographyLiveAcceptanceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun artistCardShowsPersistedResultAndCanRetry() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("autplayLiveDiscography") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.autplay.qa")
        val artistId = UUID.fromString(checkNotNull(arguments.getString("artistId"))).toString()
        val artistName = checkNotNull(arguments.getString("artistName"))
        val retry = arguments.getString("retryDiscography") == "true"
        val settings = runBlocking { applicationNonSecretSettingsStore(context).settings.first() }
        val profile = checkNotNull(settings.activeServerProfileId)
        val user = checkNotNull(settings.activeUserId)
        val target = "${profile.value}:${user.value}:full-discography:$artistId:false"
        val store = CollectionDownloadStore(context)
        val operation = checkNotNull(store.operation(target))
        val result = checkNotNull(store.result(operation))
        val total = result.saved + result.unavailable
        val caption = when {
            total == 0 -> context.getString(R.string.music_internet_empty)
            result.unavailable == 0 -> context.getString(R.string.download_saved_count, result.saved, total)
            else -> context.getString(R.string.download_partial, result.saved, total)
        }

        compose.setContent {
            AutPlayTheme {
                ArtistHeader(artistName, artistMbid = artistId) {
                    ArtistPlaybackControls(CoreProductDetailUiState(target = null), artistId, artistName)
                }
            }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(caption, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(caption, useUnmergedTree = true).assertIsDisplayed()
        if (retry) {
            compose.onNodeWithTag("download-artist-$artistId").performClick()
            runBlocking {
                withTimeout(10_000) {
                    while (store.operation(target) == operation) delay(100)
                }
            }
        }
    }
}
