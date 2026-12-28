package app.autplay.data.local

import androidx.room3.testing.MigrationTestHelper
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.history.HistoryRepository
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.portableaccount.PortableAccountDataRepository
import app.autplay.application.recommendation.selectSongRefs
import app.autplay.application.recommendation.variationSkips
import app.autplay.application.statistics.PortableAccountStatisticsRepository
import app.autplay.application.statistics.ProfileStatisticsRepository
import app.autplay.data.local.entity.JournalLineageEntity
import app.autplay.data.local.entity.ListeningEventEntity
import app.autplay.data.local.entity.SyncCursorEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.LocalId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ListeningHistoryRetentionTest {
    @Test fun v30KeepsBinaryAnswersWithoutInventingImpressions(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "wave-question-${System.nanoTime()}.db"
        val helper = MigrationTestHelper(instrumentation, context.getDatabasePath(name), BundledSQLiteDriver(), AutPlayDatabase::class)
        try {
            helper.createDatabase(30).use { db ->
                seedTrack(db, firstTrack, "One", "Artist", "Rock")
                db.execSQL("""INSERT INTO wave_suitability VALUES
                    ('legacy-unscoped', '$firstTrack', 'running', 0),
                    ('legacy-unscoped', '$firstTrack', 'workout', 1)""")
            }
            helper.runMigrationsAndValidate(31, listOf(AutPlayDatabase.MIGRATION_30_31)).use { db ->
                assertEquals(2L, db.number("""SELECT count(*) FROM wave_suitability
                    WHERE local_user_track_ref_id='$firstTrack' AND server_profile_id='legacy-unscoped'
                    AND event_id IS NULL AND shown_at_ms IS NULL AND answered_at_ms IS NULL
                    AND ((theme='running' AND choice='NO') OR (theme='workout' AND choice='STRONG'))"""))
                assertEquals(0L, db.number("SELECT count(*) FROM wave_question"))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun v28RecoversOnlyTitlesChosenByTheOwner(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "playlist-migration-${System.nanoTime()}.db"
        val helper = MigrationTestHelper(instrumentation, context.getDatabasePath(name),
            BundledSQLiteDriver(), AutPlayDatabase::class)
        try {
            helper.createDatabase(28).use { connection ->
                fun change(id: String, key: String, kind: String, title: String) {
                    connection.execSQL("""INSERT INTO local_mutation_outbox
                        (local_change_id,event_type,schema_version,aggregate_type,aggregate_local_id,
                        payload_json,occurred_at_ms,materialization_state)
                        VALUES ('$key','$kind',1,'PLAYLIST','$id','{"name":"$title"}',1,'UNMATERIALIZED')""")
                }
                for (id in listOf("manual", "chooser", "imported", "renamed", "unproven", "remote")) {
                    connection.execSQL("""INSERT INTO playlist
                        (local_playlist_id,name,visibility,playlist_type,sync_state,last_local_sequence,
                         created_at_ms,updated_at_ms,server_profile_id)
                        VALUES ('$id','Спорт','PRIVATE','MANUAL','LOCAL_ONLY',0,1,1,'legacy-unscoped')""")
                    if (id == "unproven") continue
                    val key = when (id) {
                        "manual", "remote" -> LocalId.random().value
                        "chooser" -> java.util.UUID.nameUUIDFromBytes("playlist:$id:create".toByteArray()).toString()
                        else -> java.util.UUID.nameUUIDFromBytes("shared-playlist:$id:changes".toByteArray()).toString()
                    }
                    change(id, key, "PLAYLIST_CREATED", if (id == "renamed" || id == "remote") "Сон" else "Спорт")
                    if (id == "renamed" || id == "imported") {
                        change(id, LocalId.random().value, "PLAYLIST_METADATA_PATCHED", "Спорт")
                    }
                }
            }
            helper.runMigrationsAndValidate(29, listOf(AutPlayDatabase.MIGRATION_28_29)).use { connection ->
                assertEquals(3L, connection.number("SELECT count(*) FROM playlist WHERE owner_named=1"))
                assertEquals(3L, connection.number("""SELECT count(*) FROM playlist WHERE owner_named=1
                    AND local_playlist_id IN ('manual','chooser','renamed')"""))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun v27UpgradeRetainsWaveAfterEvictionAndPortableCapture(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "wave-migration-${System.nanoTime()}.db"
        val helper = MigrationTestHelper(instrumentation, context.getDatabasePath(name), BundledSQLiteDriver(), AutPlayDatabase::class)
        val profile = "legacy-unscoped"
        val event = LocalId.random().value
        val session = LocalId.random().value
        val now = System.currentTimeMillis()
        try {
            helper.createDatabase(27).use { connection ->
                seedTrack(connection, firstTrack, "One", "Artist", "Rock")
                connection.execSQL("INSERT INTO portable_account_scope(profile_id, account_id) VALUES('$profile', '$account')")
                connection.execSQL("""
                    INSERT INTO portable_account_cursor VALUES
                    ('$account','$profile','remote:records',strftime('%Y-%m-%dT%H:%M:%SZ','now'),'$event',0,1),
                    ('$account','$profile','remote:history','2020-01-01T00:00:00Z','$event',0,1),
                    ('$account','$profile','upload','1970-01-01T00:00:00Z','$event',7,1)
                """.trimIndent())
                connection.execSQL("""
                    INSERT INTO listening_event (listening_event_id,local_user_track_ref_id,started_at_ms,played_ms,track_duration_ms,
                        event_origin,context,explicit_feedback,excluded_from_taste,sync_state,created_at_ms,server_profile_id,
                        wave_activity_id,wave_session_id,wave_metadata_revision,wave_end_reason)
                    VALUES ('$event','$firstTrack',${now - 1000},0,90000,'WAVE','GENERAL','NONE',0,'LOCAL_ONLY',$now,
                        '$profile','sleep','$session',8,'MANUAL_NEXT')
                """.trimIndent())
            }
            helper.runMigrationsAndValidate(28, listOf(AutPlayDatabase.MIGRATION_27_28)).use { connection ->
                assertEquals(8L, connection.number("SELECT wave_metadata_revision FROM listening_event"))
                assertEquals(1L, connection.number("""SELECT count(*) FROM portable_account_cursor WHERE source='remote:records'
                    AND complete=0 AND julianday('now')-julianday(cursor_time) BETWEEN 30 AND 32"""))
                assertEquals(1L, connection.number("SELECT count(*) FROM portable_account_cursor WHERE source='remote:history' AND cursor_id='$event'"))
                assertEquals(7L, connection.number("SELECT uploaded_revision FROM portable_account_cursor WHERE source='upload'"))
            }
            val database = AutPlayDatabase.open(context, name)
            try {
                val history = database.historyDao()
                repeat(100) {
                    history.insert(ListeningEventEntity(LocalId.random().value, firstTrack, null, now, 100, null, null,
                        "ORGANIC", "GENERAL", null, "NONE", false, "LOCAL_ONLY", now))
                }
                assertEquals(null, history.event(event))
                val compacted = history.activityListens(profile, 0, now, null).single()
                assertEquals(session, compacted.sessionId)
                assertEquals(90_000L, compacted.durationMs)
                val repository = PortableAccountDataRepository(database)
                val scope = requireNotNull(database.portableAccountDao().scope(profile))
                repeat(4) { repository.capturePage(account, account, scope, "LISTENING") }
                val captured = requireNotNull(database.portableAccountDao().record(account, event))
                assertEquals(now - 1000, captured.waveStartedAtMs)
                assertTrue(captured.documentJson.contains("\"metadata_revision\":8"))
                assertEquals(listOf(compacted), history.activityListens(profile, 0, now, null))
                assertTrue(history.activityListens(profile, now - 999, now, null).isEmpty())
            } finally { database.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun v24UpgradeKeepsWaveHistoryBeyondOneHundredWithoutUsingUnfilteredTotals() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "wave-history-${System.nanoTime()}.db"
        val helper = MigrationTestHelper(instrumentation, context.getDatabasePath(name),
            BundledSQLiteDriver(), AutPlayDatabase::class)
        val profile = "legacy-unscoped"
        val day = 86_400_000L
        val start = System.currentTimeMillis() - 150L * 180_000L
        val now = start + 150L * 180_000L
        try {
            helper.createDatabase(24).use { connection ->
                seedTrack(connection, firstTrack, "One", "Artist", "Rock")
                seedTrack(connection, secondTrack, "Private", "Artist", "Jazz")
                seedTrack(connection, thirdTrack, "Unverified", "Artist", "Ambient")
                connection.execSQL("""
                    INSERT INTO listening_track_totals VALUES ('$profile', '$thirdTrack', '', 8, 960000, $start)
                """.trimIndent())
                connection.execSQL("""
                    INSERT INTO listening_event (listening_event_id,local_user_track_ref_id,started_at_ms,played_ms,
                        event_origin,context,explicit_feedback,excluded_from_taste,sync_state,created_at_ms,server_profile_id)
                    VALUES ('initial','$firstTrack',$start,180000,'ORGANIC','GENERAL','NONE',0,'LOCAL_ONLY',$start,'$profile')
                """.trimIndent())
                connection.execSQL("""
                    CREATE TRIGGER listening_history_after_insert AFTER INSERT ON listening_event
                    BEGIN SELECT RAISE(ABORT, 'v24 trigger not replaced'); END
                """.trimIndent())
            }
            helper.runMigrationsAndValidate(25, listOf(AutPlayDatabase.MIGRATION_24_25)).use { connection ->
                assertEquals(0L, connection.number("SELECT count(*) FROM recommendation_listen"))
                assertEquals(1L, connection.number("SELECT count(*) FROM listening_event"))
                assertEquals(8L, connection.number("SELECT play_session_count FROM listening_track_totals"))
            }
            val database = AutPlayDatabase.open(context, name)
            try {
                val library = database.libraryDao()
                val history = database.historyDao()
                suspend fun recent() = library.recentlyPlayedWaveRecordings(profile, now - 7 * day, now, "", 200)
                fun event(track: String, at: Long) = ListeningEventEntity(LocalId.random().value, track, null, at,
                    180_000, 180_000, 1.0, "ORGANIC", "GENERAL", null, "NONE", false, "LOCAL_ONLY", now)
                val template = requireNotNull(library.trackRef(firstTrack))
                for (i in 2..150) {
                    val id = LocalId.random().value
                    library.upsertTrackRef(template.copy(localUserTrackRefId = id, rawTitle = "Track $i"))
                    history.insert(event(id, start + (i - 1) * 180_000L))
                    if (i in setOf(99, 100, 101, 150)) {
                        val rows = recent()
                        assertEquals(i, rows.size)
                        assertEquals(start, rows.single { it.recording.refId == firstTrack }.lastPlayedAtMs)
                        assertEquals(minOf(i, 100), HistoryRepository(database).loadPage(null, pageSize = 100).items.size)
                    }
                }
                history.insert(event(secondTrack, start + 1).copy(excludedFromTaste = true))
                history.insert(event(thirdTrack, start + 2).copy(playedMs = 0))
                assertEquals(150, recent().size)
                assertTrue(library.recentlyPlayedWaveRecordings("other", now - 7 * day, now, "", 200).isEmpty())
                assertTrue(library.selectSongRefs(profile, listOf(firstTrack), now, wave = true).isEmpty())
                val wheel = database.trackMetadataDao()
                assertEquals(180_000L, wheel.wheelListening(profile, now - 30 * day, now).single().playedMs)
                // The second qualified day must count even after the first left the visible history.
                val next = start + 2 * day
                assertEquals(150, library.recentWaveListens(profile, start - 1, now).size)
                assertTrue(library.recentWaveListens("other", start - 1, now).isEmpty())
                history.insert(event(firstTrack, next).copy(createdAtMs = next))
                assertEquals(listOf(firstTrack), library.favoriteWaveRefs(profile, next - 30 * day, next, listOf(firstTrack), true))
                val cutoff = start + 30 * day
                history.insert(event(secondTrack, cutoff).copy(createdAtMs = cutoff, excludedFromTaste = true))
                assertEquals(180_000L, wheel.wheelListening(profile, start, cutoff).single().playedMs)
                assertTrue(library.favoriteWaveRefs(profile, start, cutoff, listOf(firstTrack), true).isEmpty())
            } finally { database.close() }
        } finally { context.deleteDatabase(name) }
        Unit
    }

    @Test fun firstWaveAfterV24UpgradeUsesPriorListensAndSpacesJojiAcrossRefills() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "wave-refill-${System.nanoTime()}.db"
        val helper = MigrationTestHelper(instrumentation, context.getDatabasePath(name),
            BundledSQLiteDriver(), AutPlayDatabase::class)
        val profile = "legacy-unscoped"
        val now = System.currentTimeMillis()
        val listened = LocalId.random().value
        val tracks = List(32) { LocalId.random().value }
        val joji = tracks.filterIndexed { i, _ -> i % 16 < 8 }.toSet()
        try {
            helper.createDatabase(24).use { connection ->
                seedTrack(connection, listened, "Recent song", "Other", "Pop")
                tracks.forEachIndexed { index, id ->
                    val artist = if (id in joji) (if (index % 2 == 0) "Joji" else " JOJI ") else "Other $index"
                    seedTrack(connection, id, "Song $index", artist, "Pop")
                }
                connection.execSQL("""
                    INSERT INTO listening_event (listening_event_id,local_user_track_ref_id,started_at_ms,played_ms,
                        event_origin,context,explicit_feedback,excluded_from_taste,sync_state,created_at_ms,server_profile_id)
                    VALUES ('before-upgrade','$listened',${now - 240_000},180000,'ORGANIC','GENERAL','NONE',0,'LOCAL_ONLY',$now,'$profile')
                """.trimIndent())
            }
            // Use the normal Room opening path and the very first selection after migration.
            val database = AutPlayDatabase.open(context, name)
            try {
                val library = database.libraryDao()
                val initial = library.selectSongRefs(profile, listOf(listened) + tracks.take(16), now,
                    wave = true, generalWave = true)
                assertEquals(tracks.take(16).toSet(), initial.toSet())
                val queued = library.waveRecordings(profile, initial).associateBy { it.refId }
                val next = library.selectSongRefs(profile, tracks.drop(16) + listened + initial.first(), now,
                    wave = true, generalWave = true, queued = initial.map(queued::getValue), queueSize = initial.size)
                val result = initial + next
                assertEquals(32, result.size)
                assertEquals(tracks.toSet(), result.toSet())
                assertTrue(result.zipWithNext().none { (a, b) -> a in joji && b in joji })
            } finally { database.close() }
        } finally { context.deleteDatabase(name) }
        Unit
    }

    @Test fun immediateSkipsSurviveEvictionWithoutBlockingUnplayedSongs() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "wave-skips-${System.nanoTime()}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            val profile = LocalId.random().value
            db.journalDao().insertLineage(JournalLineageEntity("lineage", account, "device", "epoch", 1, 1))
            db.syncDao().upsertCursor(SyncCursorEntity(profile, "lineage", "device", "epoch", null, 0, 0, null, "READY", null, 1))
            val library = db.libraryDao()
            library.upsertTrackRefs(listOf(firstTrack, secondTrack).map { track ->
                UserTrackRefEntity(track, null, null, track, "RESOLVED", "Song", "Artist", null,
                    60_000, null, "CLEAN", null, 0, 1, 1, null, profile)
            })
            val now = 1_000_000L
            suspend fun record(track: String, at: Long, played: Long, excluded: Boolean = false) {
                db.historyDao().insert(ListeningEventEntity(LocalId.random().value, track, track, at,
                    played, 60_000, played / 60_000.0, "WAVE", "GENERAL", null, "NONE", excluded, "CLEAN",
                    now, serverProfileId = profile, variationSurface = "personal_wave", variationKind = "REMIX"))
            }
            record(firstTrack, 1, 60_000)
            record(firstTrack, 60_001, 60_000)
            repeat(3) { record(secondTrack, 120_001L + it, 0) }
            record(secondTrack, 120_004L, 0, excluded = true)
            suspend fun verify() {
                val counts = library.variationSkips(profile, now).single()
                assertEquals(5L, counts.plays)
                assertEquals(3L, counts.skips)
                assertTrue(counts.frequent)
                val candidate = db.recommendationPackDao().localCandidates(profile, account,
                    listOf(secondTrack), 1, now = now).single()
                assertEquals(120_003L, candidate.latestSkipAtMs)
                assertEquals(listOf(firstTrack), library.recentlyPlayedWaveRecordings(profile, 0, now, "", 10)
                    .map { it.recording.refId })
            }
            verify()
            repeat(100) { record(firstTrack, 200_000L + it, 0, excluded = true) }
            verify()
            assertTrue(library.variationSkips(profile, 120_003L + 30L * 86_400_000).isEmpty())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
        Unit
    }

    @Test fun excludedListensInterruptRepeatsWithoutPersistingPrivateEvents() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "wave-break-${System.nanoTime()}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            val profile = "legacy-unscoped"
            val tracks = listOf(firstTrack, secondTrack, thirdTrack)
            val library = db.libraryDao()
            library.upsertTrackRefs(tracks.map { track ->
                UserTrackRefEntity(track, null, null, null, "UNRESOLVED", "Song", "Artist", null,
                    60_000, null, "LOCAL_ONLY", null, 0, 1, 1, null)
            })
            val now = 2_000_000L
            suspend fun record(track: String, at: Long) {
                db.historyDao().insert(ListeningEventEntity(LocalId.random().value, track, null, at,
                    60_000, 60_000, 1.0, "ORGANIC", "GENERAL", null, "NONE", track == secondTrack, "LOCAL_ONLY", now))
            }
            suspend fun favorites() = library.favoriteWaveRefs(profile, 0, now, tracks, ranked = true)
            record(firstTrack, 1)
            record(secondTrack, 60_001)
            record(firstTrack, 120_001)
            record(thirdTrack, 180_001)
            record(thirdTrack, 1_080_001) // A genuine repeat with a pause inside the original 20-minute window.
            assertEquals(listOf(thirdTrack), favorites())
            repeat(100) { record(secondTrack, 1_200_000L + it) }
            assertEquals(listOf(thirdTrack), favorites())
            // Late sync inserts a private event between two already compacted listens.
            record(secondTrack, 500_000)
            assertTrue(favorites().isEmpty())
            db.useWriterConnection { connection ->
                connection.usePrepared("SELECT count(*) FROM recommendation_listen WHERE local_user_track_ref_id = ?") { row ->
                    row.bindText(1, secondTrack)
                    check(row.step())
                    assertEquals(0L, row.getLong(0))
                }
            }
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
        Unit
    }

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
