package app.autplay.ui.queue

import app.autplay.ui.ListDropTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueueEditorWindowTest {
    @Test fun windowShowsUpToTenTracksOnEachSide() {
        assertEquals((3..23).map(Int::toString), queueWindow(queue(current = 13)).map { it.queueEntryId })
        assertEquals((0..12).map(Int::toString), queueWindow(queue(current = 2)).map { it.queueEntryId })
        assertEquals((19..31).map(Int::toString), queueWindow(queue(current = 29)).map { it.queueEntryId })
        assertEquals((0..9).map(Int::toString), queueWindow(queue(current = -1)).map { it.queueEntryId })
    }

    @Test fun movingAfterTheLastVisibleTrackRetainsTheHiddenTail() {
        val entries = queue(current = 13)
        val target = queueWindow(entries).last().queueEntryId
        val before = requireNotNull(queueDropIndex(entries, "14", ListDropTarget(target, after = true)))
        assertEquals("24", entries[before].queueEntryId)
    }

    @Test fun theCurrentAndPreviousTracksCannotMoveOrReceiveDrops() {
        val entries = queue(current = 13)
        assertNull(queueDropIndex(entries, "13", ListDropTarget("15", after = true)))
        assertNull(queueDropIndex(entries, "12", ListDropTarget("15", after = true)))
        assertNull(queueDropIndex(entries, "15", ListDropTarget("13", after = true)))
        assertNull(queueDropIndex(entries, "14", ListDropTarget("15", after = false)))
        assertEquals(14, queueDropIndex(entries, "15", ListDropTarget("14", after = false)))
    }

    private fun queue(current: Int): List<QueueEditorUiEntry> = List(32) { index ->
        QueueEditorUiEntry(index.toString(), "Track $index", null, index == current, current >= 0 && index > current)
    }
}
