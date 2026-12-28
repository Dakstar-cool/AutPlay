package app.autplay.application.portableaccount

import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.MomentEntry
import app.autplay.data.local.MomentPlaylist
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class PortableMomentsSyncTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "portable-moments-f01.db"
    private lateinit var db: AutPlayDatabase
    private lateinit var second: AutPlayDatabase
    private fun id(n: Int) = "00000000-0000-4000-8000-" + n.toString().padStart(12, '0')
    private val account = id(1)
    private val profile = id(2)
    private val other = id(3)
    private val list = MomentPlaylist(profile, id(4), "Для подхода", "SETS", 45, 99)
    private val entry = MomentEntry(profile, id(5), list.id, id(6), "Track", "vault:" + id(7),
        70_000, 105_000, 1, 100)
    private val chorus = entry.copy(id = id(8), position = 2, startMs = 140_000, endMs = 151_000)

    @Before fun setup() {
        context.deleteDatabase(name)
        context.deleteDatabase("$name.second")
        db = AutPlayDatabase.open(context, name)
        second = AutPlayDatabase.open(context, "$name.second")
    }

    @After fun cleanup() {
        db.close()
        second.close()
        context.deleteDatabase(name)
        context.deleteDatabase("$name.second")
    }

    private inner class Server : PortableAccountDataTransport {
        override var momentsSupported: Boolean? = true
        val remote = linkedMapOf<String, PortableDataRecord>()
        var failPost = false
        var onPost: suspend () -> Unit = {}

        override suspend fun download(accountId: String, source: String, after: PortableDataCursor): PortableDataPage {
            assertEquals(account, accountId)
            if (source != "moments_v1") return PortableDataPage(account, emptyList(), null, null)
            check(momentsSupported != false)
            momentsSupported = true
            val records = remote.values.toList().asReversed()
            val cursor = records.firstOrNull()?.let { PortableDataCursor("2026-01-01T00:00:00Z", it.recordId) }
            return PortableDataPage(accountId, records, cursor, null)
        }

        override suspend fun upload(accountId: String, records: List<PortableDataRecord>) {
            check(momentsSupported == true && records.all { it.kind in setOf("MOMENT_LIST", "MOMENT_ENTRY") })
            check(!failPost)
            for (record in records) remote.merge(record.recordId, record, PortableAccountDataCodec::merge)
            onPost()
        }
    }

    private suspend fun sync(database: AutPlayDatabase, profileId: String, server: Server, budget: Int = 32) =
        PortableAccountDataSync(PortableAccountDataRepository(database), server, maxPages = budget).run(account, profileId)

    @Test fun ordinaryExclusionAndMomentPagesAdvanceOnlyTheirOwnCursors(): Unit = runBlocking {
        val repo = PortableAccountDataRepository(db)
        repo.persistOwnership(account, profile)
        val rule = ArtistExclusionRule("mb:" + id(10), 1, true)
        val exclusion = PortableAccountDataCodec.checked(rule.recordId(account), "ARTIST_EXCLUSION", rule.document())
        val ordinary = PortableAccountDataCodec.checked(id(11), "PLAYLIST", buildJsonObject {
            put("version", 1)
            put("updated_at_ms", 100)
            put("name", "Ordinary")
            put("description", JsonNull)
            put("deleted", false)
        })
        // A legacy ACK of the newest revision must not silently acknowledge the three older edits.
        val moments = listOf(list.portable(), entry.portable())
        repo.mergeRecords(account, moments + exclusion + ordinary)
        assertEquals(listOf(ordinary), repo.uploadPage(account, profile)?.records)
        assertNull(repo.uploadPage(account, profile, artistPreferences = true))
        val posts = mutableListOf<List<PortableDataRecord>>()
        val remote = object : PortableAccountDataTransport {
            override var momentsSupported: Boolean? = false
            override var artistExclusionsSupported: Boolean? = false
            override suspend fun download(accountId: String, source: String, after: PortableDataCursor): PortableDataPage {
                if (source == "moments_v1") check(momentsSupported == true)
                if (source == "artist_exclusions") check(artistExclusionsSupported == true)
                return PortableDataPage(accountId, emptyList(), null, null, after)
            }
            override suspend fun upload(accountId: String, records: List<PortableDataRecord>) {
                check(records == listOf(ordinary) || (momentsSupported == true && records == moments))
                posts.add(records)
            }
            override suspend fun uploadExclusions(
                accountId: String, records: List<PortableDataRecord>,
            ): List<PortableDataRecord> {
                check(artistExclusionsSupported == true && records == listOf(exclusion))
                posts.add(records)
                return records
            }
        }
        suspend fun pass() {
            assertEquals(PortableAccountDataSyncOutcome.COMPLETE,
                PortableAccountDataSync(repo, remote, maxPages = 32).run(account, profile))
        }
        suspend fun revision(key: String) = repo.cursor(account, profile, key).uploadedRevision
        pass()
        assertEquals(listOf(listOf(ordinary)), posts)
        assertEquals(4L, revision("upload"))
        assertEquals(0L, revision("exclusion-upload"))
        assertEquals(0L, revision("upload:moments_v1"))
        remote.artistExclusionsSupported = true
        pass()
        assertEquals(3L, revision("exclusion-upload"))
        assertEquals(0L, revision("upload:moments_v1"))
        remote.momentsSupported = true
        pass()
        pass()
        assertEquals(listOf(listOf(ordinary), listOf(exclusion), moments), posts)
        assertEquals(4L, revision("upload"))
        assertEquals(3L, revision("exclusion-upload"))
        assertEquals(2L, revision("upload:moments_v1"))
        repo.beginPass(account, profile)
        for (source in listOf("records", "artist_preferences", "artist_exclusions")) {
            val before = repo.cursor(account, profile, "remote:$source")
            val bad = PortableDataPage(account, moments, null, null)
            assertTrue(runCatching { repo.applyPage(account, profile, source, bad) }.isFailure)
            assertEquals(before, repo.cursor(account, profile, "remote:$source"))
        }
    }

    @Test fun oldServerAndFailedPostsRetainRangesThenTwoClientsConverge(): Unit = runBlocking {
        val repo = PortableAccountDataRepository(db)
        repo.persistOwnership(account, profile)
        repo.persistOwnership(id(20), id(21))
        repo.persistOwnership(account, null, ownerSinceMs = 50)
        PortableAccountDataRepository(second).persistOwnership(account, other)
        db.momentDao().put(list)
        db.momentDao().put(entry)
        db.momentDao().put(chorus)
        db.momentDao().put(list.copy(profile = id(21), id = id(22)))
        db.momentDao().put(list.copy(profile = "legacy-unscoped", createdAt = 49, id = id(23)))
        db.momentDao().put(entry.copy(profile = "legacy-unscoped", playlistId = id(23), id = id(24)))
        val server = Server().apply { momentsSupported = false }
        assertEquals(PortableAccountDataSyncOutcome.COMPLETE, sync(db, profile, server))
        assertTrue(server.remote.isEmpty())
        assertTrue(db.momentDao().entry(profile, entry.id)!!.dirty)
        server.momentsSupported = true
        server.failPost = true
        assertTrue(runCatching { sync(db, profile, server) }.isFailure)
        assertNull(repo.uploadPage(account, profile))
        db.close()
        db = AutPlayDatabase.open(context, name)
        server.failPost = false
        server.momentsSupported = null
        assertEquals(PortableAccountDataSyncOutcome.COMPLETE, sync(db, profile, server, budget = 1))
        assertEquals(setOf(list.id, entry.id, chorus.id), server.remote.keys)
        assertEquals(PortableAccountDataSyncOutcome.COMPLETE, sync(second, other, server))
        val copy = second.momentDao()
        assertEquals(list.copy(profile = other, dirty = false), copy.playlist(other, list.id))
        assertEquals(listOf(entry.id, chorus.id), copy.snapshot(other, list.id).map { it.entry.id })
        assertNull(copy.playlist(profile, list.id))
        copy.put(list.copy(profile = other, mode = "INTERVAL", restSeconds = 12, updatedAt = 110))
        copy.put(chorus.copy(profile = other, deleted = true, updatedAt = 111))
        db.momentDao().put(entry.copy(endMs = 103_000, updatedAt = 112))
        sync(second, other, server)
        sync(db, profile, server)
        sync(second, other, server)
        assertEquals(12, db.momentDao().playlist(profile, list.id)!!.restSeconds)
        assertEquals("INTERVAL", db.momentDao().playlist(profile, list.id)!!.mode)
        assertTrue(db.momentDao().entry(profile, chorus.id)!!.deleted)
        assertEquals(103_000L, copy.snapshot(other, list.id).single().entry.endMs)
    }

    @Test fun aSecondDeviceMatchesOnlyAnAvailableLocalDigestInItsOwnProfile(): Unit = runBlocking {
        suspend fun add(owner: String, n: Int, hash: ByteArray, status: String = "AVAILABLE") {
            db.libraryDao().upsertTrackRef(UserTrackRefEntity(id(n), null, null, null, "UNRESOLVED", "Track",
                null, null, null, null, "CLEAN", null, 0, 1, 1, null, owner))
            db.localAudioDao().upsertState(LocalAudioStateEntity(id(100 + n), id(n), null, null,
                "content://test/$n", true, hash, null, null, null, null, null, null, null, null,
                200_000, status, "EXTERNAL", 1024, null, null, 1, 1))
        }
        val digest = ByteArray(32) { 0x7f }
        db.momentDao().put(list)
        db.momentDao().put(entry.copy(version = "sha256:" + "7f".repeat(32)))
        add(other, 11, digest)
        add(profile, 12, ByteArray(32))
        add(profile, 13, digest, "MISSING")
        assertNull(db.momentDao().snapshot(profile, list.id).single().ref)
        add(profile, 14, digest)
        assertEquals(id(14), db.momentDao().snapshot(profile, list.id).single().ref)
        db.momentDao().put(entry)
        assertNull(db.momentDao().snapshot(profile, list.id).single().ref)
    }

    @Test fun staleAcknowledgementDoesNotResetTheNextEditOrLeakIntoOrdinarySources(): Unit = runBlocking {
        val repo = PortableAccountDataRepository(db)
        repo.persistOwnership(account, profile)
        val server = Server()
        db.momentDao().put(list)
        val renamed = list.copy(name = "Рок", updatedAt = 102)
        server.onPost = { db.momentDao().put(renamed) }
        sync(db, profile, server)
        assertEquals(renamed, db.momentDao().playlist(profile, list.id))
        server.onPost = {}
        sync(db, profile, server)
        assertEquals(renamed.portable(), server.remote[list.id])
        assertNull(repo.uploadPage(account, profile))
        val invalid = PortableDataPage(account, listOf(entry.portable()), null, null)
        assertTrue(runCatching { repo.applyPage(account, profile, "records", invalid) }.isFailure)
        assertNull(db.momentDao().entry(profile, entry.id))
    }
}
