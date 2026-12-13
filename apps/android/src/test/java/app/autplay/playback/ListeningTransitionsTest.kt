package app.autplay.playback

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Test

class ListeningTransitionsTest {
    private val transitions = ListeningTransitions()
    private val seek = Player.DISCONTINUITY_REASON_SEEK
    private val automatic = Player.DISCONTINUITY_REASON_AUTO_TRANSITION

    @Test fun onlyTheRequestedPlayingOccurrenceIsASkip() {
        transitions.manualNext("a", "b", playing = true) {
            assertEquals(ListeningEnd.MANUAL_NEXT, transitions.departure("a", "b", seek))
            assertEquals(ListeningEnd.EXIT, transitions.departure("a", "b", seek))
        }
        transitions.manualNext("a", "b", playing = false) {
            assertEquals(ListeningEnd.EXIT, transitions.departure("a", "b", seek))
        }
        transitions.manualNext("a", "b", playing = true) {
            assertEquals(ListeningEnd.EXIT, transitions.departure("a", "other", seek))
        }
        transitions.manualNext("a", "b", playing = true) {
            assertEquals(ListeningEnd.EXIT, transitions.departure("other", "b", seek))
        }
    }

    @Test fun noOpReplacementAndAutomaticTransitionsNeverInheritAnEarlierCommand() {
        transitions.manualNext("a", "b", playing = true) {}
        assertEquals(ListeningEnd.EXIT, transitions.departure("a", "b", seek))
        transitions.manualNext("a", "b", playing = true) {
            assertEquals(ListeningEnd.AUTO, transitions.departure("a", "b", automatic))
        }
        transitions.manualNext("a", "b", playing = true) {
            assertEquals(ListeningEnd.EXIT, transitions.departure("a", "b", Player.DISCONTINUITY_REASON_REMOVE))
        }
        transitions.manualNext("a", "a", playing = true) {
            assertEquals(ListeningEnd.AUTO, transitions.departure("a", "a", automatic))
        }
    }

    @Test fun interruptionBelongsToOneEntryAndSuccessfulRecoveryClearsIt() {
        for (cause in listOf(ListeningEnd.SLEEP_TIMER, ListeningEnd.ERROR)) {
            transitions.interrupted("a", cause)
            assertEquals(ListeningEnd.EXIT, transitions.finish("other", ListeningEnd.EXIT))
            assertEquals(cause, transitions.finish("a", ListeningEnd.EXIT))
            assertEquals(ListeningEnd.EXIT, transitions.finish("a", ListeningEnd.EXIT))
            transitions.interrupted("a", cause)
            transitions.manualNext("a", "b", playing = false) {
                assertEquals(cause, transitions.departure("a", "b", seek))
            }
            transitions.interrupted("a", cause)
            transitions.resumed("a")
            transitions.manualNext("a", "b", playing = true) {
                assertEquals(ListeningEnd.MANUAL_NEXT, transitions.departure("a", "b", seek))
            }
        }
    }
}
