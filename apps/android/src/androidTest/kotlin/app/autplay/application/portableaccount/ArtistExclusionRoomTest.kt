package app.autplay.application.portableaccount

import androidx.room3.testing.MigrationTestHelper
import androidx.room3.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.artist.ArtistExclusions
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.CatalogPage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArtistExclusionRoomTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val account = "55a493ae-3662-4c58-b2cf-1caba5bfed49"
    private val profile = "00000000-0000-4000-8000-000000000001"
    private val mbid = "458a5c4c-f705-43d9-b1fa-17bcc996fdfd"
    private val key = "mb:$mbid"
    private val id = PortableAccountDataRepository.exclusionId(account, key)

    @Test fun upgradeAndRestartKeepManualCopiesAndOnlyRemoveAutomaticGuestTracks(): Unit = runBlocking {
        val name = "voice-exclusions-" + System.nanoTime() + ".db"
        val helper = MigrationTestHelper(
            instrumentation, context.getDatabasePath(name), BundledSQLiteDriver(), AutPlayDatabase::class,
        )
        try {
            helper.createDatabase(33).use { db ->
                for (ref in listOf("duet", "namesake")) {
                    db.execSQL("""INSERT INTO user_track_ref(local_user_track_ref_id,server_recording_id,
                        resolution_status,sync_state,last_local_sequence,created_at_ms,updated_at_ms,server_profile_id)
                        VALUES('$ref','$ref','RESOLVED','LOCAL_ONLY',0,1,1,'$profile')""")
                    db.execSQL("""INSERT INTO artist_credit_projection VALUES('$ref','$profile','$ref',NULL,1,1,NULL)""")
                    db.execSQL("""INSERT INTO catalog_artist_credit_link VALUES(
                        '$ref','$profile','RECORDING','$ref','$ref','scope',1,1,1,1,1,1,NULL)""")
                    db.execSQL("""INSERT INTO catalog_artist_credit_link_owner VALUES(
                        '$ref','$profile','RECORDING','$ref','scope','$ref')""")
                }
                for ((i, artist) in listOf("band", "guest", "other").withIndex()) {
                    val ref = if (artist == "other") "namesake" else "duet"
                    db.execSQL("""INSERT INTO artist_projection VALUES(
                        '$artist','$profile','$artist','Same name',NULL,NULL,NULL,NULL,'CONFIRMED',1,1,NULL)""")
                    db.execSQL("""INSERT INTO artist_credit_name_projection VALUES(
                        '$artist','$profile','$ref','$artist',$i,'Same name','', 'PERFORMER')""")
                }
                db.execSQL("""INSERT INTO queue_snapshot(queue_snapshot_id,queue_type,source_context_id,current_entry_id,
                    current_position_ms,shuffle_mode,repeat_mode,is_active,active_slot,created_at_ms,updated_at_ms,server_profile_id)
                    VALUES('queue','USER','PERSONAL_WAVE_V1|test','current',2048,'ON','OFF',1,'ACTIVE',1,1,'$profile')""")
                for ((position, entry) in listOf("current","manual","guest-auto","namesake").withIndex()) {
                    val ref = if (entry == "namesake") "namesake" else "duet"
                    val origin = if (entry == "manual") "LIBRARY" else "WAVE"
                    db.execSQL("""INSERT INTO queue_entry(queue_entry_id,queue_snapshot_id,local_user_track_ref_id,
                        position,source_origin,source_audio_policy,created_at_ms)
                        VALUES('$entry','queue','$ref',$position,'$origin','LOCAL_THEN_VAULT',1)""")
                }
            }
            helper.runMigrationsAndValidate(35, listOf(
                AutPlayDatabase.MIGRATION_33_34, AutPlayDatabase.MIGRATION_34_35,
            )).use { db ->
                db.prepare("SELECT count(*) FROM queue_entry WHERE automatic=1").use {
                    assertTrue(it.step())
                    assertEquals(3L, it.getLong(0))
                }
            }
            val first = AutPlayDatabase.open(context, name)
            try {
                PortableAccountDataRepository(first).persistOwnership(account, profile)
                val editor = ArtistExclusions(first)
                val guest = editor.artists(profile, "duet").single { it.id == "guest" }
                assertFalse(guest.portable)
                editor.setExcluded(profile, guest, true)
                assertNull(PortableAccountDataRepository(first).exclusionPage(account, profile))
            } finally { first.close() }
            val reopened = AutPlayDatabase.open(context, name)
            try {
                val editor = ArtistExclusions(reopened)
                assertEquals(setOf("duet"), editor.blockedTracks(profile, listOf("duet", "namesake")))
                assertEquals(setOf("guest-auto"), editor.pruneUpcoming(profile, "queue", "current",
                    listOf("namesake", "manual", "guest-auto", "current")))
                assertEquals(listOf("current", "manual", "namesake"), reopened.queueDao().entries("queue", 20).map { it.queueEntryId })
                assertEquals(2048L, reopened.queueDao().activeSnapshotOnce()?.currentPositionMs)
                reopened.useWriterConnection { connection ->
                    connection.usePrepared("""INSERT INTO catalog_page VALUES(
                        '$profile','ranking-v2:$account:guest','{"artist_mbid":"$mbid","artist_mbid_confirmed":true}',1)""") { it.step() }
                }
                editor.bindVerified(account, profile)
                val linked = editor.excluded(profile).single()
                assertTrue(linked.portable)
                assertEquals(key, linked.id)
                editor.setExcluded(profile, linked, false)
                assertTrue(editor.blockedTracks(profile, listOf("duet")).isEmpty())
                assertEquals(3, reopened.queueDao().entries("queue", 20).size)
            } finally { reopened.close() }
        } finally { context.deleteDatabase(name) }
    }

    private fun rule(counter: Long, excluded: Boolean) = PortableAccountDataCodec.checked(
        id, "ARTIST_EXCLUSION", buildJsonObject {
            put("version", 1)
            put("artist_id", key)
            put("counter", counter)
            put("excluded", excluded)
        },
    )

    @Test fun rankingMustProveIdentityAndUnbanUsesTheMergedWinnerBeforeTheNextSync(): Unit = runBlocking {
        val name = "voice-link-" + System.nanoTime()
        val db = AutPlayDatabase.open(context, name)
        try {
            val records = PortableAccountDataRepository(db)
            records.persistOwnership(account, profile)
            val editor = ArtistExclusions(db)
            db.useWriterConnection { connection ->
                suspend fun insert(sql: String) { connection.usePrepared(sql) { it.step() } }
                insert("""INSERT INTO user_track_ref(local_user_track_ref_id,server_recording_id,
                    resolution_status,sync_state,last_local_sequence,created_at_ms,updated_at_ms,server_profile_id)
                    VALUES('song','song','RESOLVED','LOCAL_ONLY',0,1,1,'$profile')""")
                insert("""INSERT INTO artist_credit_projection VALUES('song','$profile','song',NULL,1,1,NULL)""")
                insert("""INSERT INTO catalog_artist_credit_link VALUES(
                    'song','$profile','RECORDING','song','song','scope',1,1,1,1,1,1,NULL)""")
                insert("""INSERT INTO catalog_artist_credit_link_owner VALUES(
                    'song','$profile','RECORDING','song','scope','song')""")
                insert("""INSERT INTO artist_projection VALUES(
                    'guest','$profile','guest','Guest',NULL,NULL,NULL,NULL,'CONFIRMED',1,1,NULL)""")
                insert("""INSERT INTO artist_credit_name_projection VALUES(
                    'guest','$profile','song','guest',0,'Guest','', 'PERFORMER')""")
            }
            val original = editor.artists(profile, "song").single()
            editor.setExcluded(profile, original, true)
            val pendingDialog = editor.excluded(profile).single()
            suspend fun ranking(flag: String) {
                val json = """{"artist_mbid":"$mbid"$flag}"""
                db.catalogProjectionDao().putCatalogPage(CatalogPage(profile, "ranking-v2:$account:guest", json, 1L))
            }
            for (value in listOf("", "false", "1", "\"true\"")) {
                ranking(if (value.isEmpty()) "" else ""","artist_mbid_confirmed":$value""")
                editor.bindVerified(account, profile)
                assertFalse(editor.artists(profile, "song").single().portable)
                assertNull(records.exclusionPage(account, profile))
            }
            records.mergeRecords(account, listOf(rule(5, false)))
            ranking(""","artist_mbid_confirmed":true""")
            assertTrue(editor.excluded(profile).isEmpty())
            assertTrue(editor.blockedTracks(profile, listOf("song")).isEmpty())
            records.mergeRecords(account, listOf(rule(5, true)))
            assertEquals(key, editor.excluded(profile).single().id)
            assertEquals(setOf("song"), editor.blockedTracks(profile, listOf("song")))
            editor.setExcluded(profile, pendingDialog, false)
            assertTrue(editor.excluded(profile).isEmpty())
            assertTrue(editor.blockedTracks(profile, listOf("song")).isEmpty())
            editor.bindVerified(account, profile)
            assertEquals(listOf(rule(6, false)), records.exclusionPage(account, profile)?.records)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun twoInstallationsConvergeDespiteStaleDeliveryAndRollback(): Unit = runBlocking {
        val name = "voice-client-" + System.nanoTime()
        val a = AutPlayDatabase.open(context, "$name-a")
        val b = AutPlayDatabase.open(context, "$name-b")
        try {
            val left = PortableAccountDataRepository(a)
            val right = PortableAccountDataRepository(b)
            var winner = rule(1, false)
            var enabled = false
            var readOnly = false
            val remote = object : PortableAccountDataTransport {
                override val artistExclusionsSupported get() = enabled
                override suspend fun upload(accountId: String, records: List<PortableDataRecord>) {
                    assertTrue(records.none { it.kind == "ARTIST_EXCLUSION" })
                }
                override suspend fun uploadExclusions(accountId: String, records: List<PortableDataRecord>): List<PortableDataRecord> {
                    assertTrue(enabled)
                    if (readOnly) throw PortableAccountDataException("account_request_invalid")
                    winner = PortableAccountDataCodec.merge(winner, records.single())
                    return listOf(winner)
                }
                override suspend fun download(accountId: String, source: String, after: PortableDataCursor): PortableDataPage {
                    val records = if (source == "artist_exclusions") listOf(winner) else emptyList()
                    return PortableDataPage(account, records, null, null)
                }
            }
            suspend fun sync(repo: PortableAccountDataRepository) {
                val outcome = PortableAccountDataSync(repo, remote, maxPages = 32).run(account, profile)
                assertEquals(PortableAccountDataSyncOutcome.COMPLETE, outcome)
            }
            left.persistOwnership(account, profile)
            right.persistOwnership(account, profile)
            left.mergeRecords(account, listOf(rule(2, true)))
            right.mergeRecords(account, listOf(rule(2, false)))
            sync(left)
            assertNotNull(left.exclusionPage(account, profile))
            assertNull(left.uploadPage(account, profile))
            assertNull(left.uploadPage(account, profile, artistPreferences = true))
            enabled = true
            readOnly = true
            sync(left)
            assertNotNull(left.exclusionPage(account, profile))
            readOnly = false
            sync(right)
            sync(left)
            sync(right)
            assertEquals(rule(2, true), winner)
            assertEquals(winner, PortableAccountDataRepository.decode(requireNotNull(b.portableAccountDao().record(account, id))))
            right.mergeRecords(account, listOf(rule(3, false)))
            sync(right)
            sync(left)
            left.mergeRecords(account, listOf(rule(2, true), rule(2, true)))
            assertEquals(rule(3, false), PortableAccountDataRepository.decode(requireNotNull(a.portableAccountDao().record(account, id))))
            assertNull(left.exclusionPage(account, profile))
            val leaked = PortableDataPage(account, listOf(winner), null, null)
            assertTrue(runCatching { left.applyPage(account, profile, "records", leaked) }.isFailure)
            assertTrue(runCatching { left.applyPage(account, profile, "artist_preferences", leaked) }.isFailure)
            left.beginPass(account, profile)
            val newer = rule(4, true)
            left.mergeRecords(account, listOf(newer))
            val sent = requireNotNull(left.exclusionPage(account, profile))
            left.mergeRecords(account, listOf(rule(5, false)))
            left.acknowledgeExclusions(account, profile, sent, listOf(newer))
            assertEquals(listOf(rule(5, false)), left.exclusionPage(account, profile)?.records)
            assertTrue(runCatching { left.applyPage(account, profile, "artist_exclusions",
                leaked.copy(accountId = profile)) }.isFailure)
            assertTrue(runCatching { left.applyPage(account, profile, "artist_exclusions",
                leaked.copy(records = listOf(winner.copy(recordId = account)))) }.isFailure)
            assertTrue(runCatching { left.applyPage(profile, profile, "artist_exclusions",
                leaked.copy(accountId = profile)) }.isFailure)
            // A second valid binding has an active pass of its own. Neither a delayed GET
            // nor an ACK sent by the first binding may touch its records or cursor.
            val otherOwner = "8d6a4405-1384-45f6-a648-1bfa119f6118"
            val otherProfile = "5eda424c-1016-4913-890a-d514ef065701"
            left.persistOwnership(otherOwner, otherProfile)
            left.beginPass(otherOwner, otherProfile)
            val otherCursor = left.cursor(otherOwner, otherProfile, "remote:artist_exclusions")
            assertTrue(runCatching {
                left.applyPage(otherOwner, otherProfile, "artist_exclusions", leaked)
            }.isFailure)
            assertTrue(runCatching {
                left.acknowledgeExclusions(otherOwner, otherProfile, sent, listOf(newer))
            }.isFailure)
            assertEquals(otherCursor, left.cursor(otherOwner, otherProfile, "remote:artist_exclusions"))
            assertTrue(a.artistExclusions().portable(otherOwner).isEmpty())
            assertNull(left.exclusionPage(otherOwner, otherProfile))
            // Music reset deletes cursors and owner records. An old GET/POST cannot recreate either.
            a.useWriterConnection { connection ->
                connection.usePrepared("DELETE FROM portable_account_cursor") { it.step() }
                connection.usePrepared("DELETE FROM portable_account_record") { it.step() }
            }
            assertTrue(runCatching { left.acknowledgeExclusions(account, profile, sent, listOf(newer)) }.isFailure)
            assertTrue(runCatching { left.applyPage(account, profile, "artist_exclusions", leaked) }.isFailure)
            assertNull(a.portableAccountDao().record(account, id))
        } finally {
            a.close()
            b.close()
            context.deleteDatabase("$name-a")
            context.deleteDatabase("$name-b")
        }
    }
}
