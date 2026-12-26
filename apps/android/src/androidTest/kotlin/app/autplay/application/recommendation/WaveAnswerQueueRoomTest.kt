package app.autplay.application.recommendation

import androidx.room3.useWriterConnection
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncBindingInitializer
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.local.entity.WaveFit
import app.autplay.data.local.entity.WaveQuestionEntity
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Synthetic Room evidence only. No account, HTTP transport, media or listening event is involved. */
class WaveAnswerQueueRoomTest {
    private fun id() = UUID.randomUUID().toString()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "wave-answer-${id()}.db"
    private val owner = WaveAnswerBinding(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
        UUID.randomUUID(), DeviceId.random(), 1, id(), 0, id())
    private val profile = owner.profileId.toString()
    private val session = WaveAnswerSession(owner, supported = true)
    private val target = WaveAnswerTarget(id(), "running")
    private val wave = PersonalWaveSession.start("GENERAL", genre = target.theme)
    private val entries = List(10) {
        NewPlaybackQueueEntry(LocalId.random(), LocalId.random(), "WAVE", "LOCAL_THEN_VAULT")
    }
    private val eighth = entries[7]
    private val ref = eighth.trackRefId.value
    private val track = AudibleWaveTrack(profile, wave.id.value, eighth.queueEntryId.value, ref)
    private lateinit var db: AutPlayDatabase
    private var active: WaveAnswerBinding? = owner
    private val queue get() = WaveAnswerQueue(db) { active }

    @Before fun seed(): Unit = runBlocking {
        db = AutPlayDatabase.open(context, name)
        val client = ClientEventBinding(UserId(owner.ownerId.toString()), owner.deviceId, ServerProfileId(profile))
        val epoch = SyncBindingInitializer(db).ensure(client).journalEpoch
        for (entry in entries) {
            db.libraryDao().upsertTrackRef(UserTrackRefEntity(
                localUserTrackRefId = entry.trackRefId.value, serverUserTrackRefId = id(), localRecordingId = null,
                serverRecordingId = if (entry == eighth) target.serverRecordingId else id(),
                resolutionStatus = "RESOLVED", rawTitle = "Example", rawArtist = "Artist", rawAlbum = null,
                rawDurationMs = 180000, resolutionConfidence = null, syncState = "CLEAN",
                serverRowVersion = 1, lastLocalSequence = 0, createdAtMs = 1, updatedAtMs = 1,
                deletedAtMs = null, serverProfileId = profile,
            ))
        }
        PlaybackPersistenceRepository(db).activateQueue(wave.id, entries, "USER",
            wave.queueContext(client.copy(journalEpoch = LocalId(epoch))), profile, "GENERAL", 1,
            startEntryId = eighth.queueEntryId)
        db.libraryDao().setWaveQuestion(WaveQuestionEntity(profile, wave.id.value, 2, 1, 0,
            eighth.queueEntryId.value, ref, "s:${target.serverRecordingId}", target.theme, 8, 1000))
    }

    @After fun close() {
        if (::db.isInitialized) db.close()
        context.deleteDatabase(name)
    }

    private suspend fun save(choice: WaveFit?): WavePrompt = requireNotNull(
        WaveQuestions.save(db, track, requireNotNull(WaveQuestions.current(db, track)), choice,
            stillPlaying = { true }, queue = queue)
    )

    private suspend fun rows() = db.waveAnswerQueueDao().listForBinding(profile, owner.ownerId.toString(),
        owner.sonaId.toString(), owner.bindingId.toString(), owner.deviceId.value, 1, owner.sessionFamilyId)

    private suspend fun answer() = db.libraryDao().waveAnswer(profile, ref, target.theme)

    private fun state(m: WaveAnswerMutation) = WaveAnswerWire.encodeState(WaveAnswerState(m.baseRevision + 1, m))

