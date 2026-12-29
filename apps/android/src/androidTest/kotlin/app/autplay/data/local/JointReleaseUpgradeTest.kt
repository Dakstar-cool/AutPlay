package app.autplay.data.local

import androidx.room3.testing.MigrationTestHelper
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.playback.MomentClip
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Both 1.1.9 QA branches wrote user_version 34. Only F01 owns the exported 34.json. */
@RunWith(AndroidJUnit4::class)
class JointReleaseUpgradeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val clip = MomentClip("sha256:" + "a".repeat(64), 5_000, 15_000).encode()

    @Test fun populatedMoments34KeepsRangesAndInfersOnlyWholeAutomaticTracks() = upgrade(voice = false)
    @Test fun populatedVoice34KeepsRulesAndDoesNotReclassifyManualEntries() = upgrade(voice = true)

    private fun seedVoice34(db: SQLiteConnection) {
        // Recreate the published Voice QA schema on top of 33, independently of the new migration.
        db.execSQL("""CREATE TABLE device_artist_exclusion (
            profile_id TEXT NOT NULL, artist_id TEXT NOT NULL, account_id TEXT, musicbrainz_key TEXT,
            name TEXT NOT NULL, counter INTEGER NOT NULL, excluded INTEGER NOT NULL,
            PRIMARY KEY(profile_id, artist_id))""")
        db.execSQL("ALTER TABLE queue_entry ADD COLUMN automatic INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE room_master_table SET identity_hash='c86bc9b7d9d05fe5147c3ca8cb5efd2d' WHERE id=42")
        db.execSQL("PRAGMA user_version=34")
        db.execSQL("INSERT INTO device_artist_exclusion VALUES ('profile','artist',NULL,NULL,'Name',7,1)")
    }

    private fun upgrade(voice: Boolean): Unit = runBlocking {
        val name = "joint-upgrade-${System.nanoTime()}.db"
        val helper = MigrationTestHelper(
            instrumentation, context.getDatabasePath(name), BundledSQLiteDriver(), AutPlayDatabase::class,
        )
        try {
            helper.createDatabase(if (voice) 33 else 34).use { sql ->
                if (voice) seedVoice34(sql)
                sql.execSQL("""INSERT INTO user_track_ref(local_user_track_ref_id, resolution_status,
                    sync_state, last_local_sequence, created_at_ms, updated_at_ms, server_profile_id)
                    VALUES('ref','UNRESOLVED','LOCAL_ONLY',0,1,1,'profile')""")
                sql.execSQL("""INSERT INTO queue_snapshot(queue_snapshot_id,queue_type,source_context_id,current_entry_id,
                    current_position_ms,shuffle_mode,repeat_mode,is_active,active_slot,created_at_ms,updated_at_ms,server_profile_id)
                    VALUES('queue','USER','PERSONAL_WAVE_V1|test','first',7700,'OFF','OFF',1,'ACTIVE',1,1,'profile')""")
                sql.execSQL("""INSERT INTO queue_entry(queue_entry_id,queue_snapshot_id,local_user_track_ref_id,position,
                    source_origin,source_audio_policy,created_at_ms) VALUES
                    ('first','queue','ref',0,'WAVE','LOCAL_THEN_VAULT',1),
                    ('second','queue','ref',1,'WAVE','LOCAL_THEN_VAULT',1)""")
                sql.execSQL("""INSERT INTO listening_event(listening_event_id,local_user_track_ref_id,started_at_ms,played_ms,
                    event_origin,context,explicit_feedback,excluded_from_taste,sync_state,created_at_ms,server_profile_id)
                    VALUES('event','ref',100,7700,'ORGANIC','GENERAL','NONE',0,'SYNCED',2,'profile')""")
                val source = if (voice) "exclusion-upload" else "upload:moments_v1"
                sql.execSQL("""INSERT INTO portable_account_cursor
                    VALUES('account','profile','$source','1970-01-01T00:00:00Z','key',14,0)""")
                if (voice) {
                    // The first WAVE entry was explicitly kept by the user.
                    sql.execSQL("UPDATE queue_entry SET automatic=1 WHERE queue_entry_id='second'")
                } else {
                    sql.execSQL("UPDATE queue_entry SET moment='$clip' WHERE queue_entry_id='first'")
                    sql.execSQL("UPDATE listening_event SET moment_range='$clip', moment_end='AUTO'")
                    sql.execSQL("INSERT INTO moment_playlist VALUES('profile','list','Name','SETS',45,1,0,1,1)")
                    sql.execSQL("""INSERT INTO moment_entry VALUES(
                        'profile','entry','list','track',NULL,'sha256:${"a".repeat(64)}',5000,15000,1,2,0,1,2)""")
                }
            }
            repeat(2) {
                val db = AutPlayDatabase.open(context, name)
                try {
                    db.useWriterConnection { connection ->
                        connection.usePrepared("PRAGMA user_version") {
                            assertTrue(it.step())
                            assertEquals(37L, it.getLong(0))
                        }
                        connection.usePrepared("PRAGMA foreign_key_check") { assertFalse(it.step()) }
                        connection.usePrepared("SELECT automatic, moment FROM queue_entry ORDER BY position") {
                            assertTrue(it.step())
                            assertEquals(0L, it.getLong(0))
                            if (voice) assertTrue(it.isNull(1)) else assertEquals(clip, it.getText(1))
                            assertTrue(it.step())
                            assertEquals(1L, it.getLong(0))
                            assertTrue(it.isNull(1))
                            assertFalse(it.step())
                        }
                        connection.usePrepared("SELECT played_ms, moment_range, moment_end FROM listening_event") {
                            assertTrue(it.step())
                            assertEquals(7700L, it.getLong(0))
                            if (voice) assertTrue(it.isNull(1) && it.isNull(2)) else {
                                assertEquals(clip, it.getText(1))
                                assertEquals("AUTO", it.getText(2))
                            }
                        }
                    }
                    val rules = db.artistExclusions().rules("profile")
                    val list = db.momentDao().playlist("profile", "list")
                    val entry = db.momentDao().entry("profile", "entry")
                    if (voice) {
                        assertEquals(DeviceArtistExclusion("profile", "artist", null, null, "Name", 7, true), rules.single())
                        assertNull(list)
                        assertNull(entry)
                    } else {
                        assertTrue(rules.isEmpty())
                        assertEquals(MomentPlaylist("profile", "list", "Name", "SETS", 45, 1), list)
                        assertEquals(5_000L, requireNotNull(entry).startMs)
                        assertEquals(15_000L, entry.endMs)
                        assertTrue(entry.dirty)
                    }
                    val source = if (voice) "exclusion-upload" else "upload:moments_v1"
                    assertEquals(14L, db.portableAccountDao().cursor("account", "profile", source)?.uploadedRevision)
                } finally {
                    db.close()
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
