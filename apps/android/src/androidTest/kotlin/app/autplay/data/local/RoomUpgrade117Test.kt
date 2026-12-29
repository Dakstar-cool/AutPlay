package app.autplay.data.local

import androidx.room3.testing.MigrationTestHelper
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.MessageDigest
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomUpgrade117Test {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "upgrade-117-${System.nanoTime()}.db"
    private val helper = MigrationTestHelper(
        instrumentation, context.getDatabasePath(name), BundledSQLiteDriver(), AutPlayDatabase::class,
    )

    @Test
    fun populated116DatabaseSurvivesProductionUpgradeAndReopen(): Unit = runBlocking {
        val recent = Instant.now()
        val completed = PortableAccountCursorEntity(
            "account", "profile", "remote:history", recent.toString(), "last", complete = true,
        )
        try {
            helper.createDatabase(24).use { db ->
                seedPlayback(db)
                seedLibrary(db)
                seedSync(db, recent)
                // Callback triggers are not included in exported Room schemas.
                installHistoryRetention(db, retainRecommendations = false)
            }

            // Exercise the migration list registered by the app, including the first open offline.
            val first = AutPlayDatabase.open(context, name)
            try {
                assertPreserved(first)
                val portable = first.portableAccountDao()
                val cursor = requireNotNull(portable.cursor("account", "profile", "remote:history"))
                assertFalse(cursor.complete)
                assertEquals("00000000-0000-0000-0000-000000000000", cursor.cursorId)
                val age = recent.epochSecond - Instant.parse(cursor.cursorTime).epochSecond
                assertTrue(age in 30L * 86400..32L * 86400)
                portable.putCursor(completed)
            } finally {
                first.close()
            }

            val reopened = AutPlayDatabase.open(context, name)
            try {
                assertPreserved(reopened)
                assertEquals(completed, reopened.portableAccountDao().cursor("account", "profile", "remote:history"))
            } finally {
                reopened.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun v26To27AddsNoInferredWaveMetadataToLiveSessionOrOldHistory(): Unit = runBlocking {
        try {
            helper.createDatabase(26).use { db ->
                seedPlayback(db)
                db.execSQL("""INSERT INTO user_track_preference
                    VALUES ('track','LIKED',NULL,0,'CLEAN',1,456,'profile',123)""")
            }
            helper.runMigrationsAndValidate(27, listOf(AutPlayDatabase.MIGRATION_26_27)).use { db ->
                db.prepare("""SELECT current_position_ms, active_wave_metadata_revision, liked_at_ms,
                    wave_activity_id, wave_session_id, wave_metadata_revision, wave_end_reason
                    FROM queue_snapshot JOIN queue_entry ON current_entry_id=queue_entry_id
                    JOIN listening_event USING (local_user_track_ref_id)
                    JOIN user_track_preference USING (local_user_track_ref_id)""").use { row ->
                    assertTrue(row.step())
                    assertEquals(5432L, row.getLong(0))
                    assertTrue(row.isNull(1))
                    assertEquals(123L, row.getLong(2))
                    for (column in 3..6) assertTrue(row.isNull(column))
                    assertFalse(row.step())
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun v36To37PreservesTheQueueWithoutInferringChipPaths(): Unit = runBlocking {
        try {
            helper.createDatabase(36).use { db ->
                seedPlayback(db)
                db.execSQL("UPDATE queue_entry SET automatic = 1 WHERE queue_entry_id = 'current'")
            }
            helper.runMigrationsAndValidate(37, listOf(AutPlayDatabase.MIGRATION_36_37)).use { db ->
                db.prepare("SELECT queue_entry_id, wave_path FROM queue_entry ORDER BY position").use { row ->
                    for (id in listOf("previous", "current")) {
                        assertTrue(row.step())
                        assertEquals(id, row.getText(0))
                        assertTrue(row.isNull(1))
                    }
                    assertFalse(row.step())
                }
                db.execSQL("UPDATE queue_entry SET wave_path = 'running' WHERE queue_entry_id = 'current'")
            }
            val reopened = AutPlayDatabase.open(context, name)
            try {
                val active = requireNotNull(reopened.queueDao().activeSnapshotOnce())
                assertEquals("current", active.currentEntryId)
                assertEquals(5432L, active.currentPositionMs)
                val entries = reopened.queueDao().entries(active.queueSnapshotId, 3)
                assertEquals(listOf(false, true), entries.map { it.automatic })
                assertEquals(listOf(null, "running"), entries.map { it.wavePath })
            } finally {
                reopened.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun seedPlayback(db: SQLiteConnection) {
        db.execSQL("""INSERT INTO user_track_ref (local_user_track_ref_id,resolution_status,raw_title,
            sync_state,last_local_sequence,created_at_ms,updated_at_ms,server_profile_id)
            VALUES ('track','FUTURE_STATUS','Horizon','CLEAN',3,1,2,'profile')""")
        db.execSQL("""INSERT INTO queue_snapshot (queue_snapshot_id,queue_type,current_entry_id,
            current_position_ms,shuffle_mode,repeat_mode,is_active,active_slot,created_at_ms,updated_at_ms,
            server_profile_id,active_listening_event_id,active_session_started_at_ms,active_session_start_position_ms,
            active_session_observed_played_ms,active_listen_excluded_from_taste,room_return_snapshot_id,room_return_autoplay)
            VALUES ('queue','WAVE','current',5432,'OFF','OFF',1,'ACTIVE',1,2,'profile','live',1000,0,5321,1,'return',1)""")
        db.execSQL("""INSERT INTO queue_entry (queue_entry_id,queue_snapshot_id,local_user_track_ref_id,
            position,source_origin,source_audio_policy,created_at_ms)
            VALUES ('current','queue','track',1,'WAVE','LOCAL_FIRST',2),
                   ('previous','queue','track',0,'WAVE','LOCAL_FIRST',1)""")
        db.execSQL("""INSERT INTO listening_event (listening_event_id,local_user_track_ref_id,started_at_ms,
            played_ms,event_origin,context,explicit_feedback,excluded_from_taste,sync_state,created_at_ms,server_profile_id)
            VALUES ('past','track',10,500,'WAVE','GENERAL','NONE',1,'CLEAN',510,'profile')""")
    }

    private fun seedLibrary(db: SQLiteConnection) {
        db.execSQL("""INSERT INTO library_entry (local_library_entry_id,local_user_track_ref_id,added_at_ms,source,
            availability_status,sync_state,last_local_sequence,updated_at_ms,server_profile_id)
            VALUES ('entry','track',1,'LOCAL','AVAILABLE','CLEAN',2,2,'profile')""")
        db.execSQL("INSERT INTO user_track_preference VALUES ('track','LIKED',5,0,'DIRTY',7,123,'profile')")
        db.execSQL("""INSERT INTO local_audio_state (local_audio_state_id,local_user_track_ref_id,content_uri,
            persisted_uri_permission,status,storage_class,created_at_ms,updated_at_ms)
            VALUES ('audio','track','content://app.autplay.test/42',1,'AVAILABLE','USER_DOWNLOAD',1,2)""")
        db.execSQL("""INSERT INTO playlist (local_playlist_id,name,visibility,playlist_type,sync_state,
            last_local_sequence,created_at_ms,updated_at_ms,server_profile_id)
            VALUES ('list','Mix','PRIVATE','MANUAL','CLEAN',1,1,2,'profile')""")
        db.execSQL("""INSERT INTO playlist_entry (local_playlist_entry_id,local_playlist_id,local_user_track_ref_id,
            position_key,active_position_key,added_at_ms,sync_state,last_local_sequence,server_profile_id)
            VALUES ('second','list','track','z','z',1,'CLEAN',2,'profile'),
                   ('first','list','track','a','a',2,'CLEAN',3,'profile')""")
        db.execSQL("INSERT INTO track_search_content(local_user_track_ref_id,title) VALUES ('track','Horizon')")
        db.execSQL("INSERT INTO track_search_fts(track_search_fts) VALUES ('rebuild')")
        db.execSQL("""INSERT INTO recommendation_pack VALUES
            ('pack','profile','user',1,'model',1,'FUTURE_ENCODING',X'00FF7F',
                X'CB6DC5BD1968E27D552FD0332443DB15E05FE7517CB9DB8B446A60A747D03818',1,100)""")
    }

    private fun seedSync(db: SQLiteConnection, recent: Instant) {
        db.execSQL("INSERT INTO journal_lineage VALUES ('line','user','device','epoch',8,1)")
        db.execSQL("""INSERT INTO offline_journal_event (event_id,journal_lineage_id,idempotency_key,user_id,device_id,
            server_profile_id,device_sequence,event_type,schema_version,aggregate_type,aggregate_local_id,payload_json,
            request_hash,occurred_at_ms,state,attempt_count)
            VALUES ('event','line','event','user','device','profile',7,'USER_TRACK_PREFERENCE_SET',1,
                'USER_TRACK_PREFERENCE','track','{"preference":"LIKED"}',
                X'000102030405060708090A0B0C0D0E0F101112131415161718191A1B1C1D1E1F',123,'PENDING',1)""")
        db.execSQL("""INSERT INTO local_mutation_outbox VALUES
            ('edit','FUTURE_EVENT',99,'FUTURE_TYPE','other','{"keep":true}',1,'UNMATERIALIZED',NULL,NULL)""")
        db.execSQL("INSERT INTO tombstone VALUES ('dead','profile','PLAYLIST','old','deleted','removal',3,123456,0)")
        db.execSQL("INSERT INTO portable_account_scope VALUES ('profile','account',0)")
        db.execSQL("""INSERT INTO portable_listening_pending VALUES
            ('profile','pending','track',1,5,700,1,'WAVE','GENERAL',6)""")
        db.execSQL("""INSERT INTO portable_account_record VALUES
            ('account','archived','LISTENING','{"version":1,"extra":42}','old-hash',9)""")
        db.execSQL("INSERT INTO portable_listening_alias VALUES ('account','alias','archived')")
        db.execSQL("""INSERT INTO portable_account_cursor VALUES
            ('account','profile','remote:history','$recent','last',0,1),
            ('account','profile','remote:records','2020-01-01T00:00:00Z','older',0,0),
            ('account','profile','upload','$recent','ack',9,1)""")
    }

    private suspend fun assertPreserved(db: AutPlayDatabase) {
        db.useWriterConnection { connection ->
            connection.usePrepared("PRAGMA foreign_keys") { row ->
                assertTrue(row.step())
                assertEquals(1L, row.getLong(0))
            }
            connection.usePrepared("PRAGMA foreign_key_check") { row -> assertFalse(row.step()) }
        }
        assertEquals("FUTURE_STATUS", db.libraryDao().trackRef("track")?.resolutionStatus)
        assertEquals("track", db.libraryDao().entry("entry")?.localUserTrackRefId)
        val like = requireNotNull(db.libraryDao().preference("track"))
        assertEquals("LIKED", like.preference)
        assertEquals("DIRTY", like.syncState)
        assertEquals(7L, like.lastLocalSequence)
        assertNull(like.likedAtMs)
        assertEquals("content://app.autplay.test/42", db.localAudioDao().state("audio")?.contentUri)
        val playlist = db.playlistDao().activeEntryList("list", 3)
        assertEquals(listOf("first", "second"), playlist.map { it.localPlaylistEntryId })
        assertTrue(playlist.all { it.localUserTrackRefId == "track" })
        assertEquals(listOf("track"), db.searchDao().searchForProfile("Horizon", "profile", 3))
        assertTrue(db.searchDao().searchForProfile("Horizon", "other", 3).isEmpty())
        val pack = requireNotNull(db.recommendationPackDao().pack("pack", "profile", "user"))
        assertArrayEquals(byteArrayOf(0, -1, 127), pack.payload)
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(pack.payload), pack.payloadSha256)

        val active = requireNotNull(db.queueDao().activeSnapshotOnce())
        val entries = db.queueDao().entries(active.queueSnapshotId, 3)
        assertEquals(listOf("previous", "current"), entries.map { it.queueEntryId })
        assertEquals("current", active.currentEntryId)
        assertEquals(5432L, active.currentPositionMs)
        assertEquals("live", active.activeListeningEventId)
        assertEquals(5321L, active.activeSessionObservedPlayedMs)
        assertTrue(active.activeListenExcludedFromTaste)
        assertFalse(active.sessionExcludedFromTaste)
        assertEquals("return", active.roomReturnSnapshotId)
        assertTrue(active.roomReturnAutoplay)
        assertNull(active.activeWaveMetadataRevision)
        val past = requireNotNull(db.historyDao().event("profile", "past"))
        assertTrue(past.excludedFromTaste)
        assertNull(past.waveActivityId)
        assertNull(past.waveEndReason)
        assertSyncPreserved(db)
    }

    private suspend fun assertSyncPreserved(db: AutPlayDatabase) {
        val journal = db.journalDao()
        val event = requireNotNull(journal.event("event"))
        assertEquals("PENDING", event.state)
        assertEquals("profile", event.serverProfileId)
        assertEquals(7L, event.deviceSequence)
        assertEquals(8L, journal.lineageById(event.journalLineageId)?.nextDeviceSequence)
        assertEquals("""{"preference":"LIKED"}""", event.payloadJson)
        assertArrayEquals(ByteArray(32) { it.toByte() }, event.requestHash)
        val edit = requireNotNull(journal.outbox("edit"))
        assertEquals("UNMATERIALIZED", edit.materializationState)
        assertEquals("FUTURE_EVENT", edit.eventType)
        assertEquals("""{"keep":true}""", edit.payloadJson)
        assertEquals("removal", db.syncDao().tombstoneByServerId("profile", "PLAYLIST", "deleted")?.deletedByEventId)

        val portable = db.portableAccountDao()
        val pending = portable.localListeningPage("profile", 0, "", 3).single { it.eventId == "pending" }
        assertEquals(5L, pending.playedMs)
        assertTrue(pending.excluded)
        assertNull(pending.waveActivityId)
        val archived = portable.listeningMatches("account", listOf("alias")).single()
        assertEquals("archived", archived.recordId)
        assertEquals("""{"version":1,"extra":42}""", archived.documentJson)
        assertNull(archived.waveStartedAtMs)
        val old = requireNotNull(portable.cursor("account", "profile", "remote:records"))
        assertEquals("2020-01-01T00:00:00Z", old.cursorTime)
        assertEquals("older", old.cursorId)
        assertEquals(9L, portable.cursor("account", "profile", "upload")?.uploadedRevision)
    }
}
