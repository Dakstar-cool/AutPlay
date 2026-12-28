package app.autplay.ui.playlist

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.room3.useWriterConnection
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.library.MomentRepository
import app.autplay.domain.LocalId
import app.autplay.playback.MomentClip
import app.autplay.playback.MomentMode
import app.autplay.playback.MomentStatus
import app.autplay.playback.PlaybackRuntimeState
import app.autplay.playback.PlaybackServiceLifecycleTest
import app.autplay.playback.loadMomentSource
import app.autplay.ui.AutPlayTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

@UnstableApi
class JointMomentPlayTest {
    @get:Rule val compose = createComposeRule()

    @Test fun playEditedSetFromPausedOriginalWaitsOnlyAtSecondClip() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "app.autplay.qa.cold119")
        val fixture = PlaybackServiceLifecycleTest.Fixture(entryCount = 1)
        val db = fixture.database
        val queue = db.queueDao()
        val repo = MomentRepository(db, "legacy-unscoped")
        val ref = fixture.tracks.single()
        val name = "Joint-" + ref.take(8)
        val id = repo.configure(null, name, MomentMode.SETS, 2)
        try {
            fixture.start(listOf("readable"), startPositionMs = 25_000)
            val original = checkNotNull(queue.activeSnapshotOnce())
            val originalEntry = fixture.entries.single().value
            fixture.await("original WAV playing") {
                fixture.main {
                    checkNotNull(fixture.controller).run {
                        currentMediaItem?.mediaId == originalEntry && isPlaying && duration == 40_000L
                    }
                }
            }
            fixture.main { checkNotNull(fixture.controller).pause() }
            fixture.await("original paused in service and controller") {
                val state = PlaybackRuntimeState.state.value
                state.queueSnapshotId == original.queueSnapshotId && state.queueEntryId == originalEntry &&
                    state.isPrepared && !state.playWhenReady && !state.isPlaying &&
                    fixture.main { checkNotNull(fixture.controller).run { !playWhenReady && !isPlaying } }
            }
            val source = loadMomentSource(context, repo.profile, ref, originalEntry, 25_000, 40_000)
            val second = MomentClip(source.version, 2_000, 4_000)
            val first = MomentClip(source.version, 14_000, 19_000)
            repo.save(id, ref, second)
            repo.save(id, ref, first.copy(startMs = 13_000))
            val saved = repo.dao.snapshot(repo.profile, id).last().entry
            repo.save(id, ref, first, saved)
            repo.move(checkNotNull(repo.dao.entry(repo.profile, saved.id)), -1)
            assertEquals(saved.id, repo.dao.snapshot(repo.profile, id).first().entry.id)

            compose.setContent { AutPlayTheme { MomentButton() } }
            compose.onNodeWithTag("moments").performClick()
            compose.waitUntil(12_000) { compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(name).performClick()
            val range = context.getString(R.string.moments_range, "00:14", "00:19", "00:05")
            compose.waitUntil(12_000) { compose.onAllNodesWithText(range).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithText(context.getString(R.string.moments_play))[0].assertIsEnabled().performClick()

            // The Room transaction can finish while the dialog coroutine still has to dispatch StartQueue.
            compose.waitUntil(12_000) { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
            val active = checkNotNull(queue.activeSnapshotOnce())
            assertEquals("moments:$id", active.sourceContextId)
            assertEquals("PLAYLIST", active.queueType)
            assertEquals("MOMENT", active.listeningContext)
            assertTrue(active.queueSnapshotId != original.queueSnapshotId)
            val entries = queue.entries(active.queueSnapshotId, 3)
            assertEquals(listOf(first.encode(), second.encode()), entries.map { it.moment })
            assertTrue(entries.all { it.localUserTrackRefId == ref && it.queueEntryId != originalEntry })
            val (playing, next) = entries.map { it.queueEntryId }
            assertEquals(playing, active.currentEntryId)
            compose.waitUntil(12_000) {
                val state = PlaybackRuntimeState.state.value
                state.queueSnapshotId == active.queueSnapshotId && state.queueEntryId == playing &&
                    state.localUserTrackRefId == ref && state.isPlaying && state.playWhenReady
            }
            fixture.await("edited first clip advancing on the original controller") {
                MomentStatus.waiting.value == null && fixture.main {
                    checkNotNull(fixture.controller).run {
                        currentMediaItem?.mediaId == playing && isPlaying && currentPosition > 0 && duration == 5_000L
                    }
                }
            }
            var eventId: String? = null
            fixture.await("first clip listening event") {
                eventId = queue.activeSnapshotOnce()?.takeIf {
                    it.queueSnapshotId == active.queueSnapshotId && it.currentEntryId == playing
                }?.activeListeningEventId
                eventId != null
            }
            fixture.await("SETS paused at the start of the second clip") {
                val wait = MomentStatus.waiting.value
                val state = PlaybackRuntimeState.state.value
                wait?.entry == next && wait.deadline == null &&
                    state.queueSnapshotId == active.queueSnapshotId && state.queueEntryId == next &&
                    !state.isPlaying && !state.playWhenReady && fixture.main {
                        checkNotNull(fixture.controller).run {
                            currentMediaItem?.mediaId == next && playbackState == Player.STATE_READY &&
                                !playWhenReady && currentPosition == 0L && duration == 2_000L
                        }
                    }
            }
            fixture.await("first clip finished automatically") {
                val event = db.historyDao().event(checkNotNull(eventId))
                event?.momentEnd == "AUTO" && event.momentRange == first.encode()
            }
            val played = checkNotNull(db.historyDao().event(checkNotNull(eventId))).playedMs
            assertTrue("First clip counted $played ms", played in 4_000L..5_000L)
            val intact = loadMomentSource(context, repo.profile, ref, null, 0, null)
            assertEquals(source.version, intact.version)
            assertEquals(40_000L, intact.bounds.durationMs)
            assertEquals(40_000L, db.libraryDao().trackRef(ref)?.rawDurationMs)
        } finally {
            try {
                queue.activeSnapshotOnce()?.takeIf { it.sourceContextId == "moments:$id" }?.let {
                    fixture.rememberSnapshot(LocalId(it.queueSnapshotId))
                }
            } finally {
                try {
                    fixture.close()
                } finally {
                    db.useWriterConnection { connection ->
                        connection.usePrepared("DELETE FROM moment_entry WHERE playlistId=?") { it.bindText(1, id); it.step() }
                        connection.usePrepared("DELETE FROM moment_playlist WHERE id=?") { it.bindText(1, id); it.step() }
                    }
                }
            }
        }
    }
}