    @Test fun correctionsAndUndoSurviveRestartAndAnExplicitM5Rotation(): Unit = runBlocking {
        val first = save(WaveFit.NO)
        assertEquals(first.answer, answer())
        if (!WaveQuestions.pilot) {
            assertTrue(rows().isEmpty())
            assertFalse(queue.prepareRead(session, target))
            assertNull(queue.begin(session, target))
            return@runBlocking
        }
        assertEquals(listOf(target), queue.targets(session))
        assertEquals(listOf(target), queue.targets(session, pendingOnly = true))
        assertTrue(queue.targets(session.copy(supported = false)).isEmpty())
        assertNull(queue.begin(session.copy(supported = false), target))
        val previousJournal = id()
        assertNull(queue.begin(session, target, previousJournal))
        val sent = requireNotNull(queue.begin(session, target))
        assertFalse(queue.finish(session, sent, WaveAnswerStatus.APPLIED, state(sent), previousJournal))
        assertFalse(queue.receive(session, target, state(sent), previousJournal))
        assertEquals(first.answer, sent.asSuitability(profile, ref))
        val correction = save(WaveFit.PARTIAL)
        db.close()
        db = AutPlayDatabase.open(context, name)
        assertEquals(sent, queue.begin(session, target))
        assertTrue(queue.finish(session, sent, WaveAnswerStatus.REPLAY, state(sent)))
        assertEquals(correction.answer, answer())
        val corrected = requireNotNull(queue.begin(session, target))
        assertEquals(1L, corrected.baseRevision)
        assertEquals(correction.answer, corrected.asSuitability(profile, ref))
        assertTrue(queue.finish(session, corrected, WaveAnswerStatus.APPLIED, state(corrected)))
        assertTrue(queue.targets(session, pendingOnly = true).isEmpty())
        save(null)
        assertNull(answer())
        val undo = requireNotNull(queue.begin(session, target))
        assertNull(undo.choice)
        assertEquals(2L, undo.baseRevision)
        val successor = owner.copy(sessionId = id(), sessionGeneration = 1)
        active = successor
        val live = WaveAnswerSession(successor, true)
        assertFalse(queue.finish(session, undo, WaveAnswerStatus.APPLIED, state(undo)))
        assertNull(queue.begin(live, target))
        val fresh = target.copy(theme = "tag:ambient")
        assertTrue(queue.prepareRead(live, fresh))
        assertEquals(2, rows().size)
        assertTrue(queue.rotate(owner, successor))
        assertTrue(queue.rotate(owner, successor))
        assertTrue(rows().all { it.sessionId == successor.sessionId })
        assertFalse(queue.finish(live, undo, WaveAnswerStatus.APPLIED, state(undo)))
        assertEquals(undo, queue.begin(live, target))
        assertTrue(queue.finish(live, undo, WaveAnswerStatus.REPLAY, state(undo)))
        assertFalse(queue.receive(live, target, state(corrected)))
        assertNull(answer())
        assertNull(queue.begin(live, target))
        assertEquals(2, rows().size)
    }

    @Test fun refreshFailureCannotDetachAnExistingProjectionAndTwoRotationsPreserveTheRequest(): Unit = runBlocking {
        if (!WaveQuestions.pilot) return@runBlocking
        val first = save(WaveFit.STRONG)
        val sent = requireNotNull(queue.begin(session, target))
        active = null
        for (edit in listOf(WaveFit.NO, null)) {
            val failure = runCatching {
                WaveQuestions.save(db, track, first, edit, stillPlaying = { true }, queue = queue)
            }.exceptionOrNull()
            assertTrue(generateSequence(failure) { it.cause }.any { it.message == "WAVE_ANSWER_QUEUE_UNAVAILABLE" })
            assertEquals(first.answer, answer())
        }
        val middle = owner.copy(sessionId = id(), sessionGeneration = 1)
        val latest = owner.copy(sessionId = id(), sessionGeneration = 2)
        db.close()
        db = AutPlayDatabase.open(context, name)
        active = latest
        val resumed = WaveAnswerSession(latest, true)
        assertFalse(queue.rotate(middle, latest))
        assertFalse(queue.rotate(owner, latest))
        assertEquals(owner.sessionId, rows().single().sessionId)
        assertTrue(queue.rotate(listOf(owner, middle), latest))
        assertTrue(queue.rotate(listOf(owner, middle), latest))
        assertEquals(latest.sessionId, rows().single().sessionId)
        assertFalse(queue.finish(resumed, sent, WaveAnswerStatus.APPLIED, state(sent)))
        assertEquals(sent, queue.begin(resumed, target))
        assertTrue(queue.finish(resumed, sent, WaveAnswerStatus.REPLAY, state(sent)))
        save(null)
        assertNull(answer())
        assertNull(requireNotNull(queue.begin(resumed, target)).choice)
    }

