package app.autplay.voice

import app.autplay.application.playback.ActiveQueueContext
import app.autplay.playback.PlaybackRuntimeState
import app.autplay.playback.PlaybackUiState
import app.autplay.playback.VoiceTarget
import org.junit.Assert.*
import org.junit.Test

class VoiceTargetTest {
    @Test fun noTransferToAnotherEntryEvenForTheSameRecording() {
        val state = PlaybackUiState(queueSnapshotId = "queue", queueEntryId = "first", localUserTrackRefId = "track")
        val target = VoiceTarget(null, ActiveQueueContext.Loaded("queue", "first", "USER"),
            "track", PlaybackRuntimeState.selection.get())
        assertTrue(target.matches(state))
        assertFalse(target.matches(state.copy(queueSnapshotId = "replacement")))
        assertFalse(target.matches(state.copy(queueEntryId = "second")))
        assertFalse(target.matches(state.copy(localUserTrackRefId = "different")))
        assertFalse(target.copy(selection = target.selection - 1).matches(state))
        for (type in listOf("WAVE", "GUEST_WAVE", "UNKNOWN")) {
            assertFalse(target.copy(queue = ActiveQueueContext.Loaded("queue", "first", type)).matches(state))
        }
        assertFalse(target.copy(queue = ActiveQueueContext.Loading).matches(state))
        assertFalse(target.copy(queue = ActiveQueueContext.Unavailable).matches(state))
        val absent = target.copy(queue = ActiveQueueContext.Absent, trackId = null)
        assertFalse(absent.matches(state))
        assertTrue(absent.matches(PlaybackUiState()))
    }
}
