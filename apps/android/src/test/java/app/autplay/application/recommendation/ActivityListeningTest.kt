package app.autplay.application.recommendation

import app.autplay.data.local.dao.ActivityListen
import org.junit.Assert.*
import org.junit.Test

class ActivityListeningTest {
    private val now = 5_000_000_000L
    private val skip = ActivityListen("event", "one", "session", "sleep", "MANUAL_NEXT", now, 8_000, 120_000)

    @Test fun onlyEarlyManualSkipsCountAndShortTracksRespectCompletionFirst() {
        for (reason in listOf("SLEEP_TIMER", "ERROR", "AUTO", "EXIT", "UNKNOWN")) {
            assertEquals(0.0, ActivityListening.penalty(skip.copy(reason = reason)), 0.0)
        }
        assertEquals(1.0, ActivityListening.penalty(skip.copy(durationMs = null)), 0.0)
        assertEquals(0.0, ActivityListening.penalty(skip.copy(durationMs = 10_000)), 0.0)
        assertEquals(0.0, ActivityListening.penalty(skip.copy(durationMs = null, playedMs = 10_000)), 0.0)
        assertEquals(.6, ActivityListening.penalty(skip.copy(playedMs = 10_000)), 0.0)
        assertEquals(.25, ActivityListening.penalty(skip.copy(playedMs = 36_000)), 0.0)
        assertEquals(0.0, ActivityListening.penalty(skip.copy(playedMs = 84_000)), 0.0)
    }

    @Test fun repeatedSkipsDecayWithoutRemovingTracksOrAffectingOtherMixes() {
        val rows = List(8) { skip.copy(eventId = "id$it", sessionId = "wave$it") }
        val candidates = listOf("one", "two", "three", "four", "five", "six", "seven", "eight")
        assertTrue(ActivityListening.penalties(rows, "calm", now).isEmpty())
        assertTrue(ActivityListening.preferences(rows, now).isEmpty())
        fun rank(count: Int) = ActivityListening.rank(candidates, ActivityListening.penalties(rows.take(count), "sleep", now))
        assertEquals(candidates, rank(0))
        assertTrue(rank(1).indexOf("one") < rank(2).indexOf("one"))
        assertEquals(candidates.toSet(), rank(8).toSet())
        assertEquals(3.0, ActivityListening.penalties(rows, "sleep", now)["one"]!!, 0.0)
        assertEquals(.5, ActivityListening.penalties(listOf(skip, skip), "sleep", now + 7 * 86_400_000L)["one"]!!, .0001)
        assertTrue(ActivityListening.penalties(rows, "sleep", now + ActivityListening.WINDOW_MS + 1).isEmpty())
    }

    @Test fun wheelUsesLocalTimeAndRepeatedVisitsWhileSearchAlwaysIncludesHiddenChoices() {
        for ((hour, expected) in mapOf(8 to "wake_up", 12 to "focus", 17 to "workout", 18 to "workout",
            19 to "workout", 21 to "sleep")) assertEquals(expected, HomeWheelRanking.ring(hour).first())
        fun visits(activity: String, count: Int) = List(count) {
            skip.copy(eventId = "$activity$it", sessionId = "visit$it", activity = activity, reason = "AUTO", playedMs = 180_000)
        }
        val happy = visits("happy", 7)
        val sad = visits("sad", 7)
        fun ring(rows: List<ActivityListen>) = HomeWheelRanking.ring(11,
            playable = setOf("happy", "sad", "focus"),
            taste = HomeWheelTaste(activityScores = ActivityListening.preferences(rows, now)))
        assertEquals("happy", ring(happy).first())
        assertEquals("sad", ring(sad).first())
        assertFalse("sad" in ring(happy))
        assertTrue("sad" in WaveActivities.search("грусть"))
        assertTrue("sad" in ring(happy + sad))
        assertEquals(ActivityListening.preferences(happy, now), ActivityListening.preferences(happy + happy, now))
    }
}
