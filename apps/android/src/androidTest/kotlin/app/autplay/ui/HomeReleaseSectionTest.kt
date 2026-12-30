package app.autplay.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.width
import androidx.compose.ui.unit.height
import app.autplay.R
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.buildHomeScreenUiState
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Locale

class HomeReleaseSectionTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val opened = mutableListOf<String>()
    private val releases = (1..12).map {
        HomeReleaseUiItem("release-$it", if (it == 1) "Тихий свет" else "Новый альбом $it",
            if (it == 1) "Маяк" else "Исполнитель $it", if (it == 1) "2026-12-27" else "2026-12",
            inLibrary = it == 1)
    }

    private fun render(dark: Boolean = false, fontScale: Float = 1f, items: List<HomeReleaseUiItem> = releases, recentCount: Int = 15) {
        val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("ru")) }
        val localized = context.createConfigurationContext(configuration)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides localized, LocalConfiguration provides configuration,
                LocalResources provides localized.resources,
                LocalDensity provides Density(context.resources.displayMetrics.density, fontScale)) {
                AutPlayTheme(AutPlayAppearance(mode = if (dark) AutPlayThemeMode.Dark else AutPlayThemeMode.Light)) {
                    Surface(Modifier.width(360.dp).heightIn(max = 600.dp), color = MaterialTheme.colorScheme.background) {
                        HomeProductScreen(
                            state = HomeScreenUiState(true, false, false, items, emptyList(),
                                localLibraryEmpty = items.isEmpty() && recentCount == 0,
                                recentlyAdded = (1..recentCount).map { HomeTrackUiItem("track-$it", "Track $it", "Artist") }),
                            contentPadding = PaddingValues(),
                            onOpenRelease = { opened += it },
                        )
                    }
                }
            }
        }
        if (items.isNotEmpty()) compose.onNodeWithTag("home-product-list").performScrollToNode(hasTestTag("home-releases-section"))
    }

    @Test fun stripBrowsesWithoutOpeningOrDismissingAndAllOpensExactRelease() {
        render()
        compose.onNodeWithTag("home-release:release-1").assertIsDisplayed()
        compose.onNodeWithTag("home-release:release-2").assertIsDisplayed()
        compose.onNodeWithText("27 декабря 2026").assertIsDisplayed()
        val card = compose.onNodeWithTag("home-release:release-1").getUnclippedBoundsInRoot()
        assertTrue(card.width >= 120.dp && card.height > card.width)
        compose.onNodeWithText("Track 1").assertDoesNotExist()
        compose.onNodeWithText("Track 2").assertDoesNotExist()
        saveScreenshot("home-releases-light.png")
        val strip = compose.onNodeWithTag("home-release-strip")
        val initialOffset = strip.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value()
        strip.performTouchInput { swipeLeft() }
        assertTrue(strip.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value() > initialOffset)
        compose.runOnIdle { assertTrue(opened.isEmpty()) }
        compose.onNodeWithTag("home-releases-all").performClick()
        compose.onNodeWithTag("home-releases-sheet").assertIsDisplayed()
        compose.onNode(hasText("27 декабря 2026") and hasAnyAncestor(hasTestTag("home-releases-list"))).assertIsDisplayed()
        saveScreenshot("home-releases-all.png")
        compose.onNodeWithTag("home-releases-list").performScrollToNode(hasTestTag("home-release:release-12"))
        compose.onNodeWithTag("home-release:release-12").performClick()
        compose.onNodeWithTag("home-releases-sheet").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("release-12"), opened) }
        compose.onNodeWithTag("home-releases-all").performClick()
        compose.onNodeWithTag("home-releases-list").performScrollToNode(hasTestTag("home-release:release-1"))
        compose.onNodeWithTag("home-release:release-1").assertIsDisplayed()
    }

    @Test fun verticalSwipeOverStripScrollsHomeWithoutOpeningRelease() {
        render()
        val home = compose.onNodeWithTag("home-product-list")
        val before = home.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        compose.onNodeWithTag("home-release-strip").performTouchInput { swipeDown() }
        val after = home.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        assertTrue("Vertical motion belongs to Home", after < before)
        compose.runOnIdle { assertTrue(opened.isEmpty()) }
    }

    @Test fun darkThemeAndLargeTextKeepAllActionAndReleaseReachable() {
        render(dark = true, fontScale = 2f)
        compose.onNodeWithTag("home-releases-all").assertIsDisplayed()
        compose.onNodeWithTag("home-release:release-1").assertIsDisplayed()
        saveScreenshot("home-releases-dark-large-text.png")
        compose.onNodeWithTag("home-release:release-1").performClick()
        compose.runOnIdle { assertEquals(listOf("release-1"), opened) }
    }

    @Test fun emptyHomeOffersImportAndHidesAllEmptyCollections() {
        render(items = emptyList(), recentCount = 0)
        compose.onNodeWithTag("home-add-first-track").assertIsDisplayed()
        val keys = compose.onNodeWithTag("home-product-list").fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
        assertEquals(-1, keys("home:new-releases"))
        compose.onNodeWithTag("home-releases-section").assertDoesNotExist()
        val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("ru")) }
        val strings = context.createConfigurationContext(configuration)
        for (label in listOf(R.string.home_context_collections, R.string.home_recently_added, R.string.home_recommendations,
                R.string.home_playlists, R.string.home_offline_ready)) {
            compose.onNodeWithText(strings.getString(label)).assertDoesNotExist()
        }
        saveScreenshot("home-empty-collections.png")
        compose.onNodeWithTag("home-releases-all").assertDoesNotExist()
    }

    @Test fun catalogueOnlyEntriesStayHiddenIncludingLastAndVaultOpensInternallyWithoutPersonalSave() {
        val unavailable = releases.first().copy(id = "missing", catalogueOnly = true, fromSubscription = true)
        val delivered = releases[1].copy(id = "delivered", inLibrary = false, fromSubscription = true)
        val current = mutableStateOf(listOf(unavailable))
        val last = mutableStateOf(unavailable)
        compose.setContent {
            AutPlayTheme {
                HomeReleaseSection(current.value, HomeReleaseStatus.Ready, last.value) { opened += it }
            }
        }
        compose.onNodeWithTag("home-releases-section").assertDoesNotExist()
        compose.runOnIdle { current.value = listOf(unavailable, delivered) }
        compose.onNodeWithTag("home-release:missing").assertDoesNotExist()
        compose.onNodeWithTag("home-release:delivered").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(delivered.id), opened)
            assertEquals(DetailKind.Release, delivered.detailTarget().kind)
            current.value = listOf(unavailable)
            last.value = delivered
        }
        compose.onNodeWithTag("home-releases-all").assertDoesNotExist()
        compose.onNodeWithTag("home-release:delivered").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(delivered.id, delivered.id), opened) }
    }

    @Test fun mixedReleasesUseOneOrderAndKeepTheirPrecisionInTheFullGrid() {
        val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("ru")) }
        val localized = context.createConfigurationContext(configuration)
        val month = releases[1].copy(id = "month", dateText = "2026-12")
        val day = releases[2].copy(id = "day", dateText = "2026-12-25")
        val unavailable = releases.first().copy(id = "unavailable", catalogueOnly = true)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides localized, LocalConfiguration provides configuration,
                LocalResources provides localized.resources, LocalDensity provides Density(LocalDensity.current.density, 1f)) {
                AutPlayTheme {
                    HomeReleaseSection(listOf(month, unavailable, releases.first(), day), HomeReleaseStatus.Ready) {
                        opened += it
                    }
                }
            }
        }
        fun checkOrder(tag: String) {
            val keys = compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
            assertEquals(0, keys("release-1"))
            assertEquals(1, keys("day"))
            assertEquals(2, keys("month"))
            assertEquals(-1, keys("unavailable"))
        }
        checkOrder("home-release-strip")
        compose.onNodeWithText("25 декабря 2026").assertIsDisplayed()
        compose.onNodeWithTag("home-releases-all").performClick()
        checkOrder("home-releases-list")
        compose.onNodeWithTag("home-releases-list").performScrollToNode(hasTestTag("home-release:month"))
        compose.onNode(hasText("декабрь 2026") and hasAnyAncestor(hasTestTag("home-releases-list")))
            .assertIsDisplayed().performClick()
        compose.onNodeWithTag("home-releases-sheet").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(month.id), opened) }
    }

    @Test fun artistRankThenReleaseDateOrdersBothTheStripAndTheFullGrid() {
        val state = buildHomeScreenUiState(
            localMode = false, recommendationLoading = false, offlineFallback = false,
            releases = listOf(
                CoreReleaseSummary("unranked", "Newest", "Unknown", "2026-12-29"),
                CoreReleaseSummary("second", "Second", "B", "2026-12-28", artistRank = 2),
                CoreReleaseSummary("older", "Older", "A", "2026-12-24", artistRank = 1),
                CoreReleaseSummary("hidden", "Hidden", "C", "2026-12-27", catalogueOnly = true, artistRank = 0),
                CoreReleaseSummary("newer", "Newer", "A", "2026-12-25", artistRank = 1),
            ),
            recommendations = emptyList(), continueListening = null, recentlyPlayed = emptyList(),
            recentlyAdded = emptyList(), libraryTracks = emptyList(), problems = emptyList(),
            recommendationError = false, untitledTrack = "",
        )
        render(items = state.releases)
        fun checkOrder(tag: String) {
            val keys = compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
            assertEquals(0, keys("newer"))
            assertEquals(1, keys("older"))
            assertEquals(2, keys("second"))
            assertEquals(3, keys("unranked"))
            assertEquals(-1, keys("hidden"))
        }
        checkOrder("home-release-strip")
        compose.onNodeWithTag("home-releases-all").performClick()
        checkOrder("home-releases-list")
    }

    @Test fun lastReleaseUsesItsActualPrecisionAndOnlyOpensWhenReady() {
        val last = releases.first().copy(dateText = "2026-12-04")
        val date = mutableStateOf(last.dateText)
        val status = mutableStateOf(HomeReleaseStatus.Ready)
        val items = mutableStateOf(emptyList<HomeReleaseUiItem>())
        val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("ru")) }
        val localized = context.createConfigurationContext(configuration)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides localized, LocalConfiguration provides configuration,
                LocalResources provides localized.resources, LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                AutPlayTheme {
                    Surface(Modifier.width(320.dp)) {
                        HomeReleaseSection(items.value, status.value, last.copy(dateText = date.value)) { opened += it }
                    }
                }
            }
        }
        compose.onNodeWithText("Последний релиз").assertIsDisplayed()
        compose.onNodeWithText("4 декабря 2026").assertIsDisplayed()
        compose.onNodeWithTag("home-releases-all").assertDoesNotExist()
        compose.onNodeWithTag("home-release:release-1").performClick()
        compose.runOnIdle { assertEquals(listOf(last.id), opened); date.value = "2026-11" }
        compose.onNodeWithText("ноябрь 2026").assertIsDisplayed()
        compose.runOnIdle { status.value = HomeReleaseStatus.PartialDate }
        compose.onNodeWithTag("home-release-status").assertIsDisplayed()
        compose.onNodeWithTag("home-release:release-1").assertDoesNotExist()
        compose.runOnIdle { status.value = HomeReleaseStatus.Ready; items.value = releases }
        compose.onNodeWithTag("home-release-strip").assertIsDisplayed()
        compose.onNodeWithText("Последний релиз").assertDoesNotExist()
        compose.runOnIdle { items.value = emptyList(); date.value = "2026" }
        compose.onNodeWithTag("home-releases-section").assertDoesNotExist()
    }

    @Test fun newReleaseStatusUsesOnePoliteMessageInBothLanguagesAtLargeScale() {
        val language = mutableStateOf("ru")
        val status = mutableStateOf(HomeReleaseStatus.Updating)
        compose.setContent {
            val configuration = Configuration(context.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(language.value))
            }
            val localized = context.createConfigurationContext(configuration)
            CompositionLocalProvider(
                LocalContext provides localized, LocalConfiguration provides configuration,
                LocalResources provides localized.resources,
                LocalDensity provides Density(context.resources.displayMetrics.density, 2f),
            ) {
                AutPlayTheme(AutPlayAppearance(mode = if (language.value == "ru") AutPlayThemeMode.Light else AutPlayThemeMode.Dark)) {
                    Surface(Modifier.width(320.dp)) { HomeReleaseSection(emptyList(), status.value) {} }
                }
            }
        }
        for (locale in listOf("ru", "en")) {
            val strings = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(locale))
            })
            for ((state, message) in listOf(
                HomeReleaseStatus.Empty to R.string.home_empty_releases,
                HomeReleaseStatus.Updating to R.string.release_feed_updating,
                HomeReleaseStatus.Delayed to R.string.release_feed_delayed,
                HomeReleaseStatus.PartialDate to R.string.release_feed_partial_date,
                HomeReleaseStatus.Unavailable to R.string.release_feed_unavailable,
            )) {
                compose.runOnIdle { language.value = locale; status.value = state }
                compose.onNodeWithText(strings.getString(message)).assertIsDisplayed()
                val node = compose.onNodeWithTag("home-release-status").fetchSemanticsNode()
                assertEquals(LiveRegionMode.Polite, node.config[SemanticsProperties.LiveRegion])
                compose.onNodeWithTag("home-releases-all").assertDoesNotExist()
            }
        }
    }

    private fun saveScreenshot(name: String) {
        compose.waitForIdle()
        val screenshot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(context.cacheDir, name).outputStream().use { check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
