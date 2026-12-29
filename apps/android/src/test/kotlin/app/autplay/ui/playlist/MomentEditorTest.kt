package app.autplay.ui.playlist

import app.autplay.playback.MomentClip
import app.autplay.playback.PlaybackWindow
import org.junit.Assert.assertEquals
import org.junit.Test

class MomentEditorTest {
    private val bounds = PlaybackWindow(500, 35_500, 40_000)
    private val clip = MomentClip("sha256:" + "a".repeat(64), 5_000, 35_000)

    @Test fun nudgingOneEdgePreservesVersionAndOtherEdge() {
        val first = clip.nudged(MomentEdge.Start, 1_000, bounds)
        val second = first.nudged(MomentEdge.End, -1_000, bounds)
        assertEquals(clip.copy(startMs = 6_000, endMs = 34_000), second)
        assertEquals(clip, second.nudged(MomentEdge.Start, -1_000, bounds).nudged(MomentEdge.End, 1_000, bounds))
    }

    @Test fun oneSecondButtonsKeepFractionalOffsetsAndClampAtTrimmedBounds() {
        val selection = clip.copy(startMs = 1_100, endMs = 35_123)
        assertEquals(selection.copy(startMs = 2_100), selection.nudged(MomentEdge.Start, 1_000, bounds))
        assertEquals(selection.copy(endMs = 34_123), selection.nudged(MomentEdge.End, -1_000, bounds))
        val left = selection.nudged(MomentEdge.Start, -1_000, bounds)
        val right = selection.nudged(MomentEdge.End, 1_000, bounds)
        assertEquals(selection.copy(startMs = 500), left)
        assertEquals(selection.copy(endMs = 35_500), right)
        assertEquals(left, left.nudged(MomentEdge.Start, -1_000, bounds))
        assertEquals(right, right.nudged(MomentEdge.End, 1_000, bounds))
    }

    @Test fun edgesNeverCrossEvenOnAOneMillisecondPassage() {
        val short = clip.copy(endMs = 5_005)
        val left = short.nudged(MomentEdge.Start, 1_000, bounds)
        val right = short.nudged(MomentEdge.End, -1_000, bounds)
        assertEquals(short.copy(startMs = 5_004), left)
        assertEquals(short.copy(endMs = 5_001), right)
        assertEquals(left, left.nudged(MomentEdge.End, -1_000, bounds))
        assertEquals(right, right.nudged(MomentEdge.Start, 1_000, bounds))
    }

    @Test fun durationPreservesFractionalSecondsAndLongLists() {
        assertEquals("00:00.001", momentTime(1))
        assertEquals("00:05.1", momentTime(5_100))
        assertEquals("01:00", momentTime(60_000))
        assertEquals("12:00:10", momentTime(43_210_000))
    }
}
