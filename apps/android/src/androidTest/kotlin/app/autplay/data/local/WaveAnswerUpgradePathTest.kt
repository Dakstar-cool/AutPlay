package app.autplay.data.local

import androidx.room3.testing.MigrationTestHelper
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.recommendation.WaveAnswerTarget
import app.autplay.application.recommendation.matchesWaveTarget
import app.autplay.data.local.entity.WaveFit
import app.autplay.data.local.entity.WaveQuestionDisplayEntity
import app.autplay.data.local.entity.WaveQuestionEntity
import app.autplay.data.local.entity.WaveSuitabilityEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the registered production chain from each shipped or interim schema, twice offline. */
@RunWith(AndroidJUnit4::class)
class WaveAnswerUpgradePathTest {
    private val profile = "00000000-0000-4000-8000-000000000001"
    private val ref = "00000000-0000-4000-8000-000000000002"
    private val other = "00000000-0000-4000-8000-000000000003"
    private val recording = "01941111-1111-7abc-8111-111111111111"
    private val invalid = "invalid-uuid"
    private val event = "00000000-0000-4000-8000-000000000004"
    private val playlistChange = "00000000-0000-4000-8000-000000000005"
    private val analysis = """{"version":1,"weights":{"running":0.5}}"""

    @Test fun v28RecoversOnlyAttestedNamesAndCreatesNoChoices() = upgrade(28)
    @Test fun v29PreservesBothBinaryDecisionsWithoutInventingAnalysis() = upgrade(29)
    @Test fun v30PreservesBinaryDecisionsAndExistingAnalysis() = upgrade(30)
    @Test fun v31PreservesTheCurrentPromptAndLocalEventWithoutUploadingIt() = upgrade(31)
    @Test fun v32PreservesTheQuietQueueAndTheExistingOutboxBytes() = upgrade(32)

