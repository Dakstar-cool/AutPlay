package app.autplay.data.local

import androidx.room3.testing.MigrationTestHelper
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.recommendation.OfflineRecommendationRepository
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WaveAnswerQueueTest {
    private fun id(n: Long) = UUID(1, n).toString()

    private val first = WaveAnswerQueueEntity(
        id(1), id(2), id(3), id(4), id(5), 1, id(6), id(7), "running", id(8), 0,
        byteArrayOf(0, -1, 42),
    )

    private suspend fun WaveAnswerQueueDao.lookup(row: WaveAnswerQueueEntity) = find(
        row.profileId, row.ownerId, row.sonaId, row.bindingId, row.deviceId, row.identityEpoch,
        row.sessionFamilyId, row.serverRecordingId, row.theme,
    )

    private fun SQLiteConnection.number(sql: String): Long = prepare(sql).use { row ->
        check(row.step())
        row.getLong(0)
    }

    @Test
    fun migrationLeavesLocalChoicesIntactAndCreatesNoRemoteEvents(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "wave-answer-upgrade-${System.nanoTime()}.db"
        val helper = MigrationTestHelper(
            instrumentation, context.getDatabasePath(name), BundledSQLiteDriver(), AutPlayDatabase::class,
        )
        try {
            helper.createDatabase(31).use { db ->
                db.execSQL("""INSERT INTO user_track_ref (local_user_track_ref_id, resolution_status,
                    raw_title, raw_artist, sync_state, last_local_sequence, created_at_ms, updated_at_ms,
                    server_profile_id) VALUES ('${id(9)}','UNRESOLVED','QA','QA','LOCAL_ONLY',0,1,1,'${first.profileId}')""")
                db.execSQL("""INSERT INTO wave_suitability
                    (server_profile_id, local_user_track_ref_id, theme, choice, recording_key,
                     event_id, answered_at_ms, shown_at_ms, algorithm_version, queue_position)
                    VALUES ('${first.profileId}','${id(9)}','running','NO',NULL,NULL,NULL,NULL,NULL,NULL),
                    ('${first.profileId}','${id(9)}','workout','STRONG','${id(7)}',
                     '${id(10)}',2000,1000,'playlist-indirect-v1',8)""")
            }
            helper.runMigrationsAndValidate(32, listOf(AutPlayDatabase.MIGRATION_31_32)).use { db ->
                assertEquals(2L, db.number("SELECT count(*) FROM wave_suitability"))
                assertEquals(1L, db.number("""SELECT count(*) FROM wave_suitability WHERE theme='running'
                    AND choice='NO' AND event_id IS NULL AND answered_at_ms IS NULL"""))
                assertEquals(1L, db.number("""SELECT count(*) FROM wave_suitability WHERE theme='workout'
                    AND choice='STRONG' AND event_id='${id(10)}' AND recording_key='${id(7)}'
                    AND shown_at_ms=1000 AND answered_at_ms=2000 AND queue_position=8"""))
                assertEquals(1L, db.number("""SELECT count(*) FROM pragma_index_list('wave_answer_queue')
                    WHERE name='index_wave_answer_queue_owner_id'"""))
                assertEquals(0L, db.number("SELECT count(*) FROM wave_answer_queue"))
            }
            val database = AutPlayDatabase.open(context, name)
            try {
                assertTrue(database.waveAnswerQueueDao().insert(first) > 0L)
            } finally {
                database.close()
            }
            val reopened = AutPlayDatabase.open(context, name)
            try {
                val row = requireNotNull(reopened.waveAnswerQueueDao().lookup(first))
                assertArrayEquals(first.snapshot, row.snapshot)
                assertEquals("WaveAnswerQueueEntity(<redacted>)", row.toString())
                reopened.useWriterConnection { connection ->
                    for (table in listOf("local_mutation_outbox", "offline_journal_event", "portable_account_record")) {
                        connection.usePrepared("SELECT count(*) FROM $table") { result ->
                            check(result.step())
                            assertEquals(0L, result.getLong(0))
                        }
                    }
                }
            } finally {
                reopened.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun eligibleAliasesRespectPersonalVetoAndExcludeDeletedAndForeignTracks(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "wave-answer-aliases-${System.nanoTime()}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            val dao = db.waveAnswerQueueDao()
            val track = UserTrackRefEntity(
                localUserTrackRefId = id(20), serverUserTrackRefId = null, localRecordingId = null,
                serverRecordingId = first.serverRecordingId, resolutionStatus = "RESOLVED",
                rawTitle = "QA", rawArtist = "QA", rawAlbum = null, rawDurationMs = null,
                resolutionConfidence = null, syncState = "LOCAL_ONLY", serverRowVersion = null,
                lastLocalSequence = 0, createdAtMs = 1, updatedAtMs = 1, deletedAtMs = null,
                serverProfileId = first.profileId,
            )
            val tracksByRef = listOf(
                track.copy(localUserTrackRefId = id(21)),
                track.copy(localUserTrackRefId = id(22), deletedAtMs = 2),
                track.copy(localUserTrackRefId = id(23), serverProfileId = id(24)),
                track.copy(localUserTrackRefId = id(25), serverRecordingId = id(26)),
                track,
            )
            db.libraryDao().upsertTrackRefs(tracksByRef + track.copy(localUserTrackRefId = id(27)))
            // The final reference has no corresponding library entry.
            db.libraryDao().upsertEntries(tracksByRef.mapIndexed { index, ref ->
                LibraryEntryEntity(id(30L + index), null, ref.localUserTrackRefId, 1,
                    "IMPORT", "LOCAL", "LOCAL_ONLY", null, 0, null, 1, ref.serverProfileId)
            })
            suspend fun tracks(profile: String) =
                dao.tracks(profile, first.serverRecordingId).map { it.localUserTrackRefId }
            assertEquals(listOf(id(20), id(21)), tracks(first.profileId))
            val dislike = UserTrackPreferenceEntity(
                id(21), "DISLIKED", null, false, "LOCAL_ONLY", 1, 2, first.profileId,
            )
            db.libraryDao().upsertPreference(dislike)
            assertTrue(tracks(first.profileId).isEmpty())
            db.libraryDao().upsertPreference(dislike.copy(preference = "LIKED", excludedFromTaste = true))
            assertTrue(tracks(first.profileId).isEmpty())
            assertEquals(listOf(id(23)), tracks(id(24)))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun staleRepliesCannotOverwriteAnEditOrCrossSessionAndOwnerBoundaries(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "wave-answer-cas-${System.nanoTime()}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            val dao = db.waveAnswerQueueDao()
            val edit = first.copy(snapshot = byteArrayOf(1))
            val rotated = edit.copy(sessionId = id(10), sessionGeneration = 1, snapshot = byteArrayOf(2))
            assertTrue(dao.insert(first) > 0L)
            assertEquals(-1L, dao.insert(rotated))
            assertTrue(dao.replace(first, edit))
            assertFalse(dao.replace(first, rotated))
            assertFalse(dao.replace(edit, rotated.copy(sessionGeneration = 2)))
            assertFalse(dao.replace(edit, rotated.copy(sessionId = edit.sessionId)))
            assertFalse(dao.replace(edit, rotated.copy(sessionGeneration = 0)))
            assertTrue(dao.replace(edit, rotated))
            assertFalse(dao.replace(rotated, edit))
            assertFalse(dao.replace(edit.copy(snapshot = rotated.snapshot), first))
            val current = requireNotNull(dao.lookup(first))
            assertEquals(rotated.sessionId, current.sessionId)
            assertEquals(rotated.sessionGeneration, current.sessionGeneration)
            assertArrayEquals(rotated.snapshot, current.snapshot)

            val alias = rotated.copy(profileId = id(11))
            val other = alias.copy(ownerId = id(12))
            for (foreign in listOf(
                alias, rotated.copy(ownerId = id(13)), rotated.copy(sonaId = id(14)),
                rotated.copy(bindingId = id(15)), rotated.copy(deviceId = id(16)),
                rotated.copy(identityEpoch = 2), rotated.copy(sessionFamilyId = id(17)),
                rotated.copy(serverRecordingId = id(18)), rotated.copy(theme = "workout"),
            )) {
                assertNull(dao.lookup(foreign))
                assertFalse(dao.replace(rotated, foreign))
            }
            assertTrue(dao.insert(alias) > 0L)
            assertTrue(dao.insert(other) > 0L)
            assertEquals(1, dao.listForBinding(
                rotated.profileId, rotated.ownerId, rotated.sonaId, rotated.bindingId, rotated.deviceId,
                rotated.identityEpoch, rotated.sessionFamilyId,
            ).size)
            OfflineRecommendationRepository(db).purgeLocalRecommendationContext(first.profileId)
            assertNull(dao.lookup(first))
            assertFalse(dao.replace(rotated, rotated.copy(snapshot = byteArrayOf(3))))
            assertArrayEquals(alias.snapshot, requireNotNull(dao.lookup(alias)).snapshot)
            assertEquals(1, dao.clearOwner(first.ownerId))
            assertNull(dao.lookup(alias))
            assertArrayEquals(other.snapshot, requireNotNull(dao.lookup(other)).snapshot)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
