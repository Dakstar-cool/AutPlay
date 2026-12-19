package app.autplay.ui.queue

import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import app.autplay.ui.AutPlayTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class QueueEditorPanelTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun firstTrackStaysCenteredWhenTheSheetAppliesInsets() {
        val height = mutableStateOf(480.dp)
        val entries = List(6) { index ->
            QueueEditorUiEntry("entry-$index", "Track $index", "Artist", index == 0, index > 0)
        }
        composeRule.setContent {
            AutPlayTheme {
                QueueEditorPanel(QueueEditorUiState(entries = entries, editable = true),
                    QueueEditorUiActions(), Modifier.height(height.value))
            }
        }
        fun checkPosition() {
            val list = composeRule.onNodeWithTag("queue-list").getUnclippedBoundsInRoot()
            val row = composeRule.onNodeWithTag("queue-entry-entry-0").getUnclippedBoundsInRoot()
            assertEquals((list.top + list.height / 2).value, (row.top + row.height / 2).value, 2f)
        }
        checkPosition()
        composeRule.runOnIdle { height.value = 432.dp }
        checkPosition()
        composeRule.runOnIdle { height.value = 504.dp }
        checkPosition()
    }

    @Test fun upcomingTrackMovesByItsGrip() {
        var move: Pair<String, String?>? = null
        val entries = List(30) { index ->
            QueueEditorUiEntry("entry-$index", "Track $index", "Artist", index == 13, index > 13)
        }
        composeRule.setContent {
            AutPlayTheme {
                QueueEditorPanel(
                    QueueEditorUiState(entries = entries, editable = true),
                    QueueEditorUiActions(moveBefore = { id, before -> move = id to before }),
                )
            }
        }

        val list = composeRule.onNodeWithTag("queue-list")
        list.performScrollToKey("entry-14")
        val listOrigin = list.fetchSemanticsNode().boundsInRoot.topLeft
        val source = composeRule.onNodeWithTag("queue-drag-entry-14").fetchSemanticsNode().boundsInRoot
        val target = composeRule.onNodeWithTag("queue-entry-entry-16").fetchSemanticsNode().boundsInRoot
        list.performTouchInput {
            swipe(
                start = source.center - listOrigin,
                end = Offset(source.center.x, target.center.y + target.height / 4) - listOrigin,
                durationMillis = 400,
            )
        }

        composeRule.runOnIdle { assertEquals("entry-14" to "entry-17", move) }
    }
}
