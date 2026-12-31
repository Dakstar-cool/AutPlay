package app.autplay.ui

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AutPlayDropdownMenuItemTest {
    @get:Rule val compose = createComposeRule()

    @Test fun heldItemHighlightsInsideRoundedCornersAndCancelDoesNotSelect() {
        var clicks = 0
        compose.setContent {
            AutPlayTheme {
                Surface(Modifier.width(180.dp)) {
                    AutPlayDropdownMenuItem(
                        text = { Text("Edit") },
                        onClick = { clicks++ },
                        modifier = Modifier.testTag("item"),
                    )
                }
            }
        }
        val item = compose.onNodeWithTag("item").assertHeightIsAtLeast(48.dp)
        val idle = item.captureToImage().toPixelMap()
        item.performTouchInput { down(center) }
        try {
            // Android draws the Material ripple on its own clock. Wait for it to reach the edge.
            val right = idle.width - 1
            val bottom = idle.height - 1
            compose.waitUntil(3_000) {
                item.captureToImage().toPixelMap()[right - 2, bottom / 2] != idle[right - 2, bottom / 2]
            }
            val held = item.captureToImage().toPixelMap()
            for (x in listOf(0, right)) for (y in listOf(0, bottom)) {
                assertEquals(idle[x, y], held[x, y])
            }
        } finally {
            item.performTouchInput { cancel() }
        }
        compose.runOnIdle { assertEquals(0, clicks) }
        item.performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, clicks) }
    }
}
