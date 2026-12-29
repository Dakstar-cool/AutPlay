package app.autplay.application.recommendation

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncBindingInitializer
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.local.entity.WaveFit
import app.autplay.data.local.entity.WaveQuestionEntity
import app.autplay.data.network.WaveAnswerPage
import app.autplay.data.network.WaveAnswerReply
import app.autplay.data.network.WaveAnswerTransport
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Two independent client databases and a synthetic owner-scoped transport. No network or audio. */
@RunWith(AndroidJUnit4::class)
class WaveAnswerExchangeRoomTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val owner = UUID.randomUUID()
    private val sona = UUID.randomUUID()
    private val target = WaveAnswerTarget(id(), "running")
    private val remote = Server()
    private val a = Phone()
    private val b = Phone()

    private fun id() = UUID.randomUUID().toString()

    private inner class Server : WaveAnswerTransport {
        var head: WaveAnswerState? = null
        var lostReply = false
        var hiddenRows = 0
        var enabled = true
        val epochs = mutableMapOf<WaveAnswerBinding, String>()
        var resetBeforeCommit = false
        var staleEpochs = 0
        val writes = mutableListOf<WaveAnswerMutation>()
        val outcomes = mutableListOf<WaveAnswerStatus>()
        val pages = mutableListOf<Int>()
        private val accepted = mutableMapOf<String, WaveAnswerMutation>()

        override suspend fun supported(binding: WaveAnswerBinding) =
            enabled && binding.ownerId == owner && binding.sonaId == sona

        override suspend fun page(session: WaveAnswerSession, offset: Int): WaveAnswerPage {
            check(session.supported && supported(session.binding))
            pages.add(offset)
            // Filtering can hide every state in one server slice while the cursor advances.
            if (offset < hiddenRows) return WaveAnswerPage(emptyList(), offset + 8)
            check(offset == hiddenRows)
            return WaveAnswerPage(listOfNotNull(head), null)
        }

        var allowRead = false
        var revoked = false

        override suspend fun read(session: WaveAnswerSession, serverRecordingId: String, theme: String): String? {
            check(allowRead) { "Discovery should not enumerate local tracks" }
            check(session.supported && supported(session.binding))
            check(serverRecordingId == target.serverRecordingId && theme == target.theme)
            return if (revoked) null else WaveAnswerWire.encodeState(head)
        }

        override suspend fun write(
            session: WaveAnswerSession, mutation: WaveAnswerMutation, journalEpoch: String,
        ): WaveAnswerReply? {
            check(session.supported && supported(session.binding))
            check(canonicalWaveId(journalEpoch))
            if (resetBeforeCommit) {
                // Reset and acknowledgement race the request already accepted by the transport.
                resetBeforeCommit = false
                head = null
                accepted.clear()
                epochs[session.binding] = id()
            }
            if (epochs[session.binding] != journalEpoch) {
                staleEpochs++
                return null
            }
            val m = WaveAnswerWire.decodeMutation(WaveAnswerWire.encodeMutation(mutation))
            check(m.recordingId == target.serverRecordingId && m.theme == target.theme)
            writes.add(m)
            val known = accepted[m.eventId]
            val status = when {
                known != null -> {
                    check(known == m)
                    WaveAnswerStatus.REPLAY
                }
                (head?.revision ?: 0L) != m.baseRevision -> WaveAnswerStatus.CONFLICT
                else -> {
                    accepted[m.eventId] = m
                    head = WaveAnswerState(m.baseRevision + 1, m)
                    WaveAnswerStatus.APPLIED
                }
            }
            outcomes.add(status)
            if (lostReply) {
                lostReply = false
                return null
            }
            return WaveAnswerReply(status, WaveAnswerWire.encodeState(head))
        }
    }

    private inner class Phone {
        val binding = WaveAnswerBinding(
            UUID.randomUUID(), owner, sona, UUID.randomUUID(), DeviceId.random(), 1, id(), 0, id(),
        )
        val session = WaveAnswerSession(binding, true)
        private val profile = binding.profileId.toString()
        private val name = "wave-exchange-${id()}.db"
        private val wave = PersonalWaveSession.start("GENERAL", genre = target.theme)
        private val entries = List(10) {
            NewPlaybackQueueEntry(LocalId.random(), LocalId.random(), "WAVE", "LOCAL_THEN_VAULT")
        }
        private val audible = entries[7]
        private val ref = audible.trackRefId.value
        private val track = AudibleWaveTrack(profile, wave.id.value, audible.queueEntryId.value, ref)
        private lateinit var db: AutPlayDatabase
        lateinit var queue: WaveAnswerQueue
        private lateinit var exchange: WaveAnswerExchange

        fun open() {
            if (::db.isInitialized) db.close()
            db = AutPlayDatabase.open(context, name)
            queue = WaveAnswerQueue(db) { binding }
            exchange = WaveAnswerExchange(queue, remote)
        }

        fun close() {
            if (::db.isInitialized) db.close()
            context.deleteDatabase(name)
        }

        suspend fun seed() {
            open()
            val client = ClientEventBinding(UserId(owner.toString()), binding.deviceId, ServerProfileId(profile))
            val epoch = SyncBindingInitializer(db).ensure(client).journalEpoch
            remote.epochs[binding] = epoch
            db.libraryDao().upsertTrackRefs(entries.map { entry ->
                UserTrackRefEntity(
                    localUserTrackRefId = entry.trackRefId.value, serverUserTrackRefId = id(), localRecordingId = null,
                    serverRecordingId = if (entry == audible) target.serverRecordingId else id(),
                    resolutionStatus = "RESOLVED", rawTitle = "QA", rawArtist = "QA", rawAlbum = null,
                    rawDurationMs = 180000, resolutionConfidence = null, syncState = "CLEAN",
                    serverRowVersion = 1, lastLocalSequence = 0, createdAtMs = 1, updatedAtMs = 1,
                    deletedAtMs = null, serverProfileId = profile,
                )
            })
            db.libraryDao().upsertEntry(LibraryEntryEntity(
                id(), id(), ref, 1, "IMPORT", "VAULT", "CLEAN", 1, 0, null, 1, profile,
            ))
            PlaybackPersistenceRepository(db).activateQueue(
                wave.id, entries, "USER", wave.queueContext(client.copy(journalEpoch = LocalId(epoch))),
                profile, "GENERAL", 1, startEntryId = audible.queueEntryId,
            )
            db.libraryDao().setWaveQuestion(WaveQuestionEntity(
                profile, wave.id.value, 2, 1, 0, audible.queueEntryId.value, ref, "s:${target.serverRecordingId}",
                target.theme, 8, if (this === a) 1000L else 2000L,
            ))
        }

        suspend fun edit(choice: WaveFit?) {
            val current = requireNotNull(WaveQuestions.current(db, track))
            requireNotNull(WaveQuestions.save(db, track, current, choice, stillPlaying = { true }, queue = queue))
        }

        suspend fun exclude(value: Boolean) {
            db.libraryDao().upsertPreference(UserTrackPreferenceEntity(
                ref, "LIKED", null, value, "CLEAN", 0, 1, profile,
            ))
        }

        suspend fun answer() = db.libraryDao().waveAnswer(profile, ref, target.theme)

        suspend fun membership(present: Boolean) {
            val dao = db.libraryDao()
            val entry = requireNotNull(dao.entryForTrack(ref))
            dao.upsertEntry(entry.copy(removedAtMs = if (present) null else 2L))
        }

        suspend fun sync(refresh: Boolean = true) = exchange.synchronize(binding, refresh)

        suspend fun review(pair: WaveAnswerConflict, action: WaveConflictAction) =
            exchange.review(session, pair, action)

        suspend fun rows() = db.waveAnswerQueueDao().listForBinding(
            profile, owner.toString(), sona.toString(), binding.bindingId.toString(), binding.deviceId.value,
            binding.identityEpoch, binding.sessionFamilyId,
        )
    }

    @Before fun seed(): Unit = runBlocking {
        a.seed()
        b.seed()
    }

    @After fun close() {
        try { a.close() } finally { b.close() }
    }

    @Test
    fun lostReceiptSurvivesRestartThenTheSecondPhoneReceivesTheUndo(): Unit = runBlocking {
        a.edit(WaveFit.STRONG)
        if (!WaveQuestions.pilot) {
            assertNull(a.sync())
            assertNull(b.sync())
            assertTrue(remote.writes.isEmpty() && remote.pages.isEmpty())
            return@runBlocking
        }
        remote.lostReply = true
        assertEquals(a.session, a.sync())
        val original = remote.writes.single()
        assertEquals(original.eventId, a.answer()?.eventId)
        assertEquals(listOf(target), a.queue.targets(a.session, pendingOnly = true))
        assertTrue(b.rows().isEmpty())
        assertEquals(b.session, b.sync())
        assertEquals(original.eventId, b.answer()?.eventId)
        assertEquals(WaveFit.STRONG, b.answer()?.choice)
        a.open()
        assertEquals(a.session, a.sync(refresh = false))
        assertEquals(listOf(original, original), remote.writes)
        assertEquals(listOf(WaveAnswerStatus.APPLIED, WaveAnswerStatus.REPLAY), remote.outcomes)
        assertEquals(1L, remote.head?.revision)
        assertTrue(a.queue.targets(a.session, pendingOnly = true).isEmpty())

        a.edit(null)
        a.sync(refresh = false)
        val undo = requireNotNull(remote.head)
        assertEquals(2L, undo.revision)
        assertNull(undo.mutation.choice)
        b.open()
        assertEquals(WaveFit.STRONG, b.answer()?.choice)
        b.sync()
        assertNull(b.answer())
        assertEquals(undo.mutation, b.queue.local(b.session, target))
        b.sync()
        assertEquals(3, remote.writes.size)
    }

    @Test
    fun aDelayedWriteCannotRestoreAChoiceAfterServerResetAndAcknowledgement(): Unit = runBlocking {
        a.edit(WaveFit.PARTIAL)
        remote.resetBeforeCommit = true
        a.sync(refresh = false)
        assertTrue(remote.writes.isEmpty())
        assertNull(remote.head)
        assertEquals(if (WaveQuestions.pilot) 1 else 0, remote.staleEpochs)
        assertEquals(WaveFit.PARTIAL, a.answer()?.choice)
        assertNull(b.answer())
    }

    @Test
    fun offlineConflictWaitsForExplicitResolutionAtTheObservedRevision(): Unit = runBlocking {
        a.edit(WaveFit.NO)
        b.edit(WaveFit.PARTIAL)
        if (!WaveQuestions.pilot) {
            assertTrue(a.rows().isEmpty() && b.rows().isEmpty())
            return@runBlocking
        }
        a.sync(refresh = false)
        b.sync()
        assertEquals(listOf(WaveAnswerStatus.APPLIED, WaveAnswerStatus.CONFLICT), remote.outcomes)
        assertEquals(WaveFit.PARTIAL, b.answer()?.choice)
        val winner = requireNotNull(remote.head)
        assertEquals(winner, b.queue.conflict(b.session, target))
        b.open()
        b.sync()
        assertEquals(2, remote.writes.size)
        val pair = WaveAnswerConflict(requireNotNull(b.queue.local(b.session, target)), winner)
        remote.allowRead = true
        assertTrue(b.review(pair, WaveConflictAction.SHOW))
        remote.revoked = true
        for (action in WaveConflictAction.entries) assertFalse(b.review(pair, action))
        assertEquals(WaveFit.PARTIAL, b.answer()?.choice)
        assertEquals(winner, b.queue.conflict(b.session, target))
        remote.revoked = false
        assertTrue(b.review(pair, WaveConflictAction.ACCEPT_REMOTE))
        assertNull(b.queue.conflict(b.session, target))
        assertEquals(a.answer()?.eventId, b.answer()?.eventId)
        assertEquals(WaveFit.NO, b.answer()?.choice)
        b.sync()
        assertEquals(2, remote.writes.size)
    }

    @Test
    fun anEditDuringTheDialogRequiresANewDecisionOnTheExactPair(): Unit = runBlocking {
        if (!WaveQuestions.pilot) return@runBlocking
        a.edit(WaveFit.NO)
        b.edit(WaveFit.PARTIAL)
        a.sync(refresh = false)
        b.sync(refresh = false)
        remote.allowRead = true
        val local = requireNotNull(b.queue.local(b.session, target))
        val first = WaveAnswerConflict(local, requireNotNull(remote.head))
        assertTrue(b.review(first, WaveConflictAction.SHOW))
        a.edit(null)
        a.sync(refresh = false)
        assertFalse(b.review(first, WaveConflictAction.KEEP_LOCAL))
        assertEquals(local, b.queue.local(b.session, target))
        assertEquals(remote.head, b.queue.conflict(b.session, target))
        assertNull(b.queue.begin(b.session, target))
        val second = WaveAnswerConflict(local, requireNotNull(remote.head))
        assertTrue(b.review(second, WaveConflictAction.KEEP_LOCAL))
        b.sync(refresh = false)
        assertEquals(3L, remote.head?.revision)
        assertEquals(WaveFit.PARTIAL, remote.head?.mutation?.choice)
        assertFalse(local.eventId == remote.head?.mutation?.eventId)
    }

    @Test
    fun removingTheEntryPausesRetriesAndDiscoveryUntilItReturns(): Unit = runBlocking {
        if (!WaveQuestions.pilot) return@runBlocking
        a.edit(WaveFit.PARTIAL)
        remote.lostReply = true
        a.sync(refresh = false)
        val original = remote.writes.single()
        a.membership(false)
        b.membership(false)
        a.open()
        a.sync()
        b.sync()
        assertEquals(listOf(original), remote.writes)
        assertEquals(original.eventId, a.answer()?.eventId)
        assertTrue(b.rows().isEmpty())
        assertNull(b.answer())
        a.membership(true)
        b.membership(true)
        a.sync()
        b.sync()
        assertEquals(listOf(original, original), remote.writes)
        assertEquals(listOf(WaveAnswerStatus.APPLIED, WaveAnswerStatus.REPLAY), remote.outcomes)
        assertEquals(original.eventId, b.answer()?.eventId)
        assertTrue(a.queue.targets(a.session, pendingOnly = true).isEmpty())
    }

    @Test
    fun disabledCapabilityAndFilteredPagesDoNotLeakOrEraseLocalChoices(): Unit = runBlocking {
        a.edit(WaveFit.PARTIAL)
        remote.enabled = false
        assertNull(a.sync())
        assertTrue(remote.writes.isEmpty() && remote.pages.isEmpty())
        assertEquals(WaveFit.PARTIAL, a.answer()?.choice)
        if (!WaveQuestions.pilot) return@runBlocking
        remote.enabled = true
        a.sync(refresh = false)
        remote.hiddenRows = 32
        b.exclude(true)
        b.sync()
        assertEquals(listOf(0, 8, 16, 24), remote.pages)
        assertTrue(b.rows().isEmpty())
        b.sync()
        assertEquals(32, remote.pages.last())
        assertTrue(b.rows().isEmpty())
        assertNull(b.answer())
        b.exclude(false)
        b.sync()
        b.sync()
        assertEquals(listOf(0, 8, 16, 24, 32, 0, 8, 16, 24, 32), remote.pages)
        assertEquals(a.answer()?.eventId, b.answer()?.eventId)
        assertEquals(WaveFit.PARTIAL, b.answer()?.choice)
        assertEquals(1, remote.writes.size)
    }
}
