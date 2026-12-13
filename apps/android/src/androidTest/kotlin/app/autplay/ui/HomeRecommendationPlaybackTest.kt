package app.autplay.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class HomeRecommendationPlaybackTest {
    @get:Rule val compose = createComposeRule()

    @Test fun hiddenRecommendationsNeverReplaceTheSavedTrackOrItsPlaybackAction() {
        val allowed = mutableStateOf(false)
        val played = mutableListOf<String>()
        compose.setContent {
            AutPlayTheme {
                HomeProductScreen(
                    state = HomeScreenUiState(
                        false, false, false, emptyList(),
                        listOf(HomeRecommendationUiItem("presentation:item", "Recommended track", "Artist", "For you", true)),
                        recentlyPlayed = listOf(HomeTrackUiItem("saved", "Saved track", "Artist")),
                    ),
                    contentPadding = PaddingValues(),
                    onPlayTrack = { played.add(it) },
                    myWaveAllowed = allowed.value,
                )
            }
        }
        compose.onNodeWithTag("home-my-wave").assertIsNotEnabled()
        compose.onNodeWithText("Recommended track").assertDoesNotExist()
        val index = compose.onNodeWithTag("home-product-list").fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
        assertEquals(-1, index("presentation:item"))
        compose.runOnIdle {
            assertEquals(emptyList<String>(), played)
            allowed.value = true
        }
        compose.onNodeWithTag("home-my-wave").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("saved"), played) }
    }
}
