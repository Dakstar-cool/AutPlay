package app.autplay.ui.player

import androidx.compose.foundation.interaction.DragInteraction
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TimelineSliderTest {
    @Test fun seekPositionUsesTheVisibleRailAndClampsFastSwipesAtBothEnds() {
        fun position(x: Float, rtl: Boolean = false) = timelinePosition(x, 112, 6f, 180_000L, rtl)
        assertEquals(0L, position(-20f))
        assertEquals(0L, position(6f))
        assertEquals(45_000L, position(31f))
        assertEquals(135_000L, position(31f, rtl = true))
        assertEquals(180_000L, position(106f))
        assertEquals(180_000L, position(128f))
        assertEquals(0L, position(128f, rtl = true))
    }

    @Test fun cancellingADragDropsThePreviewBeforeTheFinishCallback() = runBlocking {
        val slider = TimelineSlider()
        val start = DragInteraction.Start()
        slider.emit(start)
        slider.move(300, {}, {})
        slider.move(500, {}, {})
        slider.emit(DragInteraction.Cancel(start))
        assertNull(slider.preview)
        slider.finish { error("Cancelled drag emitted a seek") }
    }

    @Test fun cancellingOnDetachCannotCommitAnInterruptedDrag() {
        val slider = TimelineSlider()
        val start = DragInteraction.Start()
        slider.tryEmit(start)
        slider.move(500, {}, {})
        slider.tryEmit(DragInteraction.Cancel(start))
        val seeks = mutableListOf<Long>()
        slider.finish { seeks += it }
        assertEquals(emptyList<Long>(), seeks)
    }

    @Test fun completedDragCommitsOnlyTheLastPositionOnce() {
        val slider = TimelineSlider()
        val start = DragInteraction.Start()
        val events = mutableListOf<String>()
        slider.tryEmit(start)
        for (target in listOf(300L, 500L)) {
            slider.move(target, { events += "begin $it" }, { events += "update $it" })
        }
        slider.tryEmit(DragInteraction.Stop(start))
        repeat(2) { slider.finish { events += "commit $it" } }
        assertEquals(listOf("begin 300", "update 500", "commit 500"), events)
        assertNull(slider.preview)
    }

    @Test fun removalOrStopClearsOnlyAnOutstandingPreviewAndTheNextSeekWorks() {
        val events = mutableListOf<String>()
        val slider = TimelineSlider { events += "cancel" }
        slider.move(300, { events += "begin $it" }, {})
        slider.cancel()
        slider.cancel()
        slider.finish { events += "unexpected $it" }
        assertNull(slider.preview)
        // A tap, keyboard or accessibility action does not require DragInteraction.Start.
        slider.move(400, { events += "begin $it" }, {})
        slider.finish { events += "commit $it" }
        slider.cancel()
        assertEquals(listOf("begin 300", "cancel", "begin 400", "commit 400"), events)
    }

    @Test fun disposingAnIdleSurfaceOrCancellingAnOlderDragCannotClearTheNewPreview() {
        val events = mutableListOf<Long>()
        val idle = TimelineSlider { error("Another surface owns the seek") }
        val full = TimelineSlider { events += -1L }
        val previous = DragInteraction.Start()
        full.tryEmit(previous)
        full.move(250, {}, {})
        full.tryEmit(DragInteraction.Cancel(previous))
        val current = DragInteraction.Start()
        full.tryEmit(current)
        full.move(700, {}, {})
        idle.cancel()
        full.tryEmit(DragInteraction.Cancel(previous))
        assertEquals(700L, full.preview)
        full.tryEmit(DragInteraction.Stop(current))
        full.finish { events += it }
        assertEquals(listOf(-1L, 700L), events)
    }
}