    @Test fun queueAndLocalAnswerRollbackTogetherWhenRoomRejectsTheProjection(): Unit = runBlocking {
        db.useWriterConnection { connection ->
            connection.usePrepared("""
                CREATE TRIGGER reject_test_answer BEFORE INSERT ON wave_suitability
                BEGIN SELECT RAISE(ABORT, 'qa_answer_abort'); END
            """.trimIndent()) { it.step() }
        }
        val failure = runCatching { save(WaveFit.NO) }.exceptionOrNull()
        assertTrue(generateSequence(failure) { it.cause }.any { it.message?.contains("qa_answer_abort") == true })
        assertTrue(rows().isEmpty())
        assertNull(answer())
        assertEquals(0L, requireNotNull(db.libraryDao().waveQuestion(profile)).answeredCount)
    }

    @Test fun unboundAnswerAndLaterLocalOnlyClearNeverCreateAServerMutation(): Unit = runBlocking {
        active = null
        save(WaveFit.STRONG)
        assertEquals(WaveFit.STRONG, answer()?.choice)
        active = owner
        assertFalse(queue.prepareRead(session, target))
        save(null)
        assertTrue(rows().isEmpty())
        assertNull(answer())
        assertNull(queue.begin(session, target))
    }

    @Test fun staleRepliesCannotChangeAReassignedTrackOrRecreateADeletedQueue(): Unit = runBlocking {
        val epoch = queue.journalEpoch(session)
        assertEquals(WaveQuestions.pilot, epoch != null)
        assertFalse(queue.prepareRead(session, target, expectedJournalEpoch = id()))
        assertTrue(rows().isEmpty())
        val eligible = queue.prepareRead(session, target, expectedJournalEpoch = epoch)
        assertEquals(WaveQuestions.pilot, eligible)
        val reply = WaveAnswerMutation(id(), target.serverRecordingId, target.theme, 0,
            WaveFit.STRONG, 2000, 1000, "playlist-indirect-v1", 8)
        val original = requireNotNull(db.libraryDao().trackRef(ref))
        db.libraryDao().upsertTrackRef(original.copy(serverRecordingId = id()))
        assertFalse(queue.receive(session, target, state(reply)))
        assertNull(answer())
        db.libraryDao().upsertTrackRef(original)
        assertEquals(eligible, queue.receive(session, target, state(reply)))
        assertEquals(if (eligible) reply.asSuitability(profile, ref) else null, answer())
        val undo = WaveAnswerMutation(id(), target.serverRecordingId, target.theme, 1, null, 2001, null, null, null)
        assertEquals(eligible, queue.receive(session, target, state(undo)))
        assertNull(answer())
        db.waveAnswerQueueDao().clearProfile(profile)
        assertFalse(queue.receive(session, target, state(reply)))
        assertTrue(rows().isEmpty())
        assertNull(answer())
    }

    @Test fun conflictIsResolvedAtTheObservedRevisionAndRollbackRequiresANewBinding(): Unit = runBlocking {
        val local = save(WaveFit.PARTIAL)
        val initial = queue.begin(session, target)
        if (!WaveQuestions.pilot) {
            assertNull(initial)
            assertTrue(rows().isEmpty())
            return@runBlocking
        }
        val request = requireNotNull(initial)
        val other = request.copy(eventId = id(), choice = WaveFit.NO, answeredAtMs = 1001)
        assertTrue(queue.finish(session, request, WaveAnswerStatus.CONFLICT, state(other)))
        assertEquals(local.answer, answer())
        assertNull(queue.begin(session, target))
        assertEquals(request, queue.local(session, target))
        assertTrue(queue.targets(session, pendingOnly = true).isEmpty())
        assertEquals(listOf(target), queue.targets(session))
        assertEquals(other, queue.conflict(session, target)?.mutation)
        assertFalse(queue.acceptRemote(session, target, 2))
        assertTrue(queue.keepLocal(session, target, 1))
        val resolved = requireNotNull(queue.begin(session, target))
        assertNotEquals(request.eventId, resolved.eventId)
        assertEquals(1L, resolved.baseRevision)
        assertEquals(resolved.asSuitability(profile, ref), answer())
        assertFalse(queue.finish(session, resolved, WaveAnswerStatus.CONFLICT, "null"))
        db.close()
        db = AutPlayDatabase.open(context, name)
        assertNull(queue.begin(session, target))
        assertFalse(queue.prepareRead(session, target))
        assertEquals(resolved.asSuitability(profile, ref), answer())
        assertTrue(queue.targets(session).isEmpty())
    }
}
