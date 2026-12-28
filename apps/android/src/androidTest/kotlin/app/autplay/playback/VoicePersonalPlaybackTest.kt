package app.autplay.playback

import androidx.media3.common.util.UnstableApi
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.library.projectMetadata
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.voice.VoiceIntent.Action
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.domain.LocalId
import app.autplay.voice.VoiceActions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

private typealias VoiceFixture = PlaybackServiceLifecycleTest.Fixture

@UnstableApi
@RunWith(AndroidJUnit4::class)
class VoicePersonalPlaybackTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun target(): VoiceTarget {
        val state = PlaybackRuntimeState.state.value
        return VoiceTarget(null, ActiveQueueContext.Loaded(requireNotNull(state.queueSnapshotId),
            state.queueEntryId, "USER"), state.localUserTrackRefId, PlaybackRuntimeState.selection.get())
    }

    private suspend fun VoiceFixture.command(action: Action, request: VoiceTarget = target()) =
        withContext(Dispatchers.Main) {
            VoiceActions(context, owner, PersonalWaveQueue(database), null) { emptySet() }
                .execute(request, action, { true }) { _, _ -> error("No confirmation expected") }
        }

    private suspend fun VoiceFixture.feedbackCount(index: Int) = database.useWriterConnection { writer ->
        writer.usePrepared("""SELECT count(*) FROM local_mutation_outbox
            WHERE aggregate_local_id=? AND event_type='USER_TRACK_PREFERENCE_SET'""") {
            it.bindText(1, tracks[index])
            check(it.step())
            it.getLong(0)
        }
    }

    @Test fun pausedFeedbackPreservesRatingAndDoesNotResumeOrRepeat(): Unit = runBlocking {
        val fixture = VoiceFixture()
        with(fixture) {
            try {
                start(List(3) { "readable" })
                await("first playing") { PlaybackRuntimeState.state.value.isPlaying }
                owner.dispatch(PlaybackCommand.Pause)
                await("paused") { !PlaybackRuntimeState.state.value.playWhenReady }
                val captured = target()
                val track = tracks[0]
                database.libraryDao().upsertPreference(UserTrackPreferenceEntity(
                    track, "NEUTRAL", 4, true, "LOCAL_ONLY", 0, 1))
                val saved = context.getString(R.string.voice_action_rating_saved)
                val unchanged = context.getString(R.string.voice_action_rating_unchanged)
                assertEquals(saved, command(Action.Like, captured))
                val liked = requireNotNull(database.libraryDao().preference(track))
                assertEquals("LIKED", liked.preference)
                assertNotNull(liked.likedAtMs)
                assertEquals(unchanged, command(Action.Like, captured))
                assertEquals(liked, database.libraryDao().preference(track))
                assertEquals(1L, feedbackCount(0))
                // Model a delayed navigation request issued just before a manual pause.
                assertFalse(withContext(Dispatchers.Main) {
                    PendingPlayback.send(owner, PendingPlayback(captured, PlaybackCommand.NextIfCurrent(entries[0])) { true })
                })
                assertEquals(saved, command(Action.Dislike, captured))
                assertEquals(unchanged, command(Action.Dislike, captured))
                val disliked = requireNotNull(database.libraryDao().preference(track))
                assertEquals("DISLIKED", disliked.preference)
                assertEquals(4, disliked.rating)
                assertTrue(disliked.excludedFromTaste)
                assertNull(disliked.likedAtMs)
                assertEquals(2L, feedbackCount(0))
                assertEquals(entries[0].value, PlaybackRuntimeState.state.value.queueEntryId)
                assertFalse(main { controller!!.playWhenReady })
            } finally { close() }
        }
    }

    @Test fun failedFeedbackAfterSkipRollsBackAndDoesNotSkipAgain(): Unit = runBlocking {
        val fixture = VoiceFixture()
        with(fixture) {
            try {
                start(List(3) { "readable" })
                await("first playing") { PlaybackRuntimeState.state.value.isPlaying }
                val request = target()
                database.useWriterConnection { writer ->
                    writer.usePrepared("""CREATE TEMP TRIGGER fail_voice_rating BEFORE INSERT ON local_mutation_outbox
                        WHEN NEW.event_type='USER_TRACK_PREFERENCE_SET' AND NEW.aggregate_local_id='${tracks[0]}'
                        BEGIN SELECT RAISE(ABORT,'TEST_VOICE_RATING'); END""") { it.step() }
                }
                val result = command(Action.Dislike, request)
                assertEquals(context.getString(R.string.voice_action_rating_skipped,
                    context.getString(R.string.voice_action_rating_failed)), result)
                assertEquals(entries[1].value, PlaybackRuntimeState.state.value.queueEntryId)
                assertNull(database.libraryDao().preference(tracks[0]))
                assertEquals(0L, feedbackCount(0))
                assertEquals(context.getString(R.string.voice_action_profile_queue_changed), command(Action.Dislike, request))
                assertEquals(entries[1].value, PlaybackRuntimeState.state.value.queueEntryId)
                assertNull(database.libraryDao().preference(tracks[1]))
                assertEquals(context.getString(R.string.voice_action_rating_skipped,
                    context.getString(R.string.voice_action_rating_saved)), command(Action.Dislike))
                assertEquals(entries[2].value, PlaybackRuntimeState.state.value.queueEntryId)
                assertEquals("DISLIKED", database.libraryDao().preference(tracks[1])?.preference)
                assertEquals(1L, feedbackCount(1))
                assertNull(database.libraryDao().preference(tracks[2]))
            } finally {
                database.useWriterConnection { writer ->
                    writer.usePrepared("DROP TRIGGER IF EXISTS temp.fail_voice_rating") { it.step() }
                }
                close()
            }
        }
    }

    private suspend fun VoiceFixture.personalSong(index: Int, genre: String = "punk rock") {
        val ref = tracks[index]
        val library = database.libraryDao()
        val local = requireNotNull(database.localAudioDao().state(audioIds[index]))
        database.localAudioDao().upsertState(local.copy(persistedUriPermission = true))
        library.upsertTrackRef(requireNotNull(library.trackRef(ref)).copy(rawTitle = "Voice song $index"))
        library.upsertEntry(LibraryEntryEntity(LocalId.random().value, null, ref, 1, "LOCAL", "LOCAL",
            "CLEAN", null, 0, null, 1, "legacy-unscoped", personalSave = true))
        database.withWriteTransaction {
            val doc = """{"revision":1,"state":"READY","fields":{"genres":["$genre"],"moods":["energy"]}}"""
            assertTrue(database.projectMetadata("legacy-unscoped", ref, Json.parseToJsonElement(doc).jsonObject))
        }
    }

    @Test fun selectsOnlyInsertedIdInShuffleAndRejectsLateManualOverride(): Unit = runBlocking {
        val fixture = VoiceFixture()
        with(fixture) {
            try {
                start(List(3) { "readable" }, queueIndices = listOf(0, 1))
                await("source active") { PlaybackRuntimeState.state.value.isPlaying }
                personalSong(0)
                val prior = target()
                val snapshot = requireNotNull(PlaybackRuntimeState.state.value.queueSnapshotId)
                val before = database.queueDao().entries(snapshot, 10)
                assertEquals(context.getString(R.string.voice_action_no_similar), command(Action.Similar, prior))
                assertEquals(before, database.queueDao().entries(snapshot, 10))
                personalSong(2)
                owner.dispatch(PlaybackCommand.SetShuffleEnabled(true))
                await("shuffle") { PlaybackRuntimeState.state.value.shuffleEnabled }
                val original = target()
                val result = command(Action.Similar, original)
                val after = database.queueDao().entries(snapshot, 10)
                assertEquals(result, 3, after.size)
                assertEquals(before[0], after[0])
                assertEquals(before[1].copy(position = 2L), after[2])
                assertEquals(tracks[2], after[1].localUserTrackRefId)
                assertTrue(after[1].automatic)
                assertNull(after[1].recommendationAttributionJson)
                assertEquals(result, after[1].queueEntryId, PlaybackRuntimeState.state.value.queueEntryId)
                assertTrue(PlaybackRuntimeState.state.value.shuffleEnabled)
                assertTrue(PlaybackRuntimeState.state.value.isPlaying)
                val delayed = target()
                owner.dispatch(PlaybackCommand.SelectQueueEntry(LocalId(snapshot), entries[1]))
                await("manual selection") { PlaybackRuntimeState.state.value.queueEntryId == entries[1].value }
                owner.dispatch(PlaybackCommand.SelectQueueEntry(LocalId(snapshot), entries[0],
                    LocalId(after[1].queueEntryId), delayed.selection))
                assertEquals(context.getString(R.string.voice_action_profile_queue_changed), command(Action.Similar, delayed))
                assertEquals(entries[1].value, PlaybackRuntimeState.state.value.queueEntryId)
                assertEquals(after, database.queueDao().entries(snapshot, 10))
            } finally { close() }
        }
    }

    @Test fun emptyWaveLeavesPlaybackAloneThenLocalWaveStartsThroughService(): Unit = runBlocking {
        val fixture = VoiceFixture()
        with(fixture) {
            try {
                start(List(3) { "readable" }, queueIndices = listOf(0))
                await("source active") { PlaybackRuntimeState.state.value.isPlaying }
                val previous = database.queueDao().activeSnapshotOnce()
                assertEquals(context.getString(R.string.voice_action_wave_empty), command(Action.StartWave))
                assertEquals(previous?.queueSnapshotId, database.queueDao().activeSnapshotOnce()?.queueSnapshotId)
                assertTrue(PlaybackRuntimeState.state.value.isPlaying)
                personalSong(1)
                val result = command(Action.StartWave)
                val snapshot = requireNotNull(database.queueDao().activeSnapshotOnce())
                rememberSnapshot(LocalId(snapshot.queueSnapshotId))
                assertTrue(result, PersonalWaveSession.isPersonalQueue(snapshot.sourceContextId))
                await("wave active") { PlaybackRuntimeState.state.value.let { it.isPlaying && it.localUserTrackRefId == tracks[1] } }
                assertTrue(database.queueDao().entries(snapshot.queueSnapshotId, 10).all { it.automatic })
            } finally { close() }
        }
    }
}
