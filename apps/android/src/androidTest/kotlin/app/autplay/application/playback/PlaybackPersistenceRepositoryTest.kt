package app.autplay.application.playback

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.library.LocalSliceErrorCode
import app.autplay.application.library.LocalSliceException
import app.autplay.application.library.SliceFailureInjector
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.recommendation.WAVE_DAY_MS
import app.autplay.application.recommendation.selectSongRefs
import app.autplay.application.server.ServerRecommendationItem
import app.autplay.application.server.ServerRecommendationResult
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncBindingInitializer
import app.autplay.beginWaveSelection
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.DownloadIntentEntity
import app.autplay.data.local.entity.ListeningEventEntity
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.local.entity.WaveQuestionEntity
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.playback.PlaybackSessionOwnerBinding
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaybackPersistenceRepositoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val databaseName = "autplay-p08-playback.db"
    private lateinit var database: AutPlayDatabase

    @Before fun setUp() {
        context.deleteDatabase(databaseName)
        database = AutPlayDatabase.open(context, databaseName)
    }

    @After fun tearDown() {
        database.close()
        context.deleteDatabase(databaseName)
    }

    @Test fun changedSelectionRollsBackTheWholeNestedQueueWrite() = runBlocking {
        val repository = PlaybackPersistenceRepository(database)
        database.libraryDao().upsertTrackRef(track(id(401), uuid(402)))
        fun entries(seed: Int) = listOf(NewPlaybackQueueEntry(id(seed), id(401), "LIBRARY", "LOCAL_THEN_VAULT"))
        repository.activateQueue(id(403), entries(404), "LIBRARY", null, null, "GENERAL", 1)
        val previous = database.queueDao().activeSnapshotOnce()
        val selection = AtomicLong(1)
        val committed = repository.selectedQueues.activate(id(405), { selection.get() == 1L }) {
            repository.activateQueue(id(405), entries(406), "LIBRARY", null, null, "GENERAL", 2)
            selection.incrementAndGet()
        }
        assertEquals(false, committed)
        assertEquals(previous, database.queueDao().activeSnapshotOnce())
        assertNull(database.queueDao().snapshot(id(405).value))
        assertNull(database.queueDao().entry(id(406).value))
    }

    @Test fun cleanupKeepsTheRestoredQueueAndItsRollbackBoundaryAcrossReopen() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val dao = database.queueDao()
        database.libraryDao().upsertTrackRef(track(id(1), uuid(2)))
        val download = DownloadIntentEntity(
            uuid(3), uuid(1), null, uuid(4), "USER_DOWNLOAD", "ORIGINAL", "VAULT",
            "COMPLETED", null, 1, 1, 1,
        )
        database.localAudioDao().upsertDownloadIntent(download)
        for (i in 1..12) {
            val entries = (1..3).map { NewPlaybackQueueEntry(id(100 * i + it), id(1), "LIBRARY", "LOCAL_THEN_VAULT") }
            repo.activateQueue(id(i + 10), entries, "LIBRARY", null, null, "GENERAL", i.toLong(),
                startEntryId = entries[1].queueEntryId, startPositionMs = 321)
        }
        assertEquals(0, dao.deleteObsoleteQueue(uuid(21))) // A worker for an earlier selection lost the race.
        repeat(10) { assertEquals(1, dao.deleteObsoleteQueue(uuid(22))) }
        assertEquals(0, dao.deleteObsoleteQueue(uuid(22)))
        for (i in 1..10) {
            assertNull(dao.snapshot(uuid(i + 10)))
            assertTrue(dao.entries(uuid(i + 10), 3).isEmpty())
        }
        database.close()
        database = AutPlayDatabase.open(context, databaseName)
        val restored = requireNotNull(PlaybackPersistenceRepository(database).restoreActive())
        assertEquals(uuid(22), restored.snapshot.queueSnapshotId)
        assertEquals(321L, restored.snapshot.currentPositionMs)
        assertEquals(1, restored.media.currentIndex)
        assertEquals((1201..1203).map(::uuid), restored.entries.map { it.queueEntryId })
        assertEquals(3, database.queueDao().entries(uuid(21), 3).size)
        assertNotNull(database.libraryDao().trackRef(uuid(1)))
        assertEquals(download, database.localAudioDao().downloadIntent(uuid(3)))
    }

    @Test fun cleanupRespectsRoomReturnsQuestionsOtherProfilesAndUnknownQueueTypes() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val dao = database.queueDao()
        val profile = uuid(91)
        database.libraryDao().upsertTrackRef(track(id(1), uuid(2), profile))
        suspend fun activate(n: Int, type: String = "USER", owner: String = profile, back: String? = null) {
            repo.activateQueue(id(n), listOf(NewPlaybackQueueEntry(id(n + 100), id(1), "LIBRARY", "LOCAL_THEN_VAULT")),
                type, null, owner, "GENERAL", n.toLong(), roomReturnSnapshotId = back)
        }
        activate(10)
        activate(11, "GUEST_WAVE", back = uuid(10))
        activate(12)
        database.libraryDao().setWaveQuestion(WaveQuestionEntity(
            profile, uuid(12), 1, 0, 0, uuid(112), uuid(1), null, "GENERAL", 8,
        ))
        activate(13, owner = uuid(92))
        activate(14, "FUTURE")
        activate(15, "SEARCH")
        activate(16, "PLAYLIST")
        activate(17)
        assertEquals(1, dao.deleteObsoleteQueue(uuid(17)))
        assertEquals(0, dao.deleteObsoleteQueue(uuid(17)))
        assertNull(dao.entry(uuid(115)))
        for (n in listOf(10, 11, 12, 13, 14, 16, 17)) assertNotNull(dao.entry(uuid(n + 100)))
        database.libraryDao().clearWaveQuestion(profile)
        assertEquals(1, dao.deleteObsoleteQueue(uuid(17)))
        assertNull(dao.entry(uuid(112)))
    }

    @Test fun unfinishedSessionOutlivesSeveralReplacementsUntilRecovered() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val dao = database.queueDao()
        val owner = PlaybackSessionOwnerBinding(uuid(55), uuid(56), uuid(57))
        database.libraryDao().upsertTrackRef(track(id(1), uuid(2), owner.serverProfileId))
        suspend fun activate(n: Int) = repo.activateQueue(
            id(n), listOf(NewPlaybackQueueEntry(id(n + 100), id(1), "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, owner.serverProfileId, "GENERAL", n.toLong(),
        )
        activate(10)
        val session = repo.startSession(id(110), 10, 11, owner)
        repo.checkpoint(session, 90, 80, "OFF", "OFF", null, 12)
        activate(13)
        activate(14)
        assertEquals(0, dao.deleteObsoleteQueue(uuid(14)))
        assertEquals(session.listeningEventId.value, dao.snapshot(uuid(10))?.activeListeningEventId)
        assertEquals(1, repo.recoverStaleInactiveSessions(15).size)
        activate(16)
        repeat(2) { assertEquals(1, dao.deleteObsoleteQueue(uuid(16))) }
        assertNull(dao.entry(uuid(110)))
        assertEquals(80L, database.historyDao().event(session.listeningEventId.value)?.playedMs)
        assertEquals(1, database.journalDao().eventCount())
        assertTrue(repo.recoverStaleInactiveSessions(17).isEmpty())
    }

    @Test fun myWaveReplacementRejectsChangedAuthorityWithoutWritingAndAcceptsOrdinaryQueues() = runBlocking {
        val repository = PlaybackPersistenceRepository(database)
        database.libraryDao().upsertTrackRef(track(id(401), uuid(402)))
        fun entries(seed: Int) = listOf(NewPlaybackQueueEntry(id(seed), id(401), "HOME", "LOCAL_THEN_VAULT"))
        repository.activateQueue(id(403), entries(404), "USER", "MY_WAVE_RANDOM", null, "GENERAL", 1,
            ordinaryReplacementGuard = OrdinaryQueueReplacementGuard(null, null, null))
        val original = requireNotNull(database.queueDao().activeSnapshotOnce())
        val expected = OrdinaryQueueReplacementGuard(original.queueSnapshotId, "USER", null)
        // A room, future mode, profile change or replacement can win after the UI's earlier read.
        val competitors = listOf(
            original.copy(queueType = "WAVE"), original.copy(queueType = "GUEST_WAVE"),
            original.copy(queueType = "FUTURE"), original.copy(serverProfileId = uuid(405)),
            original.copy(queueType = "PLAYLIST"),
        )
        for (competitor in competitors) {
            database.queueDao().upsertSnapshot(competitor)
            val failure = runCatching {
                repository.activateQueue(id(406), entries(407), "USER", "MY_WAVE_RANDOM", null, "GENERAL", 2,
                    ordinaryReplacementGuard = expected)
            }.exceptionOrNull()
            assertEquals("ORDINARY_QUEUE_AUTHORITY_CHANGED", failure?.message)
            assertEquals(competitor, database.queueDao().activeSnapshotOnce())
            assertNull(database.queueDao().snapshot(id(406).value))
            assertNull(database.queueDao().entry(id(407).value))
        }
        database.queueDao().upsertSnapshot(original)
        repository.activateQueue(id(408), entries(409), "USER", "MY_WAVE_RANDOM", null, "GENERAL", 3,
            ordinaryReplacementGuard = expected)
        val replacement = requireNotNull(repository.restoreActive())
        assertEquals(id(408).value, replacement.snapshot.queueSnapshotId)
        assertEquals("MY_WAVE_RANDOM", replacement.snapshot.sourceContextId)
        assertNull(replacement.entries.single().recommendationAttributionJson)
        val staleFailure = runCatching {
            repository.activateQueue(id(410), entries(411), "USER", "MY_WAVE_RANDOM", null, "GENERAL", 4,
                ordinaryReplacementGuard = expected)
        }.exceptionOrNull()
        assertEquals("ORDINARY_QUEUE_AUTHORITY_CHANGED", staleFailure?.message)
        assertEquals(replacement.snapshot, database.queueDao().activeSnapshotOnce())
        assertNull(database.queueDao().snapshot(id(410).value))
    }

    @Test fun onlineTransferRestoresSelectedEntryAndNeverOverwritesANewerQueue() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val profile = uuid(450)
        val owner = ClientEventBinding(UserId(uuid(451)), DeviceId(uuid(452)), ServerProfileId(profile))
        val state = OnlinePlaybackCheckpoint(
            items = (1..2).map { i ->
                database.libraryDao().upsertTrackRef(track(id(i), uuid(i + 10), profile).copy(serverUserTrackRefId = uuid(i + 20)))
                PortablePlaybackEntry(uuid(i + 30), uuid(i + 20), uuid(i + 10), "Song $i", "Artist")
            },
            currentEntryId = uuid(32), positionMs = 480L, repeatMode = "ALL", waveMode = "GENERAL", genre = "calm",
        )
        // The receiving phone may be idle or already have an ordinary queue.
        repeat(2) {
            val before = database.queueDao().activeSnapshotOnce()?.queueSnapshotId
            val received = requireNotNull(repo.activateOnlineCheckpoint(state, owner) { it == id(2) })
            val queue = requireNotNull(repo.restoreActive())
            assertTrue(before != received.value)
            assertEquals(received.value, queue.snapshot.queueSnapshotId)
            assertEquals(profile, queue.snapshot.serverProfileId)
            assertEquals(listOf(uuid(1), uuid(2)), queue.entries.map { it.localUserTrackRefId })
            assertEquals(queue.entries.last().queueEntryId, queue.snapshot.currentEntryId)
            assertEquals(480L, queue.snapshot.currentPositionMs)
            assertEquals("ALL", queue.snapshot.repeatMode)
            assertEquals("calm", PersonalWaveSession.restore(queue.snapshot.sourceContextId, owner)?.genre)
        }
        val unfamiliar = state.copy(waveMode = null, genre = null, unfamiliarOnly = true)
        requireNotNull(repo.activateOnlineCheckpoint(unfamiliar, owner) { it == id(2) })
        val transferred = requireNotNull(repo.restoreActive())
        assertTrue(transferred.entries.all { it.sourceOrigin == "WAVE" })
        assertTrue(requireNotNull(PersonalWaveSession.restore(transferred.snapshot.sourceContextId, owner)).unfamiliarOnly)
        val stale = repo.activateOnlineCheckpoint(state, owner) {
            repo.activateQueue(id(453), listOf(NewPlaybackQueueEntry(id(454), id(1), "LIBRARY", "LOCAL_THEN_VAULT")),
                "LIBRARY", null, profile, "GENERAL", 10)
            true
        }
        assertNull(stale)
        assertEquals(uuid(453), database.queueDao().activeSnapshotOnce()?.queueSnapshotId)
    }

    @Test fun connectionLostLeavingAWaveKeepsItsPositionUntilASuccessfulRetry() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val profile = uuid(470)
        val binding = ClientEventBinding(UserId(uuid(471)), DeviceId(uuid(472)), ServerProfileId(profile))
        val cursor = SyncBindingInitializer(database).ensure(binding)
        val owner = binding.copy(journalEpoch = LocalId(cursor.journalEpoch))
        val named = PersonalWaveSession.start("GENERAL", genre = "sleep")
        for (i in 1..2) database.libraryDao().upsertTrackRef(track(id(i), uuid(i + 10), profile).copy(
            serverUserTrackRefId = uuid(i + 20), rawTitle = "Song $i",
        ))
        repo.activateQueue(named.id, listOf(NewPlaybackQueueEntry(id(475), id(1), "WAVE", "LOCAL_THEN_VAULT")),
            "USER", named.queueContext(owner), profile, "GENERAL", 1, startPositionMs = 875)
        val before = requireNotNull(repo.restoreActive())
        val replacement = requireNotNull(CoreProductRepository(database).ordinaryPlaybackReplacementGuard(profile))
        val waves = PersonalWaveQueue(database)
        // The player can still have buffered audio, but neither item has a readable local copy.
        assertNull(waves.start(binding, replacement, true, { true }) { _, _ -> throw java.io.IOException() })
        val retained = requireNotNull(repo.restoreActive())
        assertEquals(before.snapshot, retained.snapshot)
        assertEquals(before.entries, retained.entries)
        val retried = requireNotNull(waves.start(binding, replacement, true, { true }) { _, _ ->
            ServerRecommendationResult(uuid(476), "served",
                listOf(ServerRecommendationItem(uuid(12), 1, 1.0, "BASELINE", "recommendations")))
        })
        val active = requireNotNull(repo.restoreActive())
        assertEquals(retried.value, active.snapshot.queueSnapshotId)
        assertEquals(uuid(2), active.entries.single().localUserTrackRefId)
        assertNull(requireNotNull(repo.prepareWaveContinuation(active, binding)).session.genre)
    }

    @Test fun unsentPersonalWaveRestoresThePreviousSourceAndPositionUnlessSuperseded() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val library = CoreProductRepository(database)
        val profile = uuid(481)
        database.libraryDao().upsertTrackRef(track(id(1), uuid(11), profile))
        suspend fun activate(type: String, source: String?) {
            repo.activateQueue(LocalId.random(), listOf(NewPlaybackQueueEntry(
                LocalId.random(), id(1), "LIBRARY", "LOCAL_THEN_VAULT",
            )), type, source, profile, "GENERAL", 1, startPositionMs = 321)
        }
        for ((type, source) in listOf(
            "USER" to PersonalWaveSession.start("GENERAL", genre = "rock").queueContext(null),
            "LIBRARY" to ArtistPlayback("artist", "Artist", true).source(),
        )) {
            activate(type, source)
            val prior = requireNotNull(repo.restoreActive())
            val guard = requireNotNull(library.ordinaryPlaybackReplacementGuard(profile))
            val wave = PersonalWaveSession.start("GENERAL")
            repo.activateQueue(wave.id, listOf(NewPlaybackQueueEntry(
                LocalId.random(), id(1), "WAVE", "LOCAL_THEN_VAULT",
            )), "USER", wave.queueContext(null), profile, "GENERAL", 2, ordinaryReplacementGuard = guard)
            database.queueDao().deleteObsoleteQueue(wave.id.value)
            repo.restoreAfterUnsentWave(wave.id, guard) { false }
            assertEquals(wave.id.value, database.queueDao().activeSnapshotOnce()?.queueSnapshotId)
            repo.restoreAfterUnsentWave(wave.id, guard) { true }
            val restored = requireNotNull(repo.restoreActive())
            assertEquals(prior.snapshot.queueSnapshotId, restored.snapshot.queueSnapshotId)
            assertEquals(source, restored.snapshot.sourceContextId)
            assertEquals(321L, restored.snapshot.currentPositionMs)
            assertEquals(prior.entries, restored.entries)
            activate("SEARCH", null)
            val newer = database.queueDao().activeSnapshotOnce()
            repo.restoreAfterUnsentWave(wave.id, guard) { true }
            assertEquals(newer, database.queueDao().activeSnapshotOnce())
        }
    }

    @Test fun returningFromNamedWaveIgnoresLateRefillAndRespectsANewerSelection() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val library = CoreProductRepository(database)
        val profile = uuid(460)
        val binding = ClientEventBinding(UserId(uuid(461)), DeviceId(uuid(462)), ServerProfileId(profile))
        val cursor = SyncBindingInitializer(database).ensure(binding)
        val owner = binding.copy(journalEpoch = LocalId(cursor.journalEpoch))
        for (i in 1..5) {
            database.libraryDao().upsertTrackRef(track(id(i), uuid(i + 10), profile).copy(
                serverUserTrackRefId = uuid(i + 20), rawTitle = "Song $i",
            ))
        }
        fun response(request: Int, vararg songs: Int) = ServerRecommendationResult(uuid(request), "served",
            songs.mapIndexed { index, song ->
                ServerRecommendationItem(uuid(song + 10), index + 1, 1.0, "LIKED_TRACK", "recommendations")
            })
        val selection = AtomicLong()
        val waves = PersonalWaveQueue(database)
        for (theme in listOf("calm", "rock")) {
            val named = PersonalWaveSession.start("GENERAL", genre = theme)
            val initial = (1..2).map { NewPlaybackQueueEntry(LocalId.random(), id(it), "WAVE", "LOCAL_THEN_VAULT") }
            repo.activateQueue(named.id, initial, "USER", named.queueContext(owner), profile, "GENERAL", 1)
            val original = requireNotNull(repo.restoreActive())
            assertEquals(theme, requireNotNull(repo.prepareWaveContinuation(original, binding)).session.genre)
            val guard = requireNotNull(library.ordinaryPlaybackReplacementGuard(profile))
            val interrupted = beginWaveSelection(selection) { true }
            val failure = runCatching {
                waves.start(binding, guard, true, interrupted) { _, _ ->
                    selection.incrementAndGet() // A track was selected while the general wave was loading.
                    response(463, 3, 4)
                }
            }.exceptionOrNull()
            assertEquals("WAVE_OWNER_CHANGED", failure?.message)
            assertEquals(named.id.value, database.queueDao().activeSnapshotOnce()?.queueSnapshotId)
            // Invalidate only at the final check, after Room has written the replacement rows.
            var checks = 0
            val lateSelection = runCatching {
                waves.start(binding, guard, true, { ++checks < 3 }) { _, _ -> response(467, 3, 4) }
            }.exceptionOrNull()
            assertEquals("WAVE_OWNER_CHANGED", lateSelection?.message)
            assertEquals(original.snapshot, requireNotNull(repo.restoreActive()).snapshot)
            val general = requireNotNull(waves.start(binding, guard, true, beginWaveSelection(selection) { true }) { _, _ ->
                response(464, 3, 4)
            })
            val oldTail = original.entries.last().queueEntryId
            assertTrue(repo.extendWave(named.id.value, oldTail, 2, binding, true, response(465, 5)).isEmpty())
            val active = requireNotNull(repo.restoreActive())
            assertEquals(general.value, active.snapshot.queueSnapshotId)
            assertNull(requireNotNull(repo.prepareWaveContinuation(active, binding)).session.genre)
            assertEquals(listOf(uuid(3), uuid(4)), active.entries.map { it.localUserTrackRefId })
            val added = repo.extendWave(general.value, active.entries.last().queueEntryId, 2, binding, true, response(466, 5))
            assertEquals(uuid(5), added.single().localUserTrackRefId)
            assertEquals(active.entries.first().queueEntryId, requireNotNull(repo.restoreActive()).snapshot.currentEntryId)
        }
    }

    @Test fun libraryContinuationPersistsTappedEntryAndItsSuccessor() = runBlocking {
        val repository = PlaybackPersistenceRepository(database)
        val trackIds = listOf(id(201), id(202), id(203))
        trackIds.forEach { database.libraryDao().upsertTrackRef(track(it, uuid(204)).copy(serverUserTrackRefId = it.value)) }
        val library = trackIds.map {
            app.autplay.application.library.CoreLibraryEntrySummary(it.value, it.value, null, null, 0, "AVAILABLE", false, false)
        }
        val entries = app.autplay.continuationTrackIds(trackIds[1].value, "LIBRARY", library).map {
            NewPlaybackQueueEntry(LocalId.random(), LocalId(it), "LIBRARY", "LOCAL_THEN_VAULT")
        }
        repository.activateQueue(id(205), entries, "LIBRARY", null, null, "GENERAL", 1,
            startEntryId = entries[1].queueEntryId)
        val restored = requireNotNull(repository.restoreActive())
        assertEquals(1, restored.media.currentIndex)
        assertEquals(trackIds[2].value, restored.entries[restored.media.currentIndex + 1].localUserTrackRefId)
        assertEquals(entries[1].queueEntryId.value, restored.snapshot.currentEntryId)
    }

    @Test fun presentationQueueSourcesBecomeOrganicBeforeJournalCreation() = runBlocking {
        val repository = PlaybackPersistenceRepository(database)
        val profile = uuid(108)
        val owner = PlaybackSessionOwnerBinding(uuid(109), uuid(110), profile)
        database.libraryDao().upsertTrackRef(track(id(101), uuid(102), profile))
        for ((index, source) in listOf("HOME", "LIBRARY").withIndex()) {
            val entry = id(120 + index)
            repository.activateQueue(id(130 + index),
                listOf(NewPlaybackQueueEntry(entry, id(101), source, "LOCAL_THEN_VAULT")),
                "USER", null, profile, "GENERAL", 100 + index.toLong())
            val session = repository.startSession(entry, 0, 110 + index.toLong(), owner)
            repository.finalizeSession(session, 500, 1_000, 500, 120 + index.toLong())
            assertEquals("ORGANIC", database.historyDao().event(session.listeningEventId.value)?.eventOrigin)
            assertEquals(true, database.journalDao().event(session.listeningEventId.value)?.payloadJson?.contains("\"event_origin\":\"ORGANIC\""))
            assertEquals(source, database.queueDao().entry(entry.value)?.sourceOrigin)
        }
    }

    @Test fun delayedSessionStartCannotMutateAReplacementQueue() = runBlocking {
        val repository = PlaybackPersistenceRepository(database)
        database.libraryDao().upsertTrackRef(track(id(90), uuid(91)))
        repository.activateQueue(id(92), listOf(NewPlaybackQueueEntry(id(93), id(90), "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, null, "GENERAL", 1)
        repository.activateQueue(id(94), listOf(NewPlaybackQueueEntry(id(95), id(90), "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, null, "GENERAL", 2)
        val replacement = database.queueDao().activeSnapshotOnce()
        assertNull(repository.startSessionIfActive(id(92), id(93), 700, 3, null))
        assertEquals(replacement, database.queueDao().activeSnapshotOnce())
        assertNull(repository.startSessionIfActive(id(94), id(93), 700, 4, null))
        assertEquals(replacement, database.queueDao().activeSnapshotOnce())
        val current = repository.startSessionIfActive(id(94), id(95), 0, 5, null)
        assertNotNull(current)
        assertEquals(current!!.listeningEventId.value, database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
    }

    @Test fun ordinaryQueueWaitsForItsOwnerIfAProfileChangesBeforeTrackStart() = runBlocking {
        val repository = PlaybackPersistenceRepository(database)
        val owner = PlaybackSessionOwnerBinding(uuid(710), uuid(711), uuid(712))
        val snapshot = id(713)
        val entry = id(714)
        val ref = id(715)
        database.libraryDao().upsertTrackRef(track(ref, uuid(716), owner.serverProfileId))
        repository.activateQueue(snapshot, listOf(NewPlaybackQueueEntry(entry, ref, "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, owner.serverProfileId, "GENERAL", 1)
        val previous = database.queueDao().activeSnapshotOnce()
        assertNull(repository.startSessionIfActive(snapshot, entry, 100, 2, null))
        val other = PlaybackSessionOwnerBinding(uuid(717), uuid(718), uuid(719))
        assertNull(repository.startSessionIfActive(snapshot, entry, 200, 3, other))
        assertEquals(previous, database.queueDao().activeSnapshotOnce())
        val active = requireNotNull(repository.startSessionIfActive(snapshot, entry, 300, 4, owner))
        assertEquals(owner, active.ownerBinding)
        assertEquals(active.listeningEventId.value, database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
    }

    @Test fun ordinaryListenRequiresTrackOwnershipAtStartAndAtFinalization() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val owner = PlaybackSessionOwnerBinding(uuid(710), uuid(711), uuid(712))
        val ref = track(id(713), uuid(714))
        val snapshot = id(715)
        val entry = id(716)
        database.libraryDao().upsertTrackRef(ref)
        repo.activateQueue(snapshot, listOf(NewPlaybackQueueEntry(entry, id(713), "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, owner.serverProfileId, "GENERAL", 1)
        val previous = database.queueDao().activeSnapshotOnce()
        assertNull(repo.startSessionIfActive(snapshot, entry, 100, 2, owner))
        assertEquals(previous, database.queueDao().activeSnapshotOnce())

        database.libraryDao().upsertTrackRef(ref.copy(serverProfileId = owner.serverProfileId))
        val live = requireNotNull(repo.startSessionIfActive(snapshot, entry, 100, 3, owner))
        database.libraryDao().upsertTrackRef(ref.copy(serverProfileId = uuid(717)))
        assertNull(repo.finalizeSession(live, 200, 1_000, 100, 103))
        val saved = requireNotNull(database.queueDao().activeSnapshotOnce())
        assertNull(saved.activeListeningEventId)
        assertEquals(entry.value, saved.currentEntryId)
        assertEquals(200L, saved.currentPositionMs)
        assertEquals(uuid(717), database.libraryDao().trackRef(uuid(713))?.serverProfileId)
        assertNull(database.historyDao().event(live.listeningEventId.value))
        assertNull(database.journalDao().outbox(live.listeningEventId.value))
        assertEquals(0, database.journalDao().eventCount())
    }

    @Test fun staleOwnerAfterReopenDoesNotBlockAnotherLocalListen() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val ref = track(id(710), uuid(711))
        database.libraryDao().upsertTrackRef(ref)
        database.libraryDao().upsertTrackRef(track(id(712), uuid(713)).copy(serverUserTrackRefId = null))
        suspend fun activate(n: Int, trackId: Int, at: Long) = repo.activateQueue(
            id(n), listOf(NewPlaybackQueueEntry(id(n + 100), id(trackId), "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, null, "GENERAL", at,
        )
        activate(10, 710, 1)
        val stale = repo.startSession(id(110), 0, 2, null)
        repo.checkpoint(stale, 100, 100, "OFF", "OFF", null, 102)
        database.libraryDao().upsertTrackRef(ref.copy(serverProfileId = uuid(714)))
        activate(11, 712, 103)
        val local = repo.startSession(id(111), 0, 104, null)
        repo.checkpoint(local, 200, 200, "OFF", "OFF", null, 304)
        activate(12, 712, 305)

        database.close()
        database = AutPlayDatabase.open(context, databaseName)
        val recovered = PlaybackPersistenceRepository(database)
        assertEquals(uuid(12), recovered.restoreActive(306)?.snapshot?.queueSnapshotId)
        val old = requireNotNull(database.queueDao().snapshot(uuid(10)))
        assertNull(old.activeListeningEventId)
        assertEquals(100L, old.currentPositionMs)
        assertNull(database.historyDao().event(stale.listeningEventId.value))
        assertNull(database.journalDao().outbox(stale.listeningEventId.value))
        val event = requireNotNull(database.historyDao().event(local.listeningEventId.value))
        assertEquals("legacy-unscoped", event.serverProfileId)
        assertEquals(200L, event.playedMs)
        assertNotNull(database.journalDao().outbox(local.listeningEventId.value))
        assertEquals(0, database.journalDao().eventCount())
        assertTrue(recovered.recoverStaleInactiveSessions(307).isEmpty())
    }

    @Test fun validLocalListenRetainsCheckpointAfterStorageFailure() = runBlocking {
        val failure = LocalSliceException(LocalSliceErrorCode.NOT_FOUND)
        val history = LibraryVerticalSliceRepository(database, SliceFailureInjector { throw failure })
        val repo = PlaybackPersistenceRepository(database, history)
        database.libraryDao().upsertTrackRef(track(id(710), uuid(711)))
        repo.activateQueue(id(712), listOf(NewPlaybackQueueEntry(id(713), id(710), "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, null, "GENERAL", 1)
        val current = repo.startSession(id(713), 0, 2, null)
        val error = runCatching { repo.finalizeSession(current, 100, 1_000, 100, 102) }.exceptionOrNull()
        assertEquals(LocalSliceErrorCode.NOT_FOUND, (error as? LocalSliceException)?.code)
        assertNull(database.historyDao().event(current.listeningEventId.value))
        val working = PlaybackPersistenceRepository(database)
        assertEquals(current, working.recoverSession())
        working.finalizeSession(current, 100, 1_000, 100, 103)
        assertNotNull(database.journalDao().outbox(current.listeningEventId.value))
    }

    @Test fun favoritesSelectionMarksOneListenAcrossRestoration() = runBlocking {
        val profile = uuid(610)
        val owner = PlaybackSessionOwnerBinding(uuid(611), uuid(612), profile)
        val entries = (1..3).map {
            val ref = id(620 + it)
            database.libraryDao().upsertTrackRef(track(ref, uuid(630 + it), profile).copy(serverUserTrackRefId = ref.value))
            NewPlaybackQueueEntry(id(640 + it), ref, "LIBRARY", "LOCAL_THEN_VAULT")
        }
        val selected = entries[1].queueEntryId
        val repository = PlaybackPersistenceRepository(database)
        repository.activateQueue(id(650), entries, "LIBRARY", null, profile, "GENERAL", 10,
            startEntryId = selected, startsFromFavorites = true)
        val first = repository.startSession(selected, 0, 20, owner)
        database.close()
        database = AutPlayDatabase.open(context, databaseName)
        val restored = PlaybackPersistenceRepository(database)
        val checkpoint = requireNotNull(restored.recoverSession())
        assertEquals(first.listeningEventId, checkpoint.listeningEventId)
        restored.finalizeSession(checkpoint, 500, 1_000, 500, 30)
        val payload = requireNotNull(database.journalDao().event(first.listeningEventId.value)).payloadJson
        assertTrue(payload.contains("\"playback_source\":\"FAVORITES_MANUAL\""))
        for (entry in listOf(entries[2].queueEntryId, selected)) {
            val automatic = restored.startSession(entry, 0, 40, owner)
            restored.finalizeSession(automatic, 500, 1_000, 500, 50)
            val nextPayload = requireNotNull(database.journalDao().event(automatic.listeningEventId.value)).payloadJson
            assertTrue("playback_source" !in nextPayload)
        }
    }

    @Test fun bypassedFavoriteNeverMarksTheAutomaticSuccessorOrLaterPlayback() = runBlocking {
        val profile = uuid(660)
        val owner = PlaybackSessionOwnerBinding(uuid(661), uuid(662), profile)
        val repository = PlaybackPersistenceRepository(database)
        val ref = id(663)
        database.libraryDao().upsertTrackRef(track(ref, uuid(664), profile))
        val selected = id(665)
        val successor = id(666)
        val entries = listOf(selected, successor).map { NewPlaybackQueueEntry(it, ref, "LIBRARY", "LOCAL_THEN_VAULT") }
        repository.activateQueue(id(667), entries, "LIBRARY", null, profile, "GENERAL", 10,
            startEntryId = selected, startsFromFavorites = true)
        for (entry in listOf(successor, selected)) {
            val session = repository.startSession(entry, 0, 20, owner)
            repository.finalizeSession(session, 500, 1_000, 500, 30)
            assertTrue("playback_source" !in requireNotNull(database.journalDao().event(session.listeningEventId.value)).payloadJson)
        }
    }

    @Test fun shutdownCheckpointCannotResurrectFinalizedOrReplaceNewSession() = runBlocking {
        val repository = PlaybackPersistenceRepository(database)
        database.libraryDao().upsertTrackRef(track(id(80), uuid(81)))
        repository.activateQueue(id(82), listOf(NewPlaybackQueueEntry(id(83), id(80), "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, null, "GENERAL", 1)
        val old = repository.startSession(id(83), 0, 2, ownerBinding = null)
        repository.finalizeSession(old, 500, 1_000, 500, 3)
        // Reproduce a crash between the immutable history commit and clearing its active marker.
        repository.checkpoint(old, 500, 500, "OFF", "OFF", null, 3)
        assertEquals(false, repository.checkpointExistingSession(old, 700, 700, "OFF", "OFF", null, 4))
        assertNull(database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
        assertEquals(500L, database.historyDao().event(old.listeningEventId.value)?.playedMs)
        val next = repository.startSession(id(83), 0, 5, ownerBinding = null)
        assertEquals(false, repository.checkpointExistingSession(old, 900, 900, "OFF", "OFF", null, 6))
        assertEquals(next.listeningEventId.value, database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
    }

    @Test
    fun repeatedTrackQueueAndAttributionSessionRestoreFinalizeExactlyOnce() = runBlocking {
        val trackId = id(1)
        val recordingId = uuid(2)
        database.libraryDao().upsertTrackRef(track(trackId, recordingId, uuid(8)))
        val snapshotId = id(3)
        val firstEntry = id(4)
        val secondEntry = id(5)
        val attribution = """{
            "recommendation_request_id":"${uuid(6)}",
            "recording_id":"$recordingId",
            "source_rank":2,
            "source":"home",
            "surface":"for_you",
            "impression_event_local_id":"${uuid(7)}",
            "impression_event_server_id":null,
            "section_key":"fresh_mix"
        }""".trimIndent()
        val repository = PlaybackPersistenceRepository(database)
        repository.activateQueue(
            snapshotId,
            listOf(
                NewPlaybackQueueEntry(firstEntry, trackId, "RECOMMENDED", "LOCAL_THEN_VAULT", attribution),
                NewPlaybackQueueEntry(secondEntry, trackId, "RECOMMENDED", "LOCAL_THEN_VAULT", attribution),
            ),
            "USER",
            null,
            uuid(8),
            "GENERAL",
            100,
        )
        val binding = ClientEventBinding(UserId(uuid(9)), DeviceId(uuid(10)), ServerProfileId(uuid(8)))
        val owner = PlaybackSessionOwnerBinding(
            binding.userId.value,
            binding.deviceId.value,
            binding.serverProfileId.value,
        )
        val started = repository.startSession(secondEntry, 20, 110, owner)
        val checkpointed = repository.checkpoint(started, 800, 90, "OFF", "OFF", null, 120)
        val eventId = checkpointed.listeningEventId

        database.close()
        database = AutPlayDatabase.open(context, databaseName)
        val restoredRepository = PlaybackPersistenceRepository(database)
        val restoredQueue = requireNotNull(restoredRepository.restoreActive())
        assertEquals(listOf(firstEntry.value, secondEntry.value), restoredQueue.media.items.map { it.mediaId })
        assertEquals(1, restoredQueue.media.currentIndex)
        val rawAttribution = requireNotNull(restoredQueue.entries[1].recommendationAttributionJson)
        assertEquals(true, rawAttribution.contains("\"section_key\":\"fresh_mix\""))
        val restoredSession = requireNotNull(restoredRepository.recoverSession())
        assertEquals(eventId, restoredSession.listeningEventId)
        assertEquals(id(7), restoredSession.attribution?.localImpressionId)
        assertEquals(owner, restoredSession.ownerBinding)

        restoredRepository.finalizeSession(restoredSession, 850, 1_000, 10, 130)
        val firstEvent = requireNotNull(database.journalDao().event(eventId.value))
        restoredRepository.finalizeSession(restoredSession, 850, 1_000, 10, 131)
        val retried = requireNotNull(database.journalDao().event(eventId.value))

        assertEquals(1, database.journalDao().eventCount())
        assertEquals(100L, database.historyDao().event(eventId.value)?.playedMs)
        assertArrayEquals(firstEvent.requestHash, retried.requestHash)
        assertNull(database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
        assertNotNull(database.historyDao().event(eventId.value)?.recommendationAttributionJson)
        Unit
    }

    @Test
    fun queueCanStartFromSelectedDuplicateOccurrenceWithoutChangingOrder() = runBlocking {
        val trackId = id(71)
        database.libraryDao().upsertTrackRef(track(trackId, uuid(72)))
        val firstEntry = id(73)
        val selectedDuplicate = id(74)
        val repository = PlaybackPersistenceRepository(database)

        repository.activateQueue(
            snapshotId = id(75),
            entries = listOf(
                NewPlaybackQueueEntry(firstEntry, trackId, "PLAYLIST", "LOCAL_THEN_VAULT"),
                NewPlaybackQueueEntry(selectedDuplicate, trackId, "PLAYLIST", "LOCAL_THEN_VAULT"),
            ),
            queueType = "PLAYLIST",
            sourceContextId = id(76).value,
            serverProfileId = null,
            listeningContext = "GENERAL",
            nowMs = 100,
            startEntryId = selectedDuplicate,
        )

        val restored = requireNotNull(repository.restoreActive())
        assertEquals(listOf(firstEntry.value, selectedDuplicate.value), restored.entries.map { it.queueEntryId })
        assertEquals(1, restored.media.currentIndex)
        Unit
    }

    @Test
    fun lateIdleSelectionCannotCrossQueuesOrEraseANewerListen() = runBlocking {
        val trackId = id(81)
        database.libraryDao().upsertTrackRef(track(trackId, uuid(82)))
        val repository = PlaybackPersistenceRepository(database)
        suspend fun activate(snapshot: LocalId, entry: LocalId) = repository.activateQueue(
            snapshot, listOf(NewPlaybackQueueEntry(entry, trackId, "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, null, "GENERAL", 100,
        )
        val oldQueue = id(83)
        val oldEntry = id(84)
        val newQueue = id(85)
        val newEntry = id(86)
        activate(oldQueue, oldEntry)
        activate(newQueue, newEntry)
        suspend fun select(queue: LocalId, entry: LocalId) =
            repository.selectIdleEntry(queue, entry, 999, "OFF", "ALL", null, 110)

        select(newQueue, oldEntry)
        select(oldQueue, oldEntry)
        assertEquals(0L, database.queueDao().snapshot(oldQueue.value)?.currentPositionMs)
        assertEquals(0L, database.queueDao().snapshot(newQueue.value)?.currentPositionMs)
        select(newQueue, newEntry)
        assertEquals(999L, database.queueDao().snapshot(newQueue.value)?.currentPositionMs)
        val session = repository.startSession(newEntry, 120, 115, null)
        select(newQueue, newEntry)
        val saved = requireNotNull(database.queueDao().activeSnapshotOnce())
        assertEquals(newEntry.value, saved.currentEntryId)
        assertEquals(120L, saved.currentPositionMs)
        assertEquals(session.listeningEventId.value, saved.activeListeningEventId)
    }

    @Test
    fun pausedSelectionPersistsExactEntryWithoutInventingListeningSession() = runBlocking {
        val trackId = id(81)
        database.libraryDao().upsertTrackRef(track(trackId, uuid(82)))
        val snapshotId = id(83)
        val firstEntry = id(84)
        val secondEntry = id(85)
        val repository = PlaybackPersistenceRepository(database)
        repository.activateQueue(
            snapshotId,
            listOf(
                NewPlaybackQueueEntry(firstEntry, trackId, "ORGANIC", "LOCAL_THEN_VAULT"),
                NewPlaybackQueueEntry(secondEntry, trackId, "ORGANIC", "LOCAL_THEN_VAULT"),
            ),
            "USER", null, null, "GENERAL", 100,
        )

        repository.selectIdleEntry(snapshotId, secondEntry, 222, "OFF", "ALL", null, 101)

        val snapshot = requireNotNull(database.queueDao().activeSnapshotOnce())
        assertEquals(secondEntry.value, snapshot.currentEntryId)
        assertEquals(222L, snapshot.currentPositionMs)
        assertEquals("ALL", snapshot.repeatMode)
        assertNull(snapshot.activeListeningEventId)
        assertEquals(1, requireNotNull(repository.restoreActive()).media.currentIndex)
        Unit
    }

    @Test
    fun replacedQueueFinalizesAgainstCapturedOwnerAndOriginalSnapshot() = runBlocking {
        val trackId = id(31)
        database.libraryDao().upsertTrackRef(track(trackId, uuid(32), uuid(37)))
        val repository = PlaybackPersistenceRepository(database)
        val firstSnapshot = id(33)
        val firstEntry = id(34)
        val owner = PlaybackSessionOwnerBinding(uuid(35), uuid(36), uuid(37))
        repository.activateQueue(
            firstSnapshot,
            listOf(NewPlaybackQueueEntry(firstEntry, trackId, "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, owner.serverProfileId, "FIRST_CONTEXT", 10,
        )
        val session = repository.startSession(firstEntry, 0, 11, owner)
        repository.activateQueue(
            id(38),
            listOf(NewPlaybackQueueEntry(id(39), trackId, "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, uuid(40), "SECOND_CONTEXT", 12,
        )

        repository.finalizeSession(session, 100, 1_000, 100, 13)

        val journal = requireNotNull(database.journalDao().event(session.listeningEventId.value))
        assertEquals(owner.userId, journal.userId)
        assertEquals(owner.deviceId, journal.deviceId)
        assertEquals(owner.serverProfileId, journal.serverProfileId)
        assertEquals("FIRST_CONTEXT", database.historyDao().event(session.listeningEventId.value)?.context)
        assertNull(database.queueDao().snapshot(firstSnapshot.value)?.activeListeningEventId)
        assertEquals(id(38).value, database.queueDao().activeSnapshotOnce()?.queueSnapshotId)
        Unit
    }

    @Test
    fun startupRecoveryFinalizesInactiveSessionAfterQueueReplacementCrashWindow() = runBlocking {
        val trackId = id(51)
        database.libraryDao().upsertTrackRef(track(trackId, uuid(52), uuid(57)))
        val repository = PlaybackPersistenceRepository(database)
        val oldSnapshot = id(53)
        val oldEntry = id(54)
        val owner = PlaybackSessionOwnerBinding(uuid(55), uuid(56), uuid(57))
        repository.activateQueue(
            oldSnapshot,
            listOf(NewPlaybackQueueEntry(oldEntry, trackId, "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, owner.serverProfileId, "CAPTURED_CONTEXT", 10,
        )
        val session = repository.startSession(oldEntry, 10, 11, owner)
        repository.checkpoint(session, 90, 80, "OFF", "OFF", null, 12)
        repository.activateQueue(
            id(58),
            listOf(NewPlaybackQueueEntry(id(59), trackId, "ORGANIC", "LOCAL_THEN_VAULT")),
            "USER", null, uuid(60), "NEW_CONTEXT", 13,
        )

        database.close()
        database = AutPlayDatabase.open(context, databaseName)
        val recovered = PlaybackPersistenceRepository(database)
        requireNotNull(recovered.restoreActive(14))

        val history = requireNotNull(database.historyDao().event(session.listeningEventId.value))
        val journal = requireNotNull(database.journalDao().event(session.listeningEventId.value))
        assertEquals(80L, history.playedMs)
        assertEquals("CAPTURED_CONTEXT", history.context)
        assertEquals(owner.userId, journal.userId)
        assertEquals(owner.deviceId, journal.deviceId)
        assertEquals(owner.serverProfileId, journal.serverProfileId)
        assertNull(database.queueDao().snapshot(oldSnapshot.value)?.activeListeningEventId)
        assertEquals(1, database.journalDao().eventCount())
        recovered.restoreActive(15)
        assertEquals(1, database.journalDao().eventCount())
        Unit
    }

    @Test
    fun tasteExclusionSurvivesRestartAndSessionFlagAppliesToLaterListen() = runBlocking {
        val trackId = id(91)
        val profileId = uuid(96)
        val owner = PlaybackSessionOwnerBinding(uuid(97), uuid(98), profileId)
        database.libraryDao().upsertTrackRef(track(trackId, uuid(92), profileId))
        val snapshotId = id(93)
        val firstEntry = id(94)
        val secondEntry = id(95)
        var repository = PlaybackPersistenceRepository(database)
        repository.activateQueue(
            snapshotId,
            listOf(
                NewPlaybackQueueEntry(firstEntry, trackId, "ORGANIC", "LOCAL_THEN_VAULT"),
                NewPlaybackQueueEntry(secondEntry, trackId, "ORGANIC", "LOCAL_THEN_VAULT"),
            ),
            "USER", null, profileId, "GENERAL", 100,
        )
        var first = repository.startSession(firstEntry, 0, 110, owner)
        first = repository.setCurrentListenTasteExcluded(first, true, 111)
        val firstEventId = first.listeningEventId.value

        database.close()
        database = AutPlayDatabase.open(context, databaseName)
        repository = PlaybackPersistenceRepository(database)
        val restored = requireNotNull(repository.recoverSession())
        assertEquals(firstEventId, restored.listeningEventId.value)
        assertEquals(true, restored.excludedFromTaste)
        repository.finalizeSession(restored, 100, 1_000, 100, 120)
        assertEquals(true, database.historyDao().event(firstEventId)?.excludedFromTaste)
        assertEquals(true, database.journalDao().event(firstEventId)?.payloadJson?.contains("\"excluded_from_taste\":true"))

        repository.setSessionTasteExcluded(snapshotId, null, true, 121)
        repository.selectIdleEntry(snapshotId, secondEntry, 0, "OFF", "OFF", null, 122)
        val second = repository.startSession(secondEntry, 0, 123, owner)
        assertEquals(false, second.excludedFromTaste)
        repository.finalizeSession(second, 80, 1_000, 80, 124)
        assertEquals(true, database.historyDao().event(second.listeningEventId.value)?.excludedFromTaste)
        Unit
    }

    @Test fun manualSkipBelongsToOneProfileAndActivityAndUsesTheOriginalMetadataRevision() = runBlocking {
        val profile = "legacy-unscoped"
        val ref = id(712)
        val entry = id(713)
        database.libraryDao().upsertTrackRef(track(ref, uuid(711)))
        val metadata = app.autplay.data.local.entity.TrackMetadataEntity(profile, ref.value, 5,
            """{"revision":5,"state":"READY","fields":{"moods":["sleep","calm"]}}""", null, 1)
        database.trackMetadataDao().upsert(metadata)
        val wave = app.autplay.application.recommendation.PersonalWaveSession.start("GENERAL", genre = "sleep")
        val repository = PlaybackPersistenceRepository(database)
        repository.activateQueue(wave.id, listOf(NewPlaybackQueueEntry(entry, ref, "WAVE", "LOCAL_THEN_VAULT")),
            "USER", wave.queueContext(null), null, "GENERAL", 1)
        val checkpoint = repository.startSession(entry, 0, 10, null)
        database.trackMetadataDao().upsert(metadata.copy(revision = 6, updatedAtMs = 20))
        repeat(2) { repository.finalizeSession(checkpoint, 4_000, 180_000, 4_000, 4010, "MANUAL_NEXT") }
        val ignored = repository.setCurrentListenTasteExcluded(repository.startSession(entry, 0, 5000, null), true, 5001)
        repository.finalizeSession(ignored, 1000, 180_000, 1000, 6000, "MANUAL_NEXT")
        database.close()
        database = AutPlayDatabase.open(context, databaseName)
        val history = database.historyDao()
        val event = requireNotNull(history.event(checkpoint.listeningEventId.value))
        assertEquals(5L, event.waveMetadataRevision)
        assertEquals("sleep", event.waveActivityId)
        assertEquals(wave.id.value, event.waveSessionId)
        assertEquals("MANUAL_NEXT", event.waveEndReason)
        assertEquals(checkpoint.listeningEventId.value, history.activityListens(profile, 0, 7000, "sleep").single().eventId)
        assertTrue(history.activityListens(profile, 0, 7000, "calm").isEmpty())
        assertTrue(history.activityListens("other", 0, 7000, "sleep").isEmpty())
    }

    @Test fun waveTailAppendsFreshTracksAndKeepsCurrentEntryAfterRestore() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val wave = app.autplay.application.recommendation.PersonalWaveSession.start("GENERAL")
        val library = database.libraryDao()
        for (i in 1..3) {
            // A new release of the first song can arrive after its queued reference is removed.
            val song = if (i == 3) 1 else i
            library.upsertTrackRef(track(id(i), uuid(i)).copy(serverUserTrackRefId = uuid(i + 10), rawTitle = "Song $song"))
            library.upsertEntry(app.autplay.data.local.entity.LibraryEntryEntity(uuid(20 + i), null, uuid(i),
                1, "LOCAL", "LOCAL", "CLEAN", null, 0, null, 1))
            database.localAudioDao().upsertState(app.autplay.data.local.entity.LocalAudioStateEntity(
                uuid(30 + i), uuid(i), null, null, "content://media/audio/$i", true, null,
                null, null, null, null, null, null, null, null, 1000, "AVAILABLE", "USER_IMPORT",
                null, null, null, 1, 1))
        }
        repo.activateQueue(wave.id, listOf(NewPlaybackQueueEntry(id(100), id(1), "WAVE", "LOCAL_THEN_VAULT")),
            "USER", wave.queueContext(null), null, "GENERAL", 1)
        library.upsertTrackRef(requireNotNull(library.trackRef(uuid(1))).copy(deletedAtMs = 2))
        val added = repo.extendWave(wave.id.value, uuid(100), 1, null, false)
        assertEquals(listOf(uuid(2)), added.map { it.localUserTrackRefId })
        assertEquals(emptyList<Any>(), repo.extendWave(wave.id.value, uuid(100), 1, null, false))
        val restored = requireNotNull(repo.restoreActive())
        assertEquals(uuid(100), restored.snapshot.currentEntryId)
        assertEquals(listOf(uuid(1), uuid(2)), restored.entries.map { it.localUserTrackRefId })
    }

    @Test fun exhaustedOfflineWaveReusesOnlyPlayedEntriesAndRechecksExclusionsAfterRestore() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val wave = PersonalWaveSession.start("GENERAL")
        val dao = database.libraryDao()
        val initial = (1..3).map { i ->
            dao.upsertTrackRef(track(id(i), uuid(i + 10)).copy(serverUserTrackRefId = uuid(i + 20), rawTitle = "Song $i"))
            dao.upsertEntry(app.autplay.data.local.entity.LibraryEntryEntity(uuid(30 + i), null, uuid(i),
                1, "LOCAL", "LOCAL", "CLEAN", null, 0, null, 1))
            database.localAudioDao().upsertState(app.autplay.data.local.entity.LocalAudioStateEntity(
                uuid(40 + i), uuid(i), null, null, "content://media/audio/$i", true, null,
                null, null, null, null, null, null, null, null, 1000, "AVAILABLE", "USER_IMPORT",
                null, null, null, 1, 1))
            NewPlaybackQueueEntry(id(100 + i), id(i), "WAVE", "LOCAL_THEN_VAULT")
        }
        repo.activateQueue(wave.id, initial, "USER", wave.queueContext(null), null, "GENERAL", 1,
            startEntryId = id(102))
        val restored = requireNotNull(repo.restoreActive())
        val tail = restored.entries.last().queueEntryId
        val more = repo.extendWave(wave.id.value, tail, 3, null, false)
        assertEquals(listOf(uuid(1)), more.map { it.localUserTrackRefId })
        assertTrue(more.single().queueEntryId != uuid(101))
        assertEquals(uuid(102), repo.restoreActive()?.snapshot?.currentEntryId)
        assertTrue(repo.extendWave(wave.id.value, more.single().queueEntryId, 4, null, false).isEmpty())
        suspend fun block(i: Int) = dao.upsertPreference(
            UserTrackPreferenceEntity(uuid(i), "DISLIKED", null, false, "CLEAN", 0, 1, "legacy-unscoped"))
        block(2)
        block(3)
        val live = more.single().queueEntryId
        val one = repo.extendWave(wave.id.value, live, 4, null, false, playingEntryId = live)
        assertEquals(listOf(uuid(1)), one.map { it.localUserTrackRefId })
        block(1)
        val last = one.single().queueEntryId
        assertTrue(repo.extendWave(wave.id.value, last, 5, null, false, playingEntryId = last).isEmpty())
    }

    @Test fun onlineOfflineOnlineRefillUsesTheRestoredTailAndKeepsSourceRanks() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val profile = uuid(550)
        val binding = ClientEventBinding(UserId(uuid(551)), DeviceId(uuid(552)), ServerProfileId(profile))
        val cursor = SyncBindingInitializer(database).ensure(binding)
        val owner = binding.copy(journalEpoch = LocalId(cursor.journalEpoch))
        val dao = database.libraryDao()
        for ((i, artist) in listOf("A", "A feat. Guest", "B", "A", "C").withIndex()) {
            dao.upsertTrackRef(track(id(i + 1), uuid(i + 11), profile).copy(
                serverUserTrackRefId = uuid(i + 21), rawTitle = "Song $i", rawArtist = artist, syncState = "CLEAN",
            ))
            if (i == 1 || i == 2) {
                dao.upsertEntry(app.autplay.data.local.entity.LibraryEntryEntity(uuid(30 + i), null, uuid(i + 1),
                    1, "LOCAL", "LOCAL", "CLEAN", null, 0, null, 1, serverProfileId = profile))
                database.localAudioDao().upsertState(app.autplay.data.local.entity.LocalAudioStateEntity(
                    uuid(40 + i), uuid(i + 1), null, null, "content://media/audio/$i", true, null,
                    null, null, null, null, null, null, null, null, 1000, "AVAILABLE", "USER_IMPORT",
                    null, null, null, 1, 1))
            }
        }
        fun response(request: Int, vararg recordings: Int) = ServerRecommendationResult(uuid(request), "served",
            recordings.mapIndexed { i, rec -> ServerRecommendationItem(uuid(rec), i + 1, 1.0, "LIKED_TRACK", "recommendations") })
        val queue = PersonalWaveQueue(database)
        val snapshot = requireNotNull(queue.start(owner, OrdinaryQueueReplacementGuard(null, null, profile), true,
            { true }) { _, _ -> response(101, 11) })
        val first = requireNotNull(repo.restoreActive()).entries.single()
        assertEquals("RECOMMENDED", first.sourceOrigin)
        val offline = repo.extendWave(snapshot.value, first.queueEntryId, 1, owner, false)
        assertEquals(listOf(uuid(3), uuid(2)), offline.map { it.localUserTrackRefId })
        assertTrue(offline.all { it.sourceOrigin == "WAVE" })
        val tail = requireNotNull(repo.restoreActive()).entries.last()
        val online = repo.extendWave(snapshot.value, tail.queueEntryId, 3, owner, true, response(102, 14, 15))
        assertEquals(listOf(uuid(5), uuid(4)), online.map { it.localUserTrackRefId })
        assertTrue(online.all { it.recommendationRequestId == uuid(102) })
        assertTrue(requireNotNull(online.first().recommendationAttributionJson).contains("\"source_rank\":2"))
    }

    @Test fun waveContinuationExcludesTheEntireQueueAndKeepsServerAttribution() = runBlocking {
        val repo = PlaybackPersistenceRepository(database)
        val profile = uuid(550)
        val binding = ClientEventBinding(UserId(uuid(551)), DeviceId(uuid(552)), ServerProfileId(profile))
        val cursor = SyncBindingInitializer(database).ensure(binding)
        val owner = binding.copy(journalEpoch = LocalId(cursor.journalEpoch))
        val wave = PersonalWaveSession.start("GENERAL")
        val library = database.libraryDao()
        for (i in 1..4) {
            val title = if (i == 3) "Song 1" else "Song $i"
            library.upsertTrackRef(track(id(i), uuid(i + 10), profile).copy(
                serverUserTrackRefId = uuid(i + 20), rawTitle = title,
            ))
        }
        val starting = listOf(
            NewPlaybackQueueEntry(id(101), id(1), "WAVE", "LOCAL_THEN_VAULT"),
            NewPlaybackQueueEntry(id(102), id(2), "WAVE", "LOCAL_THEN_VAULT"),
        )
        repo.activateQueue(wave.id, starting, "USER", wave.queueContext(owner), profile, "GENERAL", 1, startEntryId = id(102))
        val queue = requireNotNull(repo.restoreActive())
        val continuation = requireNotNull(repo.prepareWaveContinuation(queue, binding))
        assertEquals(wave, continuation.session)
        assertEquals(listOf(uuid(11), uuid(12)), continuation.excludedRecordingIds)

        val response = ServerRecommendationResult(uuid(103), "served", (1..4).map { i ->
            ServerRecommendationItem(uuid(i + 10), i, 1.0, "LIKED_TRACK", "recommendations")
        })
        val additions = repo.extendWave(wave.id.value, uuid(102), 2, binding, true, response)
        assertEquals(listOf(uuid(4)), additions.map { it.localUserTrackRefId })
        val appended = additions.single()
        assertEquals("RECOMMENDED", appended.sourceOrigin)
        assertEquals(uuid(103), appended.recommendationRequestId)
        assertNotNull(appended.recommendationAttributionJson)
        assertEquals(0, repo.extendWave(wave.id.value, uuid(102), 2, binding, true, response).size)
        val restored = requireNotNull(repo.restoreActive())
        assertEquals(uuid(102), restored.snapshot.currentEntryId)
        assertEquals(listOf(uuid(1), uuid(2), uuid(4)), restored.entries.map { it.localUserTrackRefId })
    }

    @Test fun waveReadsFavoriteEvidenceAndCooldownFromRoom() = runBlocking {
        val day = WAVE_DAY_MS
        val now = 40 * day
        val profile = uuid(580)
        val library = database.libraryDao()
        for (i in 1..5) {
            library.upsertTrackRef(track(id(i), uuid(i + 10), profile).copy(
                serverUserTrackRefId = uuid(i + 20), rawTitle = "Song $i",
            ))
        }
        library.upsertPreference(UserTrackPreferenceEntity(uuid(1), "LIKED", null, false, "CLEAN", 0, now, profile))

        suspend fun listen(event: Int, ref: Int, at: Long, origin: String, excluded: Boolean = false) {
            database.historyDao().insert(ListeningEventEntity(
                uuid(event), uuid(ref), uuid(ref + 10), at, 60_000, 60_000, 1.0, origin, "GENERAL",
                null, "NONE", excluded, "CLEAN", at, serverProfileId = profile,
            ))
        }
        listen(101, 1, now - 2 * day, "ORGANIC")
        listen(102, 1, now - day / 2, "SEARCH")
        listen(103, 2, now - day / 3, "RECOMMENDED")
        listen(104, 2, now - day / 3 + 60_000, "RECOMMENDED")
        listen(105, 3, now - 2 * day, "ORGANIC")
        listen(106, 3, now - day / 2, "SEARCH", excluded = true)
        listen(107, 4, now - day / 3 + 120_000, "PLAYLIST")
        listen(108, 4, now - day / 3 + 121_000, "PLAYLIST")

        val refs = (1..5).map(::uuid)
        assertEquals(setOf(uuid(1), uuid(2)), library.favoriteWaveRefs(profile, now - 30 * day, now, refs, ranked = true).toSet())
        assertEquals(listOf(uuid(1)), library.favoriteWaveRefs(profile, now - 30 * day, now, refs, ranked = false))
        val recent = library.recentlyPlayedWaveRecordings(profile, now - 7 * day, now, "", 200)
            .associate { it.recording.refId to it.lastPlayedAtMs }
        assertEquals(now - 2 * day, recent[uuid(3)])
        assertEquals(now - day / 2, recent[uuid(1)])

        assertEquals(listOf(uuid(1)), library.selectSongRefs(profile, listOf(uuid(1)), now, wave = true, queueSize = 9))
        assertTrue(library.selectSongRefs(profile, listOf(uuid(1)), now, wave = false).isEmpty())
    }

    private fun track(
        id: LocalId,
        recordingId: String,
        serverProfileId: String = "legacy-unscoped",
    ) = UserTrackRefEntity(
        localUserTrackRefId = id.value,
        serverUserTrackRefId = uuid(20),
        localRecordingId = null,
        serverRecordingId = recordingId,
        resolutionStatus = "RESOLVED",
        rawTitle = "P08 track",
        rawArtist = "AutPlay",
        rawAlbum = null,
        rawDurationMs = 1_000,
        resolutionConfidence = 1.0,
        syncState = "CLEAN",
        serverRowVersion = 1,
        lastLocalSequence = 0,
        createdAtMs = 1,
        updatedAtMs = 1,
        deletedAtMs = null,
        serverProfileId = serverProfileId,
    )

    private fun id(seed: Int) = LocalId(uuid(seed))
    private fun uuid(seed: Int): String = UUID(0, seed.toLong()).toString()
}
