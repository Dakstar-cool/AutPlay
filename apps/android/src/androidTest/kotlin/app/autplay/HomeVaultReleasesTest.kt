package app.autplay

import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.library.editionTargetId
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.CatalogEditionTrack
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import java.util.UUID
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeVaultReleasesTest {
    private val profile = "listener"
    private val mbid = UUID.randomUUID().toString()
    private val release = UUID.randomUUID().toString()
    private val recording = UUID.randomUUID().toString()
    private val ref = UserTrackRefEntity("track", "server-track", null, recording, "RESOLVED",
        "First Snow", "Amber Ridge", "North", null, null, "CLEAN", 1, 0, 1, 1, null, profile)
    private val entry = LibraryEntryEntity("entry", "server-entry", "track", 1, "IMPORT", "VAULT",
        "CLEAN", 1, 0, null, 1, profile, personalSave = false)
    private val edition = CatalogEditionTrack(profile, "position", release, recording, "group", mbid,
        "North", "Amber Ridge", "ALBUM", "2026-12-24", 1, 1, null, "First Snow", "Amber Ridge",
        null, deleted = false, version = 1, sequence = 1)

    @Test fun deliveredReleaseOpensWithoutAPlayOrPersonalSaveAndRevertsOnRemoval() = inDatabase { db ->
        val dao = db.catalogProjectionDao()
        val core = CoreProductRepository(db)
        db.libraryDao().upsertTrackRef(ref)
        db.libraryDao().upsertEntry(entry.copy(availabilityStatus = "PENDING"))
        dao.putEditionTrack(edition)
        val updates = Channel<Map<String, String>>(Channel.UNLIMITED)
        withTimeout(15_000) {
            val observation = launch {
                homeVaultReleaseIds(dao, profile, listOf(mbid, mbid)).collect { updates.send(it) }
            }
            try {
                assertTrue(updates.receive().isEmpty())
                db.libraryDao().upsertEntry(entry)
                val owned = updates.receive()
                assertEquals(mapOf(mbid to editionTargetId(release)), owned)
                val card = CoreReleaseSummary(mbid, "North", "Amber Ridge", "2026-12-24",
                    mbid = mbid, catalogueOnly = true, fromSubscription = true)
                val merged = mergeHomeWeeklyReleases(emptyList(), emptyList(), followed = listOf(card),
                    ownedIds = owned).single()
                assertFalse(merged.catalogueOnly)
                assertTrue(merged.fromSubscription)
                val detail = requireNotNull(core.releaseDetail(merged.stableId, profile))
                assertEquals(mbid, detail.releaseMbid)
                assertEquals("track", detail.tracks.single().localUserTrackRefId)
                assertTrue(core.homeReleaseWindow(profile).first().ownedIds.isEmpty())
                assertTrue(core.libraryEntries(profile).first().isEmpty())
                assertTrue(core.recentlyPlayed(profile).first().isEmpty())
                db.libraryDao().upsertEntry(entry.copy(removedAtMs = 5))
                assertTrue(updates.receive().isEmpty())
            } finally {
                observation.cancel()
            }
        }
    }

    @Test fun aPendingAliasCannotReplaceThePlayableVaultRecording() = inDatabase { db ->
        val library = db.libraryDao()
        library.upsertTrackRef(ref.copy(localUserTrackRefId = "alias", serverUserTrackRefId = "aaa"))
        library.upsertTrackRef(ref)
        library.upsertEntry(entry)
        db.catalogProjectionDao().putEditionTrack(edition)
        val targets = homeVaultTargets(db.catalogProjectionDao(), profile, listOf(mbid)).first()
        val candidate = CoreReleaseSummary(mbid, "North", "Amber Ridge", "2026-12-24",
            mbid = mbid, catalogueOnly = true)
        val card = deliveredHomeReleases(listOf(candidate), emptyList(), targets, emptyList(), emptyList()).cards.single()
        assertEquals("track", card.artworkTrackId)
        val detail = requireNotNull(CoreProductRepository(db).releaseDetail(card.stableId, profile))
        assertEquals("track", detail.tracks.single().localUserTrackRefId)
        library.upsertEntry(entry.copy(removedAtMs = 5))
        val revoked = homeVaultTargets(db.catalogProjectionDao(), profile, listOf(mbid)).first()
        assertTrue(deliveredHomeReleases(listOf(candidate), emptyList(), revoked, emptyList(), emptyList()).cards.isEmpty())
    }

    @Test fun onlyAnUnambiguousLiveEditionInTheSameProfileCanOpen() = inDatabase { db ->
        val dao = db.catalogProjectionDao()
        db.libraryDao().upsertTrackRef(ref)
        db.libraryDao().upsertEntry(entry)
        dao.putEditionTrack(edition)
        dao.putEditionTrack(edition.copy(profile = "other", releaseId = UUID.randomUUID().toString()))
        assertTrue(homeVaultReleaseIds(dao, "other", listOf(mbid)).first().isEmpty())
        assertTrue(homeVaultReleaseIds(dao, profile, listOf(UUID.randomUUID().toString())).first().isEmpty())
        val targets = homeVaultReleaseIds(dao, profile, listOf(mbid))
        val duplicate = edition.copy(trackId = "conflict", releaseId = UUID.randomUUID().toString())
        dao.putEditionTrack(duplicate)
        assertTrue(targets.first().isEmpty())
        dao.putEditionTrack(duplicate.copy(deleted = true))
        assertEquals(editionTargetId(release), targets.first()[mbid])
        db.libraryDao().upsertEntry(entry.copy(personalSave = true))
        assertEquals(editionTargetId(release), targets.first()[mbid])
        assertEquals(ref.localUserTrackRefId, homeVaultTargets(dao, profile, listOf(mbid)).first()[mbid]?.artworkTrackId)
        assertEquals(editionTargetId(release), CoreProductRepository(db).homeReleaseWindow(profile).first().ownedIds[mbid])
        db.libraryDao().upsertEntry(entry.copy(personalSave = true, availabilityStatus = "PENDING"))
        assertTrue(targets.first().isEmpty())
        db.libraryDao().upsertEntry(entry)
        dao.putEditionTrack(edition.copy(trackId = "conflict", releaseMbid = UUID.randomUUID().toString()))
        assertTrue(targets.first().isEmpty())
        dao.putEditionTrack(duplicate.copy(deleted = true))
        db.libraryDao().upsertTrackRef(ref.copy(deletedAtMs = 5))
        assertTrue(targets.first().isEmpty())
    }

    @Test fun aConfirmedMetadataAlbumCanOpenBeforeEditionTracksArrive() = inDatabase { db ->
        db.libraryDao().upsertTrackRef(ref)
        db.libraryDao().upsertEntry(entry)
        val metadata = """{
            "revision":1,"state":"READY","fields":{"album":"North","mb_release_id":"$mbid"},
            "album_group_v1":{"schema_version":1,"provider":"MUSICBRAINZ","release_id":"$mbid",
                "key":"musicbrainz:release:$mbid","title":"North","album_artist":"Amber Ridge",
                "release_date":"2026-12-24","disc_number":1,"track_number":1,
                "evidence":{"source":"MUSICBRAINZ","source_id":"musicbrainz:release:$mbid",
                    "locked":false,"normalization_version":"v1","observed_at":"2026-12-24T10:00:00Z"}}
        }"""
        val row = TrackMetadataEntity(profile, "track", 1, metadata, null, 1)
        val targets = homeVaultReleaseIds(db.catalogProjectionDao(), profile, listOf(mbid))
        db.trackMetadataDao().upsert(row.copy(payloadJson = metadata.replace("schema_version\":1", "schema_version\":2")))
        assertTrue(targets.first().isEmpty())
        db.trackMetadataDao().upsert(row)
        val detail = requireNotNull(CoreProductRepository(db).releaseDetail(targets.first().getValue(mbid), profile))
        assertEquals(mbid, detail.releaseMbid)
        assertEquals("track", detail.tracks.single().localUserTrackRefId)
        db.catalogProjectionDao().putEditionTrack(edition)
        assertEquals(editionTargetId(release), targets.first()[mbid])
    }

    private fun inDatabase(test: suspend (AutPlayDatabase) -> Unit): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "home-releases-${UUID.randomUUID()}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            test(db)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
