package app.autplay.ui.playlist

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistPullTest {
    private fun pull(index: Int = 0, offset: Int = 0, canScrollBack: Boolean = false) =
        PlaylistPull(index, offset, canScrollBack, slop = 8f, threshold = 72f)

    @Test fun reachingTheTopInTheSameGestureNeverArmsBack() {
        for (gesture in listOf(pull(index = 1), pull(offset = 1), pull(canScrollBack = true))) {
            gesture.update(0f, 20f)
            gesture.update(0f, 300f)
            assertTrue(gesture.rejected)
            assertFalse(gesture.shouldExit(0f, 300f))
        }
    }

    @Test fun horizontalDiagonalAndUpwardStartsStayWithTheList() {
        for ((x, y) in listOf(10f to 0f, -18f to 19f, 0f to -9f)) {
            val gesture = pull()
            gesture.update(x, y)
            gesture.update(0f, 140f)
            assertFalse(gesture.claimed)
            assertFalse(gesture.shouldExit(0f, 140f))
        }
    }

    @Test fun aShortListAllowsAPullAndReleaseCanStillCancelIt() {
        val gesture = pull()
        gesture.update(-3f, -2f)
        assertFalse(gesture.claimed)
        gesture.update(2f, 15f)
        assertTrue(gesture.claimed)
        assertFalse(gesture.shouldExit(2f, 71f))
        gesture.update(5f, 100f)
        assertTrue(gesture.shouldExit(5f, 100f))
        assertFalse(gesture.shouldExit(5f, 10f))
        assertFalse(gesture.shouldExit(120f, 100f))
    }
}
