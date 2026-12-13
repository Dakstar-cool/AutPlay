package app.autplay.application.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.JournalLineageEntity
import app.autplay.data.local.entity.OfflineJournalEventEntity
import app.autplay.data.local.entity.SyncCursorEntity
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaylistDeletionSyncTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "playlist-deletion-${LocalId.random().value}.db"
    private lateinit var db: AutPlayDatabase
    private val profile = LocalId.random().value
    private val owner = ClientEventBinding(UserId(LocalId.random().value), DeviceId(LocalId.random().value),
        ServerProfileId(profile), LocalId.random())
    private val track = LocalId.random().value
    private val library = LocalId.random().value
    private val removed = LocalId.random().value
    private val kept = LocalId.random().value
    private val firstEntry = LocalId.random().value
    private val secondEntry = LocalId.random().value
    private fun local(id: String) = remoteLocalId(profile, id)

    private class Transport(val page: List<RemoteEvent>, val ack: SyncAck? = null) : SyncTransport {
        val sent = mutableListOf<OfflineJournalEventEntity>()
        override suspend fun bind(binding: ClientEventBinding) = Unit
        override suspend fun push(binding: ClientEventBinding, events: List<OfflineJournalEventEntity>): List<SyncAck> {
            sent += events
            return listOfNotNull(ack)
        }
        override suspend fun pull(binding: ClientEventBinding, cursor: String?) =
            PullPage("after-${page.lastOrNull()?.sequence}", false, page)
        override suspend fun bootstrap(binding: ClientEventBinding, snapshotId: String?, pageToken: String?,
            pendingCount: Int): BootstrapPage = error("Unexpected bootstrap")
    }

    private fun membership(sequence: Long, playlist: String, entry: String) =
        RemoteEvent(LocalId.random().value, sequence, "PLAYLIST_ENTRY_UPSERTED", 1,
            """{"server_playlist_id":"$playlist","server_user_track_ref_id":"$track","position_key":"00000000:$entry"}""",
            "PLAYLIST_ENTRY", entry, 1)
    private fun deletion() = RemoteEvent(LocalId.random().value, 7, "AGGREGATE_DELETED", 1,
        "{}", "PLAYLIST", removed, 2, "DELETE", LocalId.random().value)

    @Before fun seed() = runBlocking {
        db = AutPlayDatabase.open(context, name)
        val lineage = JournalLineageEntity(LocalId.random().value, owner.userId.value, owner.deviceId.value,
            requireNotNull(owner.journalEpoch).value, 1, 1)
        db.journalDao().insertLineage(lineage)
        db.syncDao().upsertCursor(SyncCursorEntity(profile, lineage.lineageId, lineage.deviceId,
            lineage.journalEpoch, "start", 0, 0, null, "READY", null, 1))
        val initial = listOf(
            RemoteEvent(LocalId.random().value, 1, "USER_TRACK_REF_CREATED", 1,
                """{"title":"Shared"}""", "USER_TRACK_REF", track, 1),
            RemoteEvent(LocalId.random().value, 2, "LIBRARY_ENTRY_UPSERTED", 1,
                """{"server_user_track_ref_id":"$track","personal_save":true}""", "LIBRARY_ENTRY", library, 1),
            RemoteEvent(LocalId.random().value, 3, "PLAYLIST_CREATED", 1,
                """{"name":"Removed"}""", "PLAYLIST", removed, 1),
            RemoteEvent(LocalId.random().value, 4, "PLAYLIST_CREATED", 1,
                """{"name":"Kept"}""", "PLAYLIST", kept, 1),
            membership(5, removed, firstEntry), membership(6, kept, secondEntry),
        )
        assertTrue(SyncCoordinator(db, Transport(initial)).run(owner))
        assertEquals(2, CoreProductRepository(db).playlists(profile).first().size)
        assertEquals(1, db.playlistDao().activeEntryCount(local(removed)))
    }

    @After fun close() {
        db.close()
        context.deleteDatabase(name)
    }

    private suspend fun reopenAndVerify(expectedState: String) {
        db.close()
        db = AutPlayDatabase.open(context, name)
        val repository = CoreProductRepository(db)
        assertEquals(listOf(local(kept)), repository.playlists(profile).first().map { it.stableId })
        assertNull(repository.playlistDetail(local(removed), profile))
        val remaining = requireNotNull(repository.playlistDetail(local(kept), profile)).entries.single()
        assertEquals(local(secondEntry), remaining.localPlaylistEntryId)
        assertEquals(local(track), remaining.localUserTrackRefId)
        assertEquals("Shared", remaining.title)
        assertEquals(listOf(local(track)), repository.libraryEntries(profile).first().map { it.localUserTrackRefId })
        val dao = db.playlistDao()
        assertEquals(listOf(local(kept)), dao.observeContainingPlaylists(profile, local(track)).first())
        assertEquals(0, dao.activeEntryCount(local(removed)))
        val entry = requireNotNull(dao.entry(local(firstEntry)))
        assertNull(entry.activePositionKey)
        assertNotNull(entry.removedAtMs)
        assertEquals(expectedState, entry.syncState)
        assertEquals(expectedState, dao.playlist(local(removed))?.syncState)
        assertEquals(0, db.syncDao().observeOpenConflictCount(profile).first())
    }

    @Test fun deleteSurvivesReopenBeforeAndAfterSingleParentAcknowledgement() = runBlocking {
        val change = LocalId.random()
        LibraryVerticalSliceRepository(db).deletePlaylist(owner, LocalId(local(removed)), change, 10)
        reopenAndVerify("DIRTY")
        val ack = SyncAck(change.value, "APPLIED", aggregateType = "PLAYLIST",
            aggregateLocalId = local(removed), aggregateServerId = removed, serverRowVersion = 2)
        val transport = Transport(emptyList(), ack)
        assertTrue(SyncCoordinator(db, transport).run(owner))
        val event = transport.sent.single()
        assertEquals("AGGREGATE_DELETED", event.eventType)
        assertEquals("PLAYLIST", event.aggregateType)
        assertEquals(removed, event.aggregateServerId)
        assertEquals(1L, event.baseServerRowVersion)
        reopenAndVerify("CLEAN")
        val echo = Transport(listOf(deletion()))
        assertTrue(SyncCoordinator(db, echo).run(owner))
        assertTrue(echo.sent.isEmpty())
        reopenAndVerify("CLEAN")
    }

    @Test fun incomingDeleteClosesOnlyItsPositionsAndLateEntriesCannotResurrectIt() = runBlocking {
        val late = LocalId.random().value
        val remote = Transport(listOf(deletion(), membership(8, removed, late)))
        assertTrue(SyncCoordinator(db, remote).run(owner))
        assertTrue(remote.sent.isEmpty())
        reopenAndVerify("CLEAN")
        assertNull(db.playlistDao().entryByServerId(profile, late))
        assertNotNull(db.syncDao().tombstoneByServerId(profile, "PLAYLIST", removed))
    }
}
