package app.autplay.ui.statistics

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.statistics.OwnerProfileStatistics
import app.autplay.application.statistics.OwnerProfileStatisticsState
import app.autplay.application.statistics.OwnerTopArtist
import app.autplay.application.statistics.OwnerTopGenre
import app.autplay.application.statistics.OwnerTopTrack
import app.autplay.ui.AutPlayTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProfileStatisticsCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val snapshot = OwnerProfileStatistics(
        throughMs = 1,
        listenedMs = 3_600_000,
        topGenres = listOf(OwnerTopGenre("Jazz", 3_600_000)),
        topTracks = listOf(OwnerTopTrack("local-only", "Local song", "Local artist", 3, 3_600_000)),
        topArtists = listOf(OwnerTopArtist("Local artist", 3, 3_600_000)),
    )

    @Test
    fun emptyHistoryShowsDurationAndOneStatusWithoutRankings() {
        val empty = snapshot.copy(listenedMs = 0L, topGenres = emptyList(), topTracks = emptyList(), topArtists = emptyList())
        compose.setContent {
            AutPlayTheme { OwnerProfileStatisticsCard(OwnerProfileStatisticsState(empty), {}) }
        }
        compose.onNodeWithText(context.getString(R.string.profile_stats_saved_history)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.statistics_duration_minutes, 0L)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.statistics_empty)).assertIsDisplayed()
        listOf(
            R.string.statistics_title, R.string.profile_stats_time_note,
            R.string.profile_stats_rank_time, R.string.profile_stats_rank_plays,
            R.string.profile_stats_top_genres, R.string.profile_stats_top_tracks, R.string.profile_stats_top_artists,
            R.string.profile_stats_genres_empty, R.string.profile_stats_tracks_empty, R.string.profile_stats_artists_empty,
        ).forEach { compose.onNodeWithText(context.getString(it)).assertDoesNotExist() }
    }

    @Test
    fun ownerCardShowsOnlySavedTimeAndThreeTopsWithWorkingRefresh() {
        var refreshes = 0
        compose.setContent {
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OwnerProfileStatisticsCard(OwnerProfileStatisticsState(snapshot), { refreshes++ })
                }
            }
        }
        compose.onNodeWithText(context.getString(R.string.profile_stats_refresh)).performClick()
        assertEquals(1, refreshes)
        compose.onNodeWithText(context.getString(R.string.profile_stats_listened_time)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.variation_skips_title)).assertDoesNotExist()
        compose.onNodeWithText("Jazz").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Local song").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.profile_stats_top_artists)).performScrollTo().assertIsDisplayed()
        listOf(7, 30, 365).forEach { days ->
            compose.onNodeWithText(context.resources.getQuantityString(R.plurals.statistics_window_days, days, days)).assertDoesNotExist()
        }
    }

    @Test
    fun accountSummaryKeepsRefreshBelowTheTotalAtLargeFontAndLeadsWithTracks() {
        var refreshes = 0
        val account = snapshot.copy(accountId = "account", byPlayCount = true, topGenres = emptyList())
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        OwnerProfileStatisticsCard(OwnerProfileStatisticsState(account, accountBased = true), { refreshes++ })
                    }
                }
            }
        }
        fun label(id: Int) = compose.onNodeWithText(context.getString(id))
        val refresh = label(R.string.profile_stats_refresh)
        val scope = label(R.string.account_statistics_description)
        label(R.string.profile_stats_saved_history).assertDoesNotExist()
        assertTrue(scope.getUnclippedBoundsInRoot().bottom <= refresh.getUnclippedBoundsInRoot().top)
        refresh.performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, refreshes)
        label(R.string.profile_stats_rank_plays).assertExists()
        assertTrue(label(R.string.profile_stats_top_tracks).getUnclippedBoundsInRoot().top <
            label(R.string.profile_stats_genres_empty).getUnclippedBoundsInRoot().top)
        compose.onNodeWithText("Local song").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun sonaReportIsLiveOnlyAndDisappearsWhenConnectivityIsLost() {
        val online = kotlinx.coroutines.flow.MutableStateFlow(false)
        val row = app.autplay.application.recommendation.VariationSkips("home", "REMIX", 5, 3)
        val title = context.getString(R.string.variation_skips_title)
        compose.setContent {
            AutPlayTheme {
                app.autplay.LiveSonaStatistics(online) {
                    app.autplay.application.statistics.SonaVariationSkipReport(listOf(row), 60_000L)
                }
            }
        }
        compose.onNodeWithText(title).assertDoesNotExist()
        compose.runOnIdle { online.value = true }
        compose.onNodeWithText(context.getString(R.string.variation_skips_count, 3L, 5L)).assertIsDisplayed()
        compose.runOnIdle { online.value = false }
        compose.onNodeWithText(title).assertDoesNotExist()
    }

    @Test
    fun reportExpiresWhileTheProfileStaysOpen() {
        val online = kotlinx.coroutines.flow.MutableStateFlow(true)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val title = context.getString(R.string.variation_skips_title)
        compose.setContent {
            AutPlayTheme {
                app.autplay.LiveSonaStatistics(online) {
                    check(reads.incrementAndGet() == 1) { "Collection has ended" }
                    app.autplay.application.statistics.SonaVariationSkipReport(emptyList(), 1_500L)
                }
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText(title)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(timeoutMillis = 5_000) { reads.get() >= 2 }
        compose.onNodeWithText(title).assertDoesNotExist()
    }

    @Test
    fun refreshingKeepsSavedDataAndDisablesRepeatedTaps() {
        compose.setContent {
            AutPlayTheme { OwnerProfileStatisticsCard(OwnerProfileStatisticsState(snapshot, loading = true), {}) }
        }
        compose.onNodeWithText(context.getString(R.string.profile_stats_refresh)).assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.profile_stats_refreshing)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.profile_stats_listened_time)).assertIsDisplayed()
    }

    @Test
    fun emptyGenresAndErrorAreExplicitWhileOldSnapshotRemainsVisible() {
        compose.setContent {
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OwnerProfileStatisticsCard(OwnerProfileStatisticsState(snapshot.copy(topGenres = emptyList()), refreshFailed = true), {})
                }
            }
        }
        compose.onNodeWithText(context.getString(R.string.profile_stats_refresh_error)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.profile_stats_genres_empty)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Local song").performScrollTo().assertIsDisplayed()
    }
}
