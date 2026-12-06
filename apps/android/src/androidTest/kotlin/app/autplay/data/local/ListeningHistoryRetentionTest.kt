package app.autplay.data.local

import androidx.room3.testing.MigrationTestHelper
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.history.HistoryRepository
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.portableaccount.PortableAccountDataRepository
import app.autplay.application.statistics.PortableAccountStatisticsRepository
import app.autplay.application.statistics.ProfileStatisticsRepository
import app.autplay.data.local.entity.ListeningEventEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.LocalId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ListeningHistoryRetentionTest {
    @Test fun freshDatabaseRetainsOneHundredAndCanAdoptCompactedStandaloneListens() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "fresh-history-retention-${System.nanoTime()}.db"
        val database = AutPlayDatabase.open(context, name)
        try {
            database.libraryDao().upsertTrackRefs(listOf(UserTrackRefEntity(firstTrack, null, null, null,
                "UNRESOLVED", "Song", "Artist", null, 10_000, null, "LOCAL_ONLY", null, 0, 1, 1, null)))
            val writer = LibraryVerticalSliceRepository(database)
            val ids = List(105) { LocalId.random() }
            ids.forEachIndexed { index, id ->
                writer.recordListening(null, id, LocalId(firstTrack), 1_000, 10_000, false, "ORGANIC", now = index + 10L)
            }
            writer.recordListening(null, ids.first(), LocalId(firstTrack), 1_000, 10_000, false, "ORGANIC", now = 120)
            assertEquals(100, HistoryRepository(database).loadPage(null, pageSize = 100).items.size)
            assertEquals(105L, ProfileStatisticsRepository(database).refresh(null).topTracks.single().playSessionCount)

            val portable = PortableAccountDataRepository(database)
            portable.persistOwnership(account, null)
            val scope = portable.scopes(account).single()
            while (!portable.capturePage(account, account, scope, "LISTENING")) { }
            val statistics = PortableAccountStatisticsRepository(database).refresh(account, null, null)
            assertEquals(105_000L, statistics.listenedMs)
            assertEquals(105L, statistics.topTracks.single().playSessionCount)
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
        Unit
    }

    @Test fun migrationAndLaterEvictionPreserveCountsDurationAndPortableCapture() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val databaseName = "history-retention-${System.nanoTime()}.db"
        val helper = MigrationTestHelper(instrumentation, context.getDatabasePath(databaseName),
            BundledSQLiteDriver(), AutPlayDatabase::class)
        try {
            helper.createDatabase(21).use { connection ->
                seedTrack(connection, firstTrack, "Short listens", "Artist A", "Rock")
                seedTrack(connection, secondTrack, "Long listens", "Artist B", "Ambient")
                seedTrack(connection, thirdTrack, "Other track", "Artist C", "Jazz")
                connection.execSQL("INSERT INTO portable_account_scope(profile_id, account_id) VALUES('legacy-unscoped', '$account')")
                connection.execSQL("""
                    WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<140)
                    INSERT INTO listening_event (listening_event_id, local_user_track_ref_id, started_at_ms, played_ms,
                        event_origin, context, explicit_feedback, excluded_from_taste, sync_state, created_at_ms, server_profile_id)
                    SELECT printf('10000000-0000-4000-8000-%012d', i),
                        CASE WHEN i<=65 THEN '$firstTrack' WHEN i<=105 THEN '$secondTrack' ELSE '$thirdTrack' END,
                        i, CASE WHEN i<=65 THEN 1000 WHEN i<=105 THEN 5000 ELSE 2500 END,
                        'ORGANIC', 'GENERAL', 'NONE', 0, 'LOCAL_ONLY', i, 'legacy-unscoped'
                    FROM n
                """.trimIndent())
            }
            helper.runMigrationsAndValidate(22, listOf(AutPlayDatabase.MIGRATION_21_22)).use { connection ->
                assertEquals(100L, connection.number("SELECT count(*) FROM listening_event"))
                assertEquals(40L, connection.number("SELECT play_session_count FROM listening_track_totals"))
            }
            val database = AutPlayDatabase.open(context, databaseName)
            try {
                val local = ProfileStatisticsRepository(database)
                val before = local.refresh(null)
                assertTrue(before.byPlayCount)
                assertEquals(352_500L, before.listenedMs)
                assertEquals(listOf(65L, 40L, 35L), before.topTracks.map { it.playSessionCount })
                assertEquals(65L, database.catalogProjectionDao().trackListenCounts("legacy-unscoped", listOf(firstTrack))
                    .single().plays.toLong())
                assertEquals(listOf("Rock", "Ambient", "Jazz"), before.topGenres.map { it.genre })
                assertEquals("Artist A", before.topArtists.first().artistName)

                val late = ListeningEventEntity("10000000-0000-4000-8000-000000000141", firstTrack, null, 2, 1_000,
                    null, null, "ORGANIC", "GENERAL", null, "NONE", false, "LOCAL_ONLY", 141)
                database.historyDao().insert(late)
                assertEquals(100, HistoryRepository(database).loadPage(null, pageSize = 100).items.size)
                assertEquals(353_500L, local.refresh(null).listenedMs)
                assertEquals(66L, local.refresh(null).topTracks.first().playSessionCount)

                val data = PortableAccountDataRepository(database)
                val scope = data.scopes(account).single()
                while (!data.capturePage(account, account, scope, "LISTENING")) { }
                val cached = PortableAccountStatisticsRepository(database).refresh(account, null, null)
                assertEquals(353_500L, cached.listenedMs)
                assertEquals(66L, cached.topTracks.first().playSessionCount)
                assertEquals(66L, cached.topGenres.first().playSessionCount)
                val history = HistoryRepository(database)
                val accountPage = history.loadPage(null, pageSize = 100, accountId = account)
                assertEquals(100, accountPage.items.size)
                assertEquals(null, accountPage.nextCursor)
                assertTrue(database.portableAccountDao().localListeningPage("legacy-unscoped", 0, "", 200)
                    .none { it.startedAtMs <= 40 })
            } finally {
                database.close()
            }
        } finally {
            context.deleteDatabase(databaseName)
        }
        Unit
    }

    @Test fun migratedBoundProfileCanEvictMoreThanOneListenWithoutCrashing() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "bound-history-retention-${System.nanoTime()}.db"
        val helper = MigrationTestHelper(instrumentation, context.getDatabasePath(name),
            BundledSQLiteDriver(), AutPlayDatabase::class)
        val profile = "90000000-0000-4000-8000-000000000001"
        val firstEvent = "10000000-0000-4000-8000-000000000001"
        val secondEvent = "10000000-0000-4000-8000-000000000002"
        fun addListens(connection: SQLiteConnection, start: Int, end: Int) {
            connection.execSQL("""
                WITH RECURSIVE n(i) AS (VALUES($start) UNION ALL SELECT i+1 FROM n WHERE i<$end)
                INSERT OR ABORT INTO listening_event (listening_event_id, local_user_track_ref_id, started_at_ms,
                    played_ms, event_origin, context, explicit_feedback, excluded_from_taste, sync_state,
                    created_at_ms, server_profile_id)
                SELECT printf('10000000-0000-4000-8000-%012d', i), '$firstTrack', i,
                    1000, 'ORGANIC', 'GENERAL', 'NONE', 0, 'DIRTY', i, '$profile' FROM n
            """.trimIndent())
        }
        try {
            helper.createDatabase(22).use { connection ->
                seedTrack(connection, firstTrack, "Song", "Artist", "Rock")
                addListens(connection, 1, 100)
                connection.execSQL("INSERT INTO portable_account_scope(profile_id, account_id) VALUES('$profile', '$account')")
                connection.execSQL("""
                    INSERT INTO portable_listening_pending (server_profile_id, listening_event_id, local_user_track_ref_id,
                        started_at_ms, played_ms, excluded_from_taste, event_origin, context, created_at_ms)
                    VALUES ('$profile', '$firstEvent', '$firstTrack', 1, 1000, 0, 'ORGANIC', 'GENERAL', 1)
                """.trimIndent())
                connection.execSQL("""
                    INSERT INTO applied_server_event VALUES ('$profile', 'existing-local-marker', 0, 1),
                        ('$profile', '$firstEvent', 19, 1)
                """.trimIndent())
                connection.execSQL("""
                    CREATE TRIGGER listening_history_after_insert AFTER INSERT ON listening_event
                    BEGIN SELECT RAISE(ABORT, 'stale retention trigger'); END
                """.trimIndent())
            }
            helper.runMigrationsAndValidate(23, listOf(AutPlayDatabase.MIGRATION_22_23)).use { connection ->
                addListens(connection, 101, 103)
                assertEquals(100L, connection.number("SELECT count(*) FROM listening_event"))
                assertEquals(3L, connection.number("SELECT play_session_count FROM listening_track_totals"))
                assertEquals(3L, connection.number("SELECT count(*) FROM portable_listening_pending"))
                assertEquals(3L, connection.number("SELECT count(*) FROM applied_server_event WHERE server_sequence IS NULL"))
                assertEquals(1L, connection.number("SELECT count(*) FROM applied_server_event WHERE server_event_id = '$secondEvent'"))
                assertEquals(19L, connection.number("SELECT server_sequence FROM applied_server_event WHERE server_event_id = '$firstEvent'"))
            }
        } finally {
            context.deleteDatabase(name)
        }
        Unit
    }

    private fun seedTrack(connection: SQLiteConnection, track: String, title: String, artist: String, genre: String) {
        connection.execSQL("""
            INSERT INTO user_track_ref (local_user_track_ref_id,resolution_status,raw_title,raw_artist,sync_state,
                last_local_sequence,created_at_ms,updated_at_ms,server_profile_id)
            VALUES ('$track','UNRESOLVED','$title','$artist','LOCAL_ONLY',0,1,1,'legacy-unscoped')
        """.trimIndent())
        connection.execSQL("""
            INSERT INTO track_metadata_projection (server_profile_id,local_user_track_ref_id,revision,payload_json,updated_at_ms)
            VALUES ('legacy-unscoped','$track',1,'{"revision":1,"state":"LOCAL","fields":{"genres":["$genre"]}}',1)
        """.trimIndent())
    }

    private fun SQLiteConnection.number(sql: String): Long = prepare(sql).use { statement ->
        check(statement.step())
        statement.getLong(0)
    }

    private companion object {
        const val account = "40000000-0000-4000-8000-000000000001"
        const val firstTrack = "20000000-0000-4000-8000-000000000001"
        const val secondTrack = "20000000-0000-4000-8000-000000000002"
        const val thirdTrack = "20000000-0000-4000-8000-000000000003"
    }
}
