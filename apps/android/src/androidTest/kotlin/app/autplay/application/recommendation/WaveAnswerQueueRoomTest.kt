package app.autplay.application.recommendation

import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.MusicAccountReset
import app.autplay.application.sync.OkHttpSyncTransport
import app.autplay.application.sync.SyncBindingInitializer
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.PlaylistWaveMember
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.local.entity.WaveFit
import app.autplay.data.local.entity.WaveQuestionDisplayEntity
import app.autplay.data.local.entity.WaveQuestionEntity
import app.autplay.data.security.CredentialStore
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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

    private fun libraryEntry(trackId: String) = LibraryEntryEntity(
        id(), id(), trackId, 1, "IMPORT", "LOCAL", "CLEAN", 1, 0, null, 1, profile,
    )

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
        db.libraryDao().upsertEntry(libraryEntry(ref))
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

    @Test fun onlyARealDisplayMovesTheMarkerAcrossRestartAndUnbinding(): Unit = runBlocking {
        val unseen = requireNotNull(db.libraryDao().waveQuestion(profile)).copy(shownCount = 0, shownAtMs = null)
        db.libraryDao().setWaveQuestion(unseen)
        assertNull(WaveQuestions.show(db, track) { false })
        assertNull(db.libraryDao().waveQuestionDisplay(profile))
        val prompt = requireNotNull(WaveQuestions.show(db, track) { true })
        val marker = WaveQuestionDisplayEntity(profile, ref, "s:${target.serverRecordingId}")
        assertEquals(marker, db.libraryDao().waveQuestionDisplay(profile))
        assertEquals(prompt, WaveQuestions.show(db, track) { true })
        assertEquals(1L, prompt.slot.shownCount)
        WaveQuestions.save(db, track, prompt, null, dismiss = true, stillPlaying = { true })
        val next = entries[8].trackRefId.value
        suspend fun schedule(snapshot: String, candidate: String) {
            val weights = PlaylistWaveWeights.combine(mapOf("gym" to mapOf(target.theme to .55)),
                listOf(PlaylistWaveMember("gym", candidate)))
            db.withWriteTransaction {
                WaveQuestions.schedule(db, profile, snapshot, target.theme, entries, weights)
            }
        }
        schedule("third", next)
        schedule("fourth", next)
        db.close()
        db = AutPlayDatabase.open(context, name)
        assertEquals(marker, db.libraryDao().waveQuestionDisplay(profile))
        val pending = requireNotNull(db.libraryDao().waveQuestion(profile))
        assertEquals(next, pending.refId)
        assertNull(pending.shownAtMs)
        schedule("fifth", ref)
        assertEquals(pending, db.libraryDao().waveQuestion(profile))
        assertTrue(rows().isEmpty())
        assertNull(answer())
        OfflineRecommendationRepository(db).purgeLocalRecommendationContext(profile)
        assertNull(db.libraryDao().waveQuestionDisplay(profile))
        assertNull(db.libraryDao().waveQuestion(profile))
        assertNotNull(db.libraryDao().trackRef(ref))
    }

    @Test fun displayAndCounterRollBackTogetherIfTheMarkerWriteFails(): Unit = runBlocking {
        val unseen = requireNotNull(db.libraryDao().waveQuestion(profile)).copy(shownCount = 0, shownAtMs = null)
        db.libraryDao().setWaveQuestion(unseen)
        db.useWriterConnection { connection ->
            connection.usePrepared("""
                CREATE TRIGGER reject_test_display BEFORE INSERT ON wave_question_display
                BEGIN SELECT RAISE(ABORT, 'qa_display_abort'); END
            """.trimIndent()) { it.step() }
        }
        val failure = runCatching { WaveQuestions.show(db, track) { true } }.exceptionOrNull()
        assertTrue(generateSequence(failure) { it.cause }.any { it.message?.contains("qa_display_abort") == true })
        assertEquals(unseen, db.libraryDao().waveQuestion(profile))
        assertNull(db.libraryDao().waveQuestionDisplay(profile))
        assertTrue(rows().isEmpty())
        assertNull(answer())
    }

    @Test fun aDeletedOrReassignedReferenceCannotCarryItsOldMarkerForward(): Unit = runBlocking {
        val dao = db.libraryDao()
        val original = requireNotNull(dao.trackRef(ref))
        val marker = WaveQuestionDisplayEntity(profile, ref, original.waveRecordingKey())
        val weights = PlaylistWaveWeights.combine(mapOf("gym" to mapOf(target.theme to .55)),
            listOf(PlaylistWaveMember("gym", entries[8].trackRefId.value)))
        for (replacement in listOf(original.copy(deletedAtMs = 2L), original.copy(serverRecordingId = id()))) {
            dao.upsertTrackRef(original)
            dao.setWaveQuestionDisplay(marker)
            dao.upsertTrackRef(replacement)
            db.withWriteTransaction {
                WaveQuestions.schedule(db, profile, id(), target.theme, entries, weights)
            }
            assertNull(dao.waveQuestionDisplay(profile))
        }
        assertTrue(rows().isEmpty())
        assertNull(answer())
    }

    @Test fun correctionsAndUndoSurviveRestartAndAnExplicitM5Rotation(): Unit = runBlocking {
        val first = save(WaveFit.NO)
        assertEquals(first.answer, answer())
        if (!WaveQuestions.pilot) {
            assertTrue(rows().isEmpty())
            assertFalse(queue.prepareRead(session, target))
            assertNull(queue.begin(session, target))
            val localCorrection = save(WaveFit.PARTIAL)
            db.close()
            db = AutPlayDatabase.open(context, name)
            assertEquals(localCorrection.answer, answer())
            save(null)
            assertNull(answer())
            assertTrue(rows().isEmpty())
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

    @Test fun aRemovedEntryLeavesNewDecisionsLocalUntilAnotherExplicitEdit(): Unit = runBlocking {
        val dao = db.libraryDao()
        val original = requireNotNull(dao.entryForTrack(ref))
        dao.upsertEntry(original.copy(removedAtMs = 2, syncState = "DIRTY"))
        val local = save(WaveFit.PARTIAL)
        assertEquals(local.answer, answer())
        assertTrue(rows().isEmpty())
        val alias = requireNotNull(dao.trackRef(ref)).copy(localUserTrackRefId = id(), serverUserTrackRefId = id())
        dao.upsertTrackRef(alias)
        dao.upsertEntry(libraryEntry(alias.localUserTrackRefId))
        assertFalse(queue.prepareRead(session, target))
        assertTrue(rows().isEmpty())
        dao.upsertEntry(original)
        assertFalse(queue.prepareRead(session, target))
        assertNull(queue.begin(session, target))
        assertTrue(rows().isEmpty())
        val changed = save(WaveFit.STRONG)
        assertEquals(changed.answer, answer())
        if (WaveQuestions.pilot) {
            assertEquals(changed.answer?.eventId, requireNotNull(queue.begin(session, target)).eventId)
        } else assertTrue(rows().isEmpty())
    }

    @Test fun aReplyWaitsForALiveSameProfileLibraryEntryAndConfirmedAvailability(): Unit = runBlocking {
        if (!WaveQuestions.pilot) return@runBlocking
        val dao = db.libraryDao()
        val original = requireNotNull(dao.entryForTrack(ref))
        val local = save(WaveFit.NO)
        val sent = requireNotNull(queue.begin(session, target))
        val request = rows().single().snapshot
        val unavailable = listOf(original.copy(serverProfileId = id()), original.copy(removedAtMs = 2)) +
            listOf("AVAILABLE", "PENDING", "NOT_FOUND", "AMBIGUOUS", "REMOVED").map {
                original.copy(availabilityStatus = it)
            }
        for (entry in unavailable) {
            dao.upsertEntry(entry)
            assertTrue(queue.targets(session).isEmpty())
            assertFalse(queue.prepareRead(session, target))
            assertFalse(queue.finish(session, sent, WaveAnswerStatus.APPLIED, state(sent)))
            assertArrayEquals(request, rows().single().snapshot)
            assertEquals(local.answer, answer())
        }
        for (status in listOf("LOCAL", "VAULT", "EXTERNAL")) {
            dao.upsertEntry(original.copy(availabilityStatus = status))
            assertEquals(sent, queue.begin(session, target))
        }
        assertTrue(queue.finish(session, sent, WaveAnswerStatus.REPLAY, state(sent)))
        assertTrue(queue.targets(session, pendingOnly = true).isEmpty())
    }

    @Test fun answerOnAnotherLiveReferenceSuppressesAnAlreadyPlannedQuestion(): Unit = runBlocking {
        val dao = db.libraryDao()
        val unseen = requireNotNull(dao.waveQuestion(profile)).copy(shownCount = 0, shownAtMs = null)
        dao.setWaveQuestion(unseen)
        val prior = requireNotNull(WaveQuestions.current(db, track))
        val alias = requireNotNull(dao.trackRef(ref)).copy(
            localUserTrackRefId = "00000000-0000-4000-8000-000000000000", serverUserTrackRefId = id(),
        )
        dao.upsertTrackRef(alias)
        dao.upsertEntry(libraryEntry(alias.localUserTrackRefId))
        val first = db.waveAnswerQueueDao().tracks(profile, target.serverRecordingId).first().localUserTrackRefId
        assertEquals(alias.localUserTrackRefId, first)
        val reply = WaveAnswerMutation(id(), target.serverRecordingId, target.theme, 0,
            WaveFit.UNSURE, 2000, 1000, "playlist-indirect-v1", 8)
        val remote = requireNotNull(reply.asSuitability(profile, first))
        if (WaveQuestions.pilot) {
            assertTrue(queue.prepareRead(session, target))
            assertTrue(queue.receive(session, target, state(reply)))
        } else {
            dao.setWaveSuitability(remote)
        }
        assertNull(answer())
        assertEquals(remote, dao.waveAnswer(profile, first, target.theme))
        assertNull(WaveQuestions.current(db, track))
        assertNull(WaveQuestions.show(db, track) { true })
        assertEquals(unseen, dao.waveQuestion(profile))
        assertNull(dao.waveQuestionDisplay(profile))

        // A decision received before the next queue is planned also prevents an extra eligible turn.
        val weights = PlaylistWaveWeights.combine(mapOf("gym" to mapOf(target.theme to .55)),
            listOf(PlaylistWaveMember("gym", ref)), dao.waveSuitability(profile))
        assertTrue(weights.answered(ref, target.theme))
        db.withWriteTransaction { WaveQuestions.schedule(db, profile, id(), target.theme, entries, weights) }
        assertEquals(unseen, dao.waveQuestion(profile))
        for (stale in listOf(alias.copy(deletedAtMs = 3L), alias.copy(serverRecordingId = id()))) {
            dao.upsertTrackRef(stale)
            assertEquals(prior, WaveQuestions.current(db, track))
        }
        dao.upsertTrackRef(alias)
        assertNull(WaveQuestions.current(db, track))
        if (WaveQuestions.pilot) {
            val undo = WaveAnswerMutation(id(), target.serverRecordingId, target.theme, 1, null, 2001, null, null, null)
            assertTrue(queue.receive(session, target, state(undo)))
        } else {
            dao.clearWaveSuitability(profile, first, target.theme)
        }
        assertNotNull(WaveQuestions.show(db, track) { true })
        assertEquals(WaveFit.STRONG, save(WaveFit.STRONG).answer?.choice)
        assertEquals(WaveFit.NO, save(WaveFit.NO).answer?.choice)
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

    @Test fun musicResetRemovesPendingAndLocalAnswersBeforeRetryingAnAcknowledgement(): Unit = runBlocking {
        val local = save(WaveFit.NO)
        val sent = queue.begin(session, target)
        assertEquals(WaveQuestions.pilot, sent != null)
        val foreign = rows().singleOrNull()?.copy(profileId = id(), ownerId = id())
        if (foreign != null) assertTrue(db.waveAnswerQueueDao().insert(foreign) > 0L)
        val binding = ClientEventBinding(UserId(owner.ownerId.toString()), owner.deviceId, ServerProfileId(profile))
        val before = requireNotNull(db.syncDao().cursor(profile)).journalEpoch
        val resetId = id()
        var loseAck = true
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.encodedPath == "/api/v1/account/music-reset")
            if (request.method == "PUT" && loseAck) {
                loseAck = false
                throw java.io.IOException("Synthetic lost reset acknowledgement")
            }
            val body = """{"reset_id":"$resetId","pending":${request.method == "GET"}}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val credentials = object : CredentialStore {
            override suspend fun read(profileId: ServerProfileId) =
                "test-access".encodeToByteArray().takeIf { profileId == binding.serverProfileId }
            override suspend fun write(profileId: ServerProfileId, material: ByteArray) = error("Unexpected rotation")
            override suspend fun clear(profileId: ServerProfileId) = error("Unexpected clear")
        }
        val transport = OkHttpSyncTransport("https://127.0.0.1/api/v1", credentials, client)
        var stops = 0
        val reset = MusicAccountReset(db, transport) { stops++ }
        assertNotNull(local.answer)
        assertTrue(runCatching { reset.recover(binding) }.isFailure)
        assertFalse(loseAck)
        assertTrue(rows().isEmpty())
        assertNull(answer())
        val epoch = requireNotNull(db.syncDao().cursor(profile)).journalEpoch
        assertNotEquals(before, epoch)
        assertEquals(epoch, reset.recover(binding).journalEpoch?.value)
        assertEquals(1, stops)
        if (sent != null) {
            assertFalse(queue.finish(session, sent, WaveAnswerStatus.REPLAY, state(sent), before))
            val row = requireNotNull(foreign)
            assertTrue(db.waveAnswerQueueDao().containsTarget(row.profileId, row.serverRecordingId, row.theme))
        }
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
        val epoch = requireNotNull(queue.journalEpoch(session))
        val pair = WaveAnswerConflict(request, WaveAnswerState(1, other))
        assertFalse(queue.review(session, pair, WaveConflictAction.ACCEPT_REMOTE, state(other), id()))
        assertFalse(queue.review(session, pair.copy(local = request.copy(eventId = id())),
            WaveConflictAction.KEEP_LOCAL, state(other), epoch))
        assertTrue(queue.review(session, pair, WaveConflictAction.KEEP_LOCAL, state(other), epoch))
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
