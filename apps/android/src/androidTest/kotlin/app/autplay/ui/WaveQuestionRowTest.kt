package app.autplay.ui

import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.recommendation.AudibleWaveTrack
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.recommendation.WaveQuestions
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.local.entity.WaveFit
import app.autplay.domain.LocalId
import app.autplay.playback.PlaybackRuntimeState
import app.autplay.playback.PlaybackUiState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class WaveQuestionRowTest {
    @get:Rule val compose = createComposeRule()

    @Test fun correctionsDismissalAndTrackChangeKeepTheAudibleTheme() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "wave-question-ui-${System.nanoTime()}.db"
        val db = AutPlayDatabase.open(context, name)
        val old = PlaybackRuntimeState.state.value
        val profile = "legacy-unscoped"
        val session = PersonalWaveSession.start("GENERAL", genre = "running")
        val queue = List(10) { NewPlaybackQueueEntry(LocalId.random(), LocalId.random(), "WAVE", "LOCAL_THEN_VAULT") }
        val eighth = queue[7]
        val ref = eighth.trackRefId.value
        val playback = PlaybackUiState(queueSnapshotId = session.id.value, queueEntryId = eighth.queueEntryId.value,
            localUserTrackRefId = ref, isPrepared = true, isPlaying = true)
        val visible = mutableStateOf(true)
        val target = requireNotNull(AudibleWaveTrack.from(profile, playback))
        val dao = db.libraryDao()
        fun rating() = runBlocking { dao.waveAnswer(profile, ref, "running")?.choice }
        fun open() {
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasTestTag("wave-fit-open") and isEnabled()).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("wave-fit-open").performClick()
        }
        fun choose(tag: String) {
            compose.onNodeWithTag("wave-fit-$tag").performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("wave-fit-close").fetchSemanticsNodes().isEmpty() }
        }
        try {
            runBlocking {
                val keys = queue.associate { it.trackRefId.value to "r:${it.trackRefId.value}" }
                for (id in keys.keys) dao.upsertTrackRef(UserTrackRefEntity(
                    localUserTrackRefId = id, serverUserTrackRefId = null, localRecordingId = null,
                    serverRecordingId = null, resolutionStatus = "UNRESOLVED", rawTitle = "Song",
                    rawArtist = "Artist", rawAlbum = null, rawDurationMs = 120000, resolutionConfidence = null,
                    syncState = "LOCAL_ONLY", serverRowVersion = null, lastLocalSequence = 0,
                    createdAtMs = 1, updatedAtMs = 1, deletedAtMs = null, serverProfileId = profile,
                ))
                PlaybackPersistenceRepository(db).activateQueue(session.id, queue, "USER", session.queueContext(null),
                    null, "GENERAL", 1, startEntryId = eighth.queueEntryId)
                val first = WaveQuestions.plan(null, profile, "previous", "running", queue, keys, setOf(ref))
                val next = WaveQuestions.plan(first, profile, session.id.value, "running", queue, keys, setOf(ref))
                dao.setWaveQuestion(requireNotNull(next))
            }
            PlaybackRuntimeState.publish(playback)
            compose.setContent {
                Surface { if (visible.value) WaveQuestionRow(db, target) { visible.value } }
            }
            open()
            choose("NO")
            assertEquals(WaveFit.NO, rating())
            open()
            compose.onNodeWithTag("wave-fit-NO").assertIsSelected()
            choose("PARTIAL")
            assertEquals(WaveFit.PARTIAL, rating())
            open()
            choose("UNSURE")
            assertEquals(WaveFit.UNSURE, rating())
            open()
            choose("clear")
            assertNull(rating())
            open()
            choose("STRONG")
            assertEquals(WaveFit.STRONG, rating())
            open()
            PlaybackRuntimeState.publish(playback.copy(queueEntryId = queue[8].queueEntryId.value))
            compose.onNodeWithTag("wave-fit-NO").performScrollTo().performClick()
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            assertEquals(WaveFit.STRONG, rating())
            PlaybackRuntimeState.publish(playback)
            compose.runOnIdle { visible.value = true }
            open()
            compose.onNodeWithTag("wave-fit-close").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("wave-fit-open").fetchSemanticsNodes().isEmpty() }
            runBlocking {
                assertNull(dao.waveAnswer(profile, ref, "workout"))
                val state = requireNotNull(dao.waveQuestion(profile))
                assertTrue(state.dismissed)
                assertEquals(1L, state.shownCount)
                assertEquals(1L, state.answeredCount)
                assertEquals(eighth.queueEntryId.value, db.queueDao().activeSnapshotOnce()?.currentEntryId)
            }
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            PlaybackRuntimeState.publish(old)
            db.close()
            context.deleteDatabase(name)
        }
    }
}
