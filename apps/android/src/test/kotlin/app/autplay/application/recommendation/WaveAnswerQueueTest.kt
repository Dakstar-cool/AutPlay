package app.autplay.application.recommendation

import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.local.entity.WaveFit
import app.autplay.data.local.entity.WaveSuitabilityEntity
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class WaveAnswerQueueTest {
    private fun id() = UUID.randomUUID().toString()
    private val profile = id()
    private val recording = "01941111-1111-7abc-8111-111111111111"
    private val target = WaveAnswerTarget(recording, "running")
    private val ref = UserTrackRefEntity(
        localUserTrackRefId = id(), serverUserTrackRefId = id(), localRecordingId = id(),
        serverRecordingId = recording, resolutionStatus = "RESOLVED", rawTitle = "Example",
        rawArtist = "Artist", rawAlbum = null, rawDurationMs = 180000, resolutionConfidence = null,
        syncState = "CLEAN", serverRowVersion = null, lastLocalSequence = 0,
        createdAtMs = 1, updatedAtMs = 1, deletedAtMs = null, serverProfileId = profile,
    )

    @Test fun onlyAnExactLiveServerProjectionCanResolveTheTarget() {
        assertTrue(ref.matchesWaveTarget(profile, target))
        assertTrue(ref.copy(localRecordingId = null).matchesWaveTarget(profile, target))
        for (invalid in listOf(
            ref.copy(serverProfileId = id()), ref.copy(serverUserTrackRefId = null),
            ref.copy(serverUserTrackRefId = "not-a-uuid"), ref.copy(serverRecordingId = id()),
            ref.copy(serverRecordingId = null, localRecordingId = recording),
            ref.copy(serverRecordingId = null, localUserTrackRefId = recording),
            ref.copy(syncState = "LOCAL_ONLY"), ref.copy(syncState = "DIRTY"),
            ref.copy(resolutionStatus = "UNRESOLVED"), ref.copy(deletedAtMs = 1),
        )) assertFalse(invalid.matchesWaveTarget(profile, target))
        for (key in listOf("l:$recording", "r:$recording", "s:$recording", UUID(0, 0).toString())) {
            assertFalse(ref.copy(serverRecordingId = key).matchesWaveTarget(profile, target.copy(serverRecordingId = key)))
        }
        assertFalse(ref.matchesWaveTarget(profile, target.copy(theme = "private")))
        assertFalse(target.toString().contains(recording))
        assertFalse(target.toString().contains(target.theme))
    }

    @Test fun projectionKeepsTheOriginalEventAndExplicitUndoIsAbsence() {
        val event = id()
        val local = ref.localUserTrackRefId
        val mutation = WaveAnswerMutation(event, recording, "running", 8, WaveFit.UNSURE,
            2000, 1000, "playlist-indirect-v1", 10)
        val expected = WaveSuitabilityEntity(profile, local, "running", WaveFit.UNSURE, "s:$recording",
            event, 2000, 1000, "playlist-indirect-v1", 10)
        assertEquals(expected, mutation.asSuitability(profile, local))
        assertEquals(expected, mutation.copy(baseRevision = 9).asSuitability(profile, local))
        val clear = WaveAnswerMutation(id(), recording, "running", 9, null, 2010, null, null, null)
        assertNull(clear.asSuitability(profile, local))
    }
}
