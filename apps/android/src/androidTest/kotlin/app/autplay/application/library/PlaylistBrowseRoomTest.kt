package app.autplay.application.library

import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.OfflineCoreDetailState
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.PlaylistEntity
import app.autplay.data.local.entity.PlaylistEntryEntity
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.LocalId
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaylistBrowseRoomTest {
    @Test fun verifiedEditionSurvivesFullReadAndPagingAwayFromTheFirstTrack() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "playlist-header-${LocalId.random().value}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            val profile = LocalId.random().value
            val edition = LocalId.random().value
            val payload = """{"revision":1,"state":"READY","fields":{},"album_group_v1":{
                "schema_version":1,"provider":"MUSICBRAINZ","release_id":"$edition",
                "key":"musicbrainz:release:$edition","title":"Test album","album_artist":null,
                "release_date":null,"disc_number":null,"track_number":null,"evidence":{
                "source":"MUSICBRAINZ","source_id":"musicbrainz:release:$edition","locked":false,
                "normalization_version":"v1","observed_at":"2026-10-06T10:00:00Z"}}}"""
            val metadata = TrackMetadataEntity(profile, "first", 1, payload, null, 1)
            db.playlistDao().insertPlaylist(PlaylistEntity("playlist", null, "Playlist", null, "PRIVATE", "MANUAL",
                null, null, "LOCAL_ONLY", null, 0, 1, 1, null, profile))
            val first = UserTrackRefEntity("first", null, null, null, "UNRESOLVED", "Track", "Artist", null,
                120_000, null, "LOCAL_ONLY", null, 0, 1, 1, null, profile)
            db.libraryDao().upsertTrackRefs(listOf(first, first.copy(localUserTrackRefId = "other")))
            db.playlistDao().upsertEntries(List(401) { i ->
                val key = i.toString().padStart(4, '0')
                PlaylistEntryEntity("entry-$i", null, "playlist", if (i == 0) "first" else "other", key, key,
                    null, 1, "LOCAL_ONLY", null, 0, null, profile)
            })
            db.trackMetadataDao().upsert(metadata)
            val repo = CoreProductRepository(db)
            val preview = repo.playlistBrowse("playlist", profile, false)!!
            val complete = repo.playlistBrowse("playlist", profile, true, previewRows = preview.rowsById)!!
            val shifted = repo.playlistBrowse("playlist", profile, true, PlaylistViewport("entry-399", 399, 400))!!
            assertFalse(shifted.rowsById.containsKey("entry-0"))
            for (detail in listOf(preview, complete, shifted, complete.copy(entries = shifted.entries))) {
                assertEquals("first", detail.artworkTrackId)
                assertEquals(edition, detail.artworkReleaseMbid)
            }
            assertNull(repo.playlistBrowse("playlist", "different-profile", true))
            val own = TrackMetadataEntity(profile, "other", 1,
                """{"revision":1,"state":"LOCAL","fields":{}}""", "a".repeat(64), 1)
            db.trackMetadataDao().upsert(own.copy(serverProfileId = "different-profile"))
            assertEquals("first", repo.playlistBrowse("playlist", profile, true)!!.artworkTrackId)
            db.trackMetadataDao().upsert(own)
            val withLocal = repo.playlistBrowse("playlist", profile, false)!!
            val fullWithLocal = repo.playlistBrowse("playlist", profile, true, previewRows = withLocal.rowsById)!!
            for (detail in listOf(withLocal, fullWithLocal, repo.playlistDetail("playlist", profile)!!)) {
                assertEquals("other", detail.artworkTrackId)
                assertNull(detail.artworkReleaseMbid)
                assertEquals(edition, detail.entries.first().artworkReleaseMbid)
                assertTrue(detail.entries[1].hasTrackArtwork)
            }
            db.trackMetadataDao().upsert(own.copy(revision = 2, artworkSha256 = MUZMO_PLACEHOLDER_ARTWORK_SHA256))
            assertEquals("first", repo.playlistBrowse("playlist", profile, false)!!.artworkTrackId)
            assertEquals("first", repo.playlistBrowse("playlist", profile, true)!!.artworkTrackId)
            db.trackMetadataDao().upsert(metadata.copy(revision = 2,
                payloadJson = payload.replace("musicbrainz:release:", "invalid:")))
            assertNull(repo.playlistBrowse("playlist", profile, true)!!.artworkTrackId)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun membershipTracksActiveEntriesAndIsScopedToThePlaylistOwner(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "playlist-membership-${LocalId.random().value}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            val playlist = PlaylistEntity("playlist", null, "Playlist", null, "PRIVATE", "MANUAL",
                null, null, "LOCAL_ONLY", null, 0, 1, 1, null)
            db.playlistDao().insertPlaylist(playlist)
            db.libraryDao().upsertTrackRef(UserTrackRefEntity("track", null, null, null, "UNRESOLVED",
                "Track", "Artist", null, 120_000, null, "LOCAL_ONLY", null, 0, 1, 1, null))
            val entry = PlaylistEntryEntity("first", null, "playlist", "track", "a", "a", null, 1,
                "LOCAL_ONLY", null, 0, null)
            val repo = LibraryVerticalSliceRepository(db)
            val memberships = repo.containingPlaylists(null, "track")
            assertTrue(memberships.first().isEmpty())
            db.playlistDao().upsertEntries(listOf(entry, entry.copy(localPlaylistEntryId = "second",
                positionKey = "b", activePositionKey = "b")))
            assertEquals(setOf("playlist"), memberships.first())
            assertTrue(repo.containingPlaylists("other-account", "track").first().isEmpty())
            db.playlistDao().upsertEntry(entry.copy(activePositionKey = null, removedAtMs = 2))
            assertEquals(setOf("playlist"), memberships.first())
            db.playlistDao().upsertPlaylist(playlist.copy(deletedAtMs = 3))
            assertTrue(memberships.first().isEmpty())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun boundedPagesAndCompleteActionsPreserveOccurrences() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "playlist-browse-${LocalId.random().value}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            val playlist = LocalId.random()
            val track = LocalId.random()
            val unavailable = LocalId.random()
            val ids = List(5_200) { LocalId.random() }
            db.withWriteTransaction {
                db.playlistDao().insertPlaylist(PlaylistEntity(playlist.value, null, "Playlist", null, "PRIVATE", "MANUAL",
                    null, null, "LOCAL_ONLY", null, 0, 1, 1, null))
                val first = UserTrackRefEntity(track.value, null, null, null, "UNRESOLVED", "Track", "Artist", null,
                    120_000, null, "LOCAL_ONLY", null, 0, 1, 1, null)
                db.libraryDao().upsertTrackRefs(listOf(first, first.copy(localUserTrackRefId = unavailable.value,
                    rawTitle = "No audio", resolutionStatus = "CATALOG_ONLY")))
                db.playlistDao().upsertEntries(ids.mapIndexed { index, id ->
                    val key = "${index.toString().padStart(8, '0')}:${id.value}"
                    PlaylistEntryEntity(id.value, null, playlist.value,
                        if (index == 63) unavailable.value else track.value, key, key, index.toLong(), 1,
                        "LOCAL_ONLY", null, 0, null)
                })
            }
            val repository = CoreProductRepository(db)
            val stale = CorePlaylistDetailEntry(ids.first().value, unavailable.value, "Stale", null, null, true,
                hasTrackArtwork = true, artworkReleaseMbid = LocalId.random().value)
            val refreshed = repository.playlistBrowse(playlist.value, null, completeOrder = true,
                previewRows = mapOf(stale.localPlaylistEntryId to stale))!!.entries.first()
            assertEquals(track.value, refreshed.localUserTrackRefId)
            assertEquals("Track", refreshed.title)
            assertNull(refreshed.artworkReleaseMbid)
            val screen = OfflineCoreDetailState()
            val row = requireNotNull(db.libraryDao().trackRef(track.value))
            val sync = launch(start = CoroutineStart.UNDISPATCHED) {
                var version = 1L
                while (isActive) {
                    db.libraryDao().upsertTrackRef(row.copy(updatedAtMs = ++version))
                    delay(5)
                }
            }
            val collection = launch(Dispatchers.Main) {
                screen.observePlaylist(repository, DetailTarget(DetailKind.Playlist, playlist.value), null, "standalone") {
                    fail(it)
                }
            }
            try {
                suspend fun awaitPage(expectedEntry: LocalId): CorePlaylistDetail? = withContext(Dispatchers.Main) {
                    withTimeoutOrNull(9_000) {
                        while (screen.playlist?.rowsById?.containsKey(expectedEntry.value) != true) delay(20)
                        screen.playlist
                    }
                }
                val visible = awaitPage(ids.first())
                assertTrue(sync.isActive)
                assertEquals("The first preview must open during sync", ids.first().value,
                    visible?.entries?.first()?.localPlaylistEntryId)
                screen.updatePlaylistViewport(ids[210].value, 210, 218)
                assertNotNull("Scrolling must load the requested page during sync", awaitPage(ids[210]))
                sync.cancelAndJoin()
                db.libraryDao().upsertTrackRef(row.copy(rawTitle = "Final title"))
                val title = withContext(Dispatchers.Main) {
                    withTimeoutOrNull(9_000) {
                        while (screen.playlist?.rowsById?.get(ids[210].value)?.title != "Final title") delay(20)
                        screen.playlist?.rowsById?.get(ids[210].value)?.title
                    }
                }
                assertEquals("Final title", title)
            } finally {
                sync.cancelAndJoin()
                collection.cancelAndJoin()
            }
            val first = checkNotNull(repository.playlistBrowse(playlist.value, null, completeOrder = false))
            assertEquals(5_200, first.totalEntries)
            assertEquals(ids.take(100).map(LocalId::value), first.entries.map { it.localPlaylistEntryId })
            assertTrue(first.entries[63].unavailable)
            val boundary = PlaylistViewport(ids[62].value, 62, 69)
            val full = checkNotNull(repository.playlistBrowse(playlist.value, null, completeOrder = true, boundary))
            assertEquals(ids.map(LocalId::value), full.order.map { it.localPlaylistEntryId })
            assertEquals(ids.take(200).map(LocalId::value), full.entries.map { it.localPlaylistEntryId })
            val advanced = PlaylistViewport(ids[210].value, 210, 218)
            assertEquals(1..3, advanced.pages(full.order.size))
            val shifted = checkNotNull(repository.playlistBrowse(playlist.value, null, completeOrder = true, advanced))
            assertEquals(ids.subList(100, 400).map(LocalId::value), shifted.entries.map { it.localPlaylistEntryId })
            val latest = repository.playlistRows(full.order.page(51), null)
            assertEquals(ids.takeLast(100).map(LocalId::value), latest.map { it.localPlaylistEntryId })
            val playable = repository.playlistOrder(playlist.value, null).filterNot { it.unavailable }
            assertEquals(5_199, playable.size)
            val requestedOccurrence = ids[5_100].value
            val start = playable.indexOfFirst { it.localPlaylistEntryId == requestedOccurrence }
            val queue = playable.map { NewPlaybackQueueEntry(LocalId.random(), LocalId(it.localUserTrackRefId),
                "PLAYLIST", "LOCAL_THEN_VAULT") }
            val snapshot = LocalId.random()
            PlaybackPersistenceRepository(db).activateQueue(snapshot, queue, "PLAYLIST", playlist.value, null,
                "GENERAL", 5, queue[start].queueEntryId)
            val savedQueue = db.queueDao().entries(snapshot.value, 5_200)
            assertEquals(queue.map { it.queueEntryId.value }, savedQueue.map { it.queueEntryId })
            assertTrue(savedQueue.all { it.localUserTrackRefId == track.value })
            assertEquals(queue[start].queueEntryId.value, db.queueDao().snapshot(snapshot.value)?.currentEntryId)
            assertTrue(repository.playlistOrder(playlist.value, "other-account").isEmpty())

            val publication = playlistPublication(db, playlist.value, "legacy-unscoped", setOf(ids[65].value))
            val publishedOrder = publication.getValue("entries").jsonArray.map { it.jsonPrimitive.content }
            assertEquals(5_199, publishedOrder.size)
            assertEquals("1", publishedOrder[63])
            assertEquals("0", publishedOrder.last())
            assertEquals(2, publication.getValue("tracks").jsonArray.size)

            val edits = LibraryVerticalSliceRepository(db)
            val untouchedId = ids[20].value
            val untouchedPosition = db.playlistDao().entry(untouchedId)?.activePositionKey
            val firstAdded = LocalId.random()
            edits.addPlaylistEntry(null, playlist, firstAdded, track, LocalId.random(), null, null, 7, prepend = true)
            var ordered = repository.playlistOrder(playlist.value, null).map { it.localPlaylistEntryId }
            assertEquals(listOf(firstAdded.value) + ids.map(LocalId::value), ordered)
            edits.reorderPlaylistEntry(null, ids[63], ids[67], LocalId.random(), 8)
            ordered = repository.playlistOrder(playlist.value, null).map { it.localPlaylistEntryId }
            assertEquals(listOf(ids[64].value, ids[65].value, ids[66].value, ids[63].value, ids[67].value),
                ordered.subList(64, 69))
            assertEquals(untouchedPosition, db.playlistDao().entry(untouchedId)?.activePositionKey)
            edits.removePlaylistEntry(null, ids[63], LocalId.random(), 9)
            assertFalse(repository.playlistOrder(playlist.value, null).any { it.localPlaylistEntryId == ids[63].value })
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