    @Test fun v32DoesNotInferADisplayFromAnUnseenOrReassignedSlot(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "wave-question-display-${System.nanoTime()}.db"
        val helper = MigrationTestHelper(
            instrumentation, context.getDatabasePath(name), BundledSQLiteDriver(), AutPlayDatabase::class,
        )
        try {
            helper.createDatabase(32).use { db ->
                for (id in listOf("seen", "unseen", "deleted", "changed", "foreign", "quiet", "unknown")) {
                    val owner = if (id == "foreign") "other" else id
                    db.execSQL("""INSERT INTO user_track_ref
                        (local_user_track_ref_id,resolution_status,sync_state,last_local_sequence,
                         created_at_ms,updated_at_ms,server_profile_id)
                        VALUES ('$id','UNRESOLVED','LOCAL_ONLY',0,1,1,'$owner')""")
                    db.execSQL("""INSERT INTO wave_question
                        (server_profile_id,queue_snapshot_id,eligible_queues,shown_count,answered_count,
                         queue_entry_id,local_user_track_ref_id,recording_key,theme,queue_position,shown_at_ms,dismissed)
                        VALUES ('$id','snapshot',4,2,0,'entry','$id','r:$id','running',8,1000,1)""")
                }
                db.execSQL("UPDATE user_track_ref SET deleted_at_ms=5 WHERE local_user_track_ref_id='deleted'")
                db.execSQL("UPDATE user_track_ref SET server_recording_id='$recording' WHERE local_user_track_ref_id='changed'")
                db.execSQL("UPDATE wave_question SET shown_at_ms=NULL, dismissed=0 WHERE server_profile_id='unseen'")
                db.execSQL("""UPDATE wave_question SET queue_entry_id=NULL, queue_position=NULL, shown_at_ms=NULL,
                    eligible_queues=5, dismissed=0 WHERE server_profile_id IN ('quiet','unknown')""")
                db.execSQL("UPDATE wave_question SET shown_count=0 WHERE server_profile_id='unknown'")
            }
            helper.runMigrationsAndValidate(33, listOf(AutPlayDatabase.MIGRATION_32_33)).use { db ->
                db.execSQL("PRAGMA foreign_keys=ON")
                fun displays() = db.prepare("""SELECT server_profile_id, recording_key
                    FROM wave_question_display ORDER BY server_profile_id""").use { rows ->
                    buildList { while (rows.step()) add(rows.getText(0) to rows.getText(1)) }
                }
                assertEquals(listOf("quiet" to "r:quiet", "seen" to "r:seen"), displays())
                // Removing the next candidate must not erase the last real display.
                db.execSQL("""INSERT INTO user_track_ref (local_user_track_ref_id,resolution_status,sync_state,
                    last_local_sequence,created_at_ms,updated_at_ms,server_profile_id)
                    VALUES ('next','UNRESOLVED','LOCAL_ONLY',0,1,1,'seen')""")
                db.execSQL("""UPDATE wave_question SET local_user_track_ref_id='next', recording_key='r:next',
                    shown_at_ms=NULL, dismissed=0 WHERE server_profile_id='seen'""")
                db.execSQL("DELETE FROM user_track_ref WHERE local_user_track_ref_id='next'")
                assertEquals(listOf("quiet" to "r:quiet", "seen" to "r:seen"), displays())
                db.execSQL("DELETE FROM user_track_ref WHERE local_user_track_ref_id='seen'")
                assertEquals(listOf("quiet" to "r:quiet"), displays())
                db.prepare("PRAGMA foreign_key_check").use { assertFalse(it.step()) }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun upgrade(version: Int): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "wave-answer-path-$version-${System.nanoTime()}.db"
        val helper = MigrationTestHelper(
            instrumentation, context.getDatabasePath(name), BundledSQLiteDriver(), AutPlayDatabase::class,
        )
        try {
            helper.createDatabase(version).use { seed(it, version) }
            // Opening through the app catches missing registrations as well as schema drift.
            repeat(2) {
                val db = AutPlayDatabase.open(context, name)
                try {
                    verify(db, version)
                } finally {
                    db.close()
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun seed(db: SQLiteConnection, version: Int) {
        for ((playlist, change) in listOf("manual" to playlistChange, "unknown" to invalid)) {
            db.execSQL("""INSERT INTO playlist
                (local_playlist_id,name,visibility,playlist_type,sync_state,last_local_sequence,
                 created_at_ms,updated_at_ms,server_profile_id)
                VALUES ('$playlist','Running','PRIVATE','MANUAL','LOCAL_ONLY',0,1,1,'legacy-unscoped')""")
            db.execSQL("""INSERT INTO local_mutation_outbox
                (local_change_id,event_type,schema_version,aggregate_type,aggregate_local_id,
                 payload_json,occurred_at_ms,materialization_state)
                VALUES ('$change','PLAYLIST_CREATED',1,'PLAYLIST','$playlist',
                        '{"name":"Running"}',1,'UNMATERIALIZED')""")
        }
        if (version >= 29) db.execSQL("UPDATE playlist SET owner_named=1 WHERE local_playlist_id='manual'")
        if (version >= 30) db.execSQL("UPDATE playlist SET wave_analysis_json='$analysis' WHERE local_playlist_id='manual'")

        for ((id, key) in listOf(ref to recording, other to invalid)) {
            db.execSQL("""INSERT INTO user_track_ref
                (local_user_track_ref_id,server_user_track_ref_id,server_recording_id,resolution_status,
                 raw_title,sync_state,last_local_sequence,created_at_ms,updated_at_ms,server_profile_id)
                VALUES ('$id','$id','$key','RESOLVED','Example','CLEAN',0,1,1,'$profile')""")
        }
        if (version in 29..30) {
            db.execSQL("""INSERT INTO wave_suitability
                (server_profile_id,local_user_track_ref_id,theme,fits)
                VALUES ('$profile','$ref','running',1),('$profile','$other','running',0)""")
        }
        if (version >= 31) {
            db.execSQL("""INSERT INTO wave_suitability
                (server_profile_id,local_user_track_ref_id,theme,choice,recording_key,event_id,
                 answered_at_ms,shown_at_ms,algorithm_version,queue_position)
                VALUES ('$profile','$ref','running','PARTIAL','s:$recording','$event',
                        2000,1000,'playlist-indirect-v1',8),
                       ('$profile','$ref','workout','UNSURE','s:$recording','$invalid',
                        3000,2500,'playlist-indirect-v1',10),
                       ('$profile','$other','running','NO',NULL,NULL,NULL,NULL,NULL,NULL)""")
            db.execSQL("""INSERT INTO wave_question
                (server_profile_id,queue_snapshot_id,eligible_queues,shown_count,answered_count,
                 queue_entry_id,local_user_track_ref_id,recording_key,theme,queue_position,shown_at_ms,dismissed)
                VALUES ('$profile','snapshot',4,2,1,'entry','$ref','s:$recording','running',8,1000,0)""")
        }
        if (version == 32) {
            db.execSQL("""UPDATE wave_question SET eligible_queues=5, queue_entry_id=NULL,
                queue_position=NULL, shown_at_ms=NULL WHERE server_profile_id='$profile'""")
            db.execSQL("""INSERT INTO wave_answer_queue
                (server_profile_id,owner_id,sona_id,binding_id,device_id,identity_epoch,session_family_id,
                server_recording_id,theme,session_id,session_generation,snapshot)
                VALUES ('$profile','owner','sona','binding','device',1,'family','$recording','running','session',1,X'0102')""")
        }
    }

    private suspend fun verify(db: AutPlayDatabase, version: Int) {
        val manual = requireNotNull(db.playlistDao().playlist("manual"))
        val unknown = requireNotNull(db.playlistDao().playlist("unknown"))
        assertTrue(manual.ownerNamed)
        assertFalse(unknown.ownerNamed)
        assertEquals(if (version >= 30) analysis else null, manual.waveAnalysisJson)
        assertNull(unknown.waveAnalysisJson)

        val library = db.libraryDao()
        val valid = requireNotNull(library.trackRef(ref))
        val malformed = requireNotNull(library.trackRef(other))
        assertTrue(valid.matchesWaveTarget(profile, WaveAnswerTarget(recording, "running")))
        assertEquals(invalid, malformed.serverRecordingId)
        assertFalse(malformed.matchesWaveTarget(profile, WaveAnswerTarget(invalid, "running")))
        val expected = when (version) {
            28 -> null
            29, 30 -> WaveSuitabilityEntity(profile, ref, "running", WaveFit.STRONG)
            else -> WaveSuitabilityEntity(profile, ref, "running", WaveFit.PARTIAL,
                "s:$recording", event, 2000, 1000, "playlist-indirect-v1", 8)
        }
        assertEquals(expected, library.waveAnswer(profile, ref, "running"))
        val negative = if (version == 28) null else WaveSuitabilityEntity(profile, other, "running", WaveFit.NO)
        assertEquals(negative, library.waveAnswer(profile, other, "running"))
        val unverified = if (version >= 31) WaveSuitabilityEntity(profile, ref, "workout", WaveFit.UNSURE,
            "s:$recording", invalid, 3000, 2500, "playlist-indirect-v1", 10) else null
        assertEquals(unverified, library.waveAnswer(profile, ref, "workout"))
        val prompt = when (version) {
            31 -> WaveQuestionEntity(profile, "snapshot", 4, 2, 1, "entry", ref, "s:$recording", "running", 8, 1000)
            32 -> WaveQuestionEntity(profile, "snapshot", 5, 2, 1, null, ref, "s:$recording", "running", null)
            else -> null
        }
        assertEquals(prompt, library.waveQuestion(profile))
        val marker = if (version >= 31) WaveQuestionDisplayEntity(profile, ref, "s:$recording") else null
        assertEquals(marker, library.waveQuestionDisplay(profile))
        db.useWriterConnection { connection ->
            connection.usePrepared("PRAGMA user_version") {
                assertTrue(it.step())
                assertEquals(36L, it.getLong(0))
            }
            connection.usePrepared("PRAGMA foreign_key_check") { assertFalse(it.step()) }
            for ((table, count) in mapOf(
                "wave_suitability" to when (version) { 28 -> 0L; 31, 32 -> 3L; else -> 2L },
                "wave_question" to if (version >= 31) 1L else 0L,
                "wave_question_display" to if (version >= 31) 1L else 0L,
                "wave_answer_queue" to if (version == 32) 1L else 0L,
                "local_mutation_outbox" to 2L,
                "offline_journal_event" to 0L,
                "portable_account_record" to 0L,
            )) {
                connection.usePrepared("SELECT count(*) FROM $table") {
                    assertTrue(it.step())
                    assertEquals(table, count, it.getLong(0))
                }
            }
            if (version == 32) {
                connection.usePrepared("SELECT hex(snapshot) FROM wave_answer_queue") {
                    assertTrue(it.step())
                    assertEquals("0102", it.getText(0))
                }
            }
        }
    }
}
