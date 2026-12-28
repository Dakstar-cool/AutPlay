package app.autplay.application.playback

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.LocalId
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.PlaybackSessionOwner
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

@RunWith(AndroidJUnit4::class)
class VoiceQueueRoomTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "voice-queue-" + UUID.randomUUID() + ".db"
    private lateinit var database: AutPlayDatabase
    private val first = LocalId.random()
    private val second = LocalId.random()
    private val snapshot = LocalId.random()
    private val track = LocalId.random()
    private val wave = PersonalWaveSession.start(null)
    private var failRefresh = false
    private val commands = mutableListOf<PlaybackCommand>()
    private val owner = object : PlaybackSessionOwner {
        override suspend fun dispatch(command: PlaybackCommand) {
            commands += command
            check(!failRefresh)
        }
    }

    private fun entry(id: LocalId) = NewPlaybackQueueEntry(id, track, "LIBRARY", "LOCAL_THEN_VAULT")
    private fun guard() = QueueEditGuard(first.value, listOf(first.value, second.value)) { true }

    @Before fun setup() = runBlocking {
        database = AutPlayDatabase.open(context, name)
        database.libraryDao().upsertTrackRef(UserTrackRefEntity(track.value, LocalId.random().value, null,
            LocalId.random().value, "RESOLVED", "Один трек", "Группа", null, 1000, 1.0, "CLEAN",
            1, 0, 1, 1, null, "legacy-unscoped"))
        PlaybackPersistenceRepository(database).activateQueue(snapshot, listOf(entry(first), entry(second)),
            "USER", wave.queueContext(null), null, "GENERAL", 1)
    }

    @After fun close() {
        database.close()
        context.deleteDatabase(name)
    }

    @Test fun delayedConfirmationNeverEditsAChangedQueueOrReplacesIt() = runBlocking {
        val editor = QueueEditorRepository(database, owner)
        val old = guard()
        val third = LocalId.random()
        editor.addNext(entry(third), null, snapshot, old)
        val denied = runCatching { editor.removeUpcoming(second, null, snapshot, old) }
        assertTrue(denied.exceptionOrNull() is QueueEditFailure)
        val replacement = runCatching {
            PlaybackPersistenceRepository(database).activateQueue(LocalId.random(), listOf(entry(LocalId.random())),
                "LIBRARY", null, null, "GENERAL", 2,
                ordinaryReplacementGuard = OrdinaryQueueReplacementGuard(snapshot.value, "USER", null, old))
        }
        assertTrue(replacement.exceptionOrNull() is QueueEditFailure)
        assertEquals(listOf(first, third, second), editor.loadActive(null)?.entries?.map { it.queueEntryId })
        assertEquals(1, commands.size)
    }

    @Test fun clearingKillsContinuationButRetainsTheOriginalPresentationAfterRestart() = runBlocking {
        val editor = QueueEditorRepository(database, owner)
        val cancelled = QueueEditGuard(first.value, listOf(first.value, second.value)) { false }
        assertTrue(runCatching { editor.clearUpcoming(null, snapshot, cancelled) }.exceptionOrNull() is QueueEditFailure)
        assertTrue(commands.isEmpty())
        editor.clearUpcoming(null, snapshot, guard())
        database.close()
        database = AutPlayDatabase.open(context, name)
        val active = requireNotNull(database.queueDao().activeSnapshotOnce())
        assertEquals(first.value, active.currentEntryId)
        assertFalse(PersonalWaveSession.isPersonalQueue(active.sourceContextId))
        assertNull(PersonalWaveSession.restore(active.sourceContextId, null))
        assertEquals(wave, PersonalWaveSession.forListening(active.sourceContextId, null))
        assertTrue(PlaybackPersistenceRepository(database).extendWave(snapshot.value, first.value, 1, null, false).isEmpty())
    }

    @Test fun failedRefreshDoesNotRetryAnInsertionAndReopeningRestoresBothOccurrences() = runBlocking {
        failRefresh = true
        val third = LocalId.random()
        val result = runCatching { QueueEditorRepository(database, owner).addToEnd(entry(third), null, snapshot, guard()) }
        assertTrue(result.isFailure)
        database.close()
        database = AutPlayDatabase.open(context, name)
        val reopened = requireNotNull(QueueEditorRepository(database, owner).loadActive(null))
        assertEquals(listOf(first, second, third), reopened.entries.map { it.queueEntryId })
        assertEquals(first, reopened.currentEntryId)
        assertEquals(1, commands.size)
    }
}
