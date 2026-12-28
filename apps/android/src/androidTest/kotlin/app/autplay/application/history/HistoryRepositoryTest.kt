package app.autplay.application.history

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.portableaccount.PortableAccountDataCodec
import app.autplay.application.portableaccount.PortableAccountDataRepository
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.PortableAccountScopeEntity
import app.autplay.data.local.PortableLocalListeningRow
import app.autplay.data.local.entity.ListeningEventEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryRepositoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val databaseName = "history-parity.db"
    private lateinit var database: AutPlayDatabase

    @Before fun setUp() {
        context.deleteDatabase(databaseName)
        database = AutPlayDatabase.open(context, databaseName)
    }

    @After fun tearDown() {
        database.close()
        context.deleteDatabase(databaseName)
    }

    @Test fun keysetPagesAreBoundedStableAndKeepDuplicateListens() = runBlocking {
        val profile = "legacy-unscoped"
        val trackId = uuid(1)
        seedTrack(profile, trackId)
        listOf(uuid(11) to 200L, uuid(12) to 200L, uuid(13) to 100L).forEach { (eventId, startedAt) ->
            database.historyDao().insert(event(eventId, trackId, profile, startedAt))
        }
        val repository = HistoryRepository(database)

        val first = repository.loadPage(null, pageSize = 2)
        assertNotNull(first.nextCursor)
        val second = repository.loadPage(null, cursor = requireNotNull(first.nextCursor), pageSize = 2)

        assertEquals(listOf(uuid(12), uuid(11)), first.items.map { it.listeningEventId })
        assertEquals(listOf(uuid(13)), second.items.map { it.listeningEventId })
        assertEquals(3, (first.items + second.items).size)
        assertEquals(listOf(trackId, trackId, trackId), (first.items + second.items).map { it.localUserTrackRefId })
    }

    @Test fun accountHistoryShowsSavedRecordsOnceAcrossDevicesAndRetainsPendingLocalListens() = runBlocking {
        val account = uuid(1)
        val otherAccount = uuid(2)
        val a55 = uuid(3)
        val m52 = uuid(4)
        val otherProfile = uuid(5)
        val recording = uuid(6)
        val a55Track = uuid(7)
        val m52Track = uuid(8)
        val a55Copy = uuid(15)
        val m52Copy = uuid(16)
        val pending = uuid(17)
        val synced = uuid(11)
        val sameStart = uuid(12)
        val unmapped = uuid(13)
        val library = database.historyDao()
        val portable = PortableAccountDataRepository(database)
        database.portableAccountDao().addScope(PortableAccountScopeEntity(a55, account))
        database.portableAccountDao().addScope(PortableAccountScopeEntity(m52, account))
        database.portableAccountDao().addScope(PortableAccountScopeEntity(otherProfile, otherAccount))
        seedTrack(a55, a55Track, recordingId = recording)
        seedTrack(m52, m52Track, recordingId = recording)
        library.insert(event(a55Copy, a55Track, a55, 300))
        library.insert(event(m52Copy, m52Track, m52, 300))
        library.insert(event(pending, a55Track, a55, 350))
        val shared = listOf(
            listening(synced, a55Copy, uuid(18), 300),
            listening(synced, m52Copy, uuid(18), 300),
            listening(sameStart, null, recording, 300),
            listening(unmapped, null, uuid(19), 200),
        )
        portable.mergeRecords(account, shared)
        portable.mergeRecords(otherAccount, listOf(listening(uuid(20), null, recording, 999)))

        val repository = HistoryRepository(database)
        assertEquals(listOf(pending, sameStart, synced, unmapped),
            repository.loadPage(a55, accountId = account).items.map { it.listeningEventId })
        val first = repository.loadPage(m52, pageSize = 2, accountId = account)
        val second = repository.loadPage(m52, first.nextCursor, 2, account)
        assertEquals(listOf(sameStart, synced), first.items.map { it.listeningEventId })
        assertEquals(listOf(m52Track, m52Track), first.items.map { it.localUserTrackRefId })
        assertEquals(unmapped, second.items.single().listeningEventId)
        assertNull(second.items.single().localUserTrackRefId)
        val mismatched = repository.loadPage(a55, accountId = otherAccount)
        assertEquals(HistoryPage(emptyList(), null), mismatched)
        assertEquals(mismatched, repository.observeWindow(a55, otherAccount, 25).first())
        assertEquals(listOf(a55Copy, pending).sorted(),
            repository.loadPage(a55).items.map { it.listeningEventId }.sorted())

        val confirmed = uuid(14)
        val observed = async {
            withTimeout(5_000) {
                repository.observeWindow(a55, account, 25).first { it.items.firstOrNull()?.listeningEventId == confirmed }
            }
        }
        portable.mergeRecords(account, listOf(listening(confirmed, pending, recording, 350)))
        val a55Items = observed.await().items
        val m52Items = repository.loadPage(m52, accountId = account).items
        assertEquals(listOf(confirmed, sameStart, synced, unmapped), a55Items.map { it.listeningEventId })
        assertEquals(a55Items.map { it.copy(localUserTrackRefId = null) },
            m52Items.map { it.copy(localUserTrackRefId = null) })
        assertNotNull(library.event(pending))
    }

    private fun listening(id: String, alias: String?, track: String, started: Long) =
        PortableAccountDataCodec.listening(PortableLocalListeningRow(
            id, alias, track, "Shared title", "Shared artist", null, started, 50, 1_000,
            false, "ORGANIC", "GENERAL", started,
        ))

    private suspend fun seedTrack(profile: String, trackId: String, serverTrackId: String? = null, recordingId: String? = null) {
        database.libraryDao().upsertTrackRef(
            UserTrackRefEntity(
                localUserTrackRefId = trackId,
                serverUserTrackRefId = serverTrackId,
                localRecordingId = null,
                serverRecordingId = recordingId,
                resolutionStatus = "UNRESOLVED",
                rawTitle = "Repeated track",
                rawArtist = "Artist",
                rawAlbum = null,
                rawDurationMs = 1_000,
                resolutionConfidence = null,
                syncState = "LOCAL_ONLY",
                serverRowVersion = null,
                lastLocalSequence = 0,
                createdAtMs = 1,
                updatedAtMs = 1,
                deletedAtMs = null,
                serverProfileId = profile,
            ),
        )
    }

    private fun event(id: String, trackId: String, profile: String, startedAt: Long) = ListeningEventEntity(
        listeningEventId = id,
        localUserTrackRefId = trackId,
        serverRecordingId = null,
        startedAtMs = startedAt,
        playedMs = 50,
        trackDurationMs = 1_000,
        completionRatio = .05,
        eventOrigin = "ORGANIC",
        context = "GENERAL",
        recommendationRequestId = null,
        explicitFeedback = "NONE",
        excludedFromTaste = false,
        syncState = "LOCAL_ONLY",
        createdAtMs = startedAt,
        serverProfileId = profile,
    )

    private fun uuid(seed: Int): String = java.util.UUID(0, seed.toLong()).toString()
}
