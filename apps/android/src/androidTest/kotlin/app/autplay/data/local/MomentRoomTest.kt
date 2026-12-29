package app.autplay.data.local

import androidx.room3.testing.MigrationTestHelper
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.MomentRepository
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.recommendation.PlaylistWaveWeights
import app.autplay.application.recommendation.recommendedReleaseArtists
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.domain.LocalId
import app.autplay.playback.MomentClip
import app.autplay.playback.MomentMode
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.PlaybackSessionOwner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MomentRoomTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "f01-${System.nanoTime()}.db"
    private val profile = LocalId.random().value
    private val ref = LocalId.random().value
    private val recording = LocalId.random().value
    private val localRef = LocalId.random().value
    private val legacy = LocalId.random().value
    private val oldQueue = LocalId.random().value
    private val oldEntry = LocalId.random().value
    private val intro = MomentClip("sha256:" + "a".repeat(64), 5_000, 15_000)
    private val chorus = intro.copy(startMs = 70_000, endMs = 105_000)
    private lateinit var db: AutPlayDatabase

    @Before fun seed33(): Unit = runBlocking {
        val helper = MigrationTestHelper(
            instrumentation, context.getDatabasePath(name), BundledSQLiteDriver(), AutPlayDatabase::class,
        )
        helper.createDatabase(33).use { sql ->
            // Room schema exports omit the retention triggers installed on real version 33 databases.
            installHistoryRetention(sql, retainActivities = true)
            sql.execSQL("""INSERT INTO user_track_ref
                (local_user_track_ref_id,server_recording_id,resolution_status,raw_title,raw_duration_ms,
                 sync_state,last_local_sequence,created_at_ms,updated_at_ms,server_profile_id)
                VALUES ('$ref','$recording','RESOLVED','Original',180000,'CLEAN',0,1,1,'$profile')""")
            sql.execSQL("""INSERT INTO user_track_ref
                (local_user_track_ref_id,resolution_status,raw_title,raw_duration_ms,
                 sync_state,last_local_sequence,created_at_ms,updated_at_ms,server_profile_id)
                VALUES ('$localRef','UNRESOLVED','Local',180000,'LOCAL_ONLY',0,1,1,'legacy-unscoped')""")
            sql.execSQL("""INSERT INTO playlist
                (local_playlist_id,name,visibility,playlist_type,sync_state,last_local_sequence,
                 created_at_ms,updated_at_ms,server_profile_id)
                VALUES ('$legacy','Originals','PRIVATE','MANUAL','LOCAL_ONLY',0,1,1,'$profile')""")
            sql.execSQL("""INSERT INTO playlist_entry
                (local_playlist_entry_id,local_playlist_id,local_user_track_ref_id,position_key,
                 active_position_key,added_at_ms,sync_state,last_local_sequence,server_profile_id)
                VALUES ('${LocalId.random().value}','$legacy','$ref','a','a',1,'LOCAL_ONLY',0,'$profile')""")
            sql.execSQL("""INSERT INTO queue_snapshot
                (queue_snapshot_id,queue_type,current_entry_id,current_position_ms,shuffle_mode,
                 repeat_mode,is_active,active_slot,created_at_ms,updated_at_ms,server_profile_id)
                VALUES ('$oldQueue','LIBRARY','$oldEntry',27000,'OFF','OFF',1,'ACTIVE',1,1,'$profile')""")
            sql.execSQL("""INSERT INTO queue_entry
                (queue_entry_id,queue_snapshot_id,local_user_track_ref_id,position,source_origin,
                 source_audio_policy,created_at_ms)
                VALUES ('$oldEntry','$oldQueue','$ref',0,'LIBRARY','LOCAL_THEN_VAULT',1)""")
        }
        // Open through production registration so an omitted 33 -> 34 migration fails too.
        db = AutPlayDatabase.open(context, name)
    }

    private fun reopen() {
        db.close()
        db = AutPlayDatabase.open(context, name)
    }

    @After fun close() {
        if (::db.isInitialized) db.close()
        context.deleteDatabase(name)
    }

    @Test fun migratedOrdinaryQueueAndPlaylistStayWhole(): Unit = runBlocking {
        repeat(2) { pass ->
            if (pass > 0) reopen()
            assertTrue(db.momentDao().lists(profile).first().isEmpty())
            assertEquals("Originals", db.playlistDao().playlist(legacy)?.name)
            assertEquals(ref, db.playlistDao().activeEntries(legacy, 10).first().single().localUserTrackRefId)
            val queue = checkNotNull(PlaybackPersistenceRepository(db).restoreActive())
            assertEquals(oldQueue, queue.snapshot.queueSnapshotId)
            assertEquals(oldEntry, queue.snapshot.currentEntryId)
            assertEquals(27_000L, queue.media.currentPositionMs)
            assertNull(queue.entries.single().moment)
        }
    }

    @Test fun customTitlesBelongToOneOccurrenceAndCanBeClearedAfterReopening(): Unit = runBlocking {
        val repo = MomentRepository(db, profile)
        val first = repo.createWithEntry("Loops", MomentMode.CONTINUOUS, 60, ref, intro, title = "  Вступление  ")
        val list = first.playlistId
        val second = repo.save(list, ref, intro, title = "Повтор")
        val updated = repo.save(list, ref, chorus, second, title = "Припев")
        val restored = repo.save(list, ref, intro, updated)
        repo.move(restored, first, after = false)
        reopen()
        val current = MomentRepository(db, profile)
        val rows = current.dao.snapshot(profile, list).map { it.entry }
        assertEquals(listOf(second.id, first.id), rows.map { it.id })
        assertEquals(listOf("Припев", "Вступление"), rows.map { it.title })
        assertTrue(runCatching { current.save(list, ref, intro, rows.first(), title = "x".repeat(121)) }.isFailure)
        val cleared = current.save(list, ref, intro, rows.first(), title = "  ")
        assertNull(cleared.title)
        current.remove(rows.last())
        val details = current.dao.details(profile, list).first().single()
        assertEquals("Original", details.trackTitle)
        assertEquals(cleared.id, details.row.entry.id)
        db.libraryDao().upsertTrackRef(checkNotNull(db.libraryDao().trackRef(ref)).copy(deletedAtMs = 2))
        val missing = current.dao.details(profile, list).first().single()
        assertNull(missing.row.ref)
        assertEquals("Original", missing.trackTitle)
        assertTrue(current.dao.snapshot("legacy-unscoped", list).isEmpty())
    }

    @Test fun movingOrDeletingAnIdenticalClipDoesNotTransferThePlayingMarker(): Unit = runBlocking {
        val repo = MomentRepository(db, profile)
        val list = repo.configure(null, "Loops", MomentMode.CONTINUOUS, 60)
        val first = repo.save(list, ref, intro)
        val second = repo.save(list, ref, intro)
        val snapshot = LocalId.random()
        val playing = repo.activate(snapshot, repo.dao.snapshot(profile, list).first())
        suspend fun marker() = repo.playingEntry(list, snapshot.value, playing.value, repo.dao.snapshot(profile, list))
        assertEquals(first.id, marker())
        repo.move(first, second, after = true)
        assertEquals(first.id, marker())
        repo.remove(checkNotNull(repo.dao.entry(profile, first.id)))
        assertNull(marker())
    }

    @Test fun dragMovesAcrossSeveralEntriesAndRejectsChangedDropTargets(): Unit = runBlocking {
        val repo = MomentRepository(db, profile)
        val list = repo.configure(null, "Loops", MomentMode.CONTINUOUS, 60)
        val clips = List(5) { repo.save(list, ref, intro) }
        suspend fun entries() = repo.dao.snapshot(profile, list).map { it.entry }
        repo.move(clips[0], clips[1], after = false)
        assertEquals(clips, entries())
        repo.move(clips[0], clips[4], after = true)
        val moved = entries()
        assertEquals(listOf(1, 2, 3, 4, 0).map { clips[it].id }, moved.map { it.id })
        assertEquals((1L..5L).toList(), moved.map { it.position })
        assertTrue(runCatching { repo.move(moved.last(), clips[1], after = false) }.isFailure)
        assertEquals(moved, entries())
        repo.move(moved.last(), moved[1], after = false)
        reopen()
        assertEquals(listOf(1, 0, 2, 3, 4).map { clips[it].id },
            db.momentDao().snapshot(profile, list).map { it.entry.id })
    }

    @Test fun twoRangesSurviveRestartAndProduceDistinctQueueOccurrences(): Unit = runBlocking {
        val repo = MomentRepository(db, profile)
        val a = repo.configure(null, "Для подхода", MomentMode.SETS, 45)
        val b = repo.configure(null, "Intervals", MomentMode.INTERVAL, 90)
        repo.save(a, ref, intro)
        repo.save(a, ref, chorus)
        repo.save(b, ref, intro)
        val initial = repo.dao.snapshot(profile, a)
        val first = initial.first().entry
        val second = initial.last().entry
        assertNotEquals(first.id, second.id)
        assertEquals(recording, first.trackKey)
        val edit = intro.copy(startMs = 7_000)
        val updated = repo.save(a, ref, edit, first)
        repo.move(second, updated, after = false)

        reopen()
        val restored = MomentRepository(db, profile)
        val lists = restored.playlists.first().associateBy { it.id }
        val summaries = restored.summaries.first().associateBy { it.playlist.id }
        assertEquals(2, summaries.getValue(a).clipCount)
        assertEquals(43_000L, summaries.getValue(a).durationMs)
        assertEquals(10_000L, summaries.getValue(b).durationMs)
        assertEquals(ref, summaries.getValue(a).artworkRef)
        assertTrue(MomentRepository(db, LocalId.random().value).summaries.first().isEmpty())
        assertEquals("SETS" to 45, lists.getValue(a).let { it.mode to it.restSeconds })
        assertEquals("INTERVAL" to 90, lists.getValue(b).let { it.mode to it.restSeconds })
        assertTrue(MomentRepository(db, LocalId.random().value).playlists.first().isEmpty())
        val rows = restored.dao.snapshot(profile, a)
        assertEquals(rows, restored.dao.details(profile, a).first().map { it.row })
        assertEquals(listOf(second.id, first.id), rows.map { it.entry.id })
        assertEquals(listOf(chorus, edit), rows.map { it.clip() })
        assertEquals(intro, restored.dao.snapshot(profile, b).single().clip())

        val commands = mutableListOf<PlaybackCommand>()
        restored.play(rows.last(), object : PlaybackSessionOwner {
            override suspend fun dispatch(command: PlaybackCommand) { commands += command }
        })
        restored.remove(rows.first().entry)
        reopen()
        assertTrue(checkNotNull(db.momentDao().entry(profile, second.id)).deleted)
        assertEquals(edit, db.momentDao().snapshot(profile, a).single().clip())
        assertEquals(intro, db.momentDao().snapshot(profile, b).single().clip())
        val persistence = PlaybackPersistenceRepository(db)
        val queue = checkNotNull(persistence.restoreActive())
        assertEquals(PlaybackCommand.StartQueue(LocalId(queue.snapshot.queueSnapshotId)), commands.single())
        assertEquals("moments:$a", queue.snapshot.sourceContextId)
        assertEquals(1, queue.media.currentIndex)
        assertEquals(2, queue.entries.map { it.queueEntryId }.distinct().size)
        assertEquals(listOf(ref, ref), queue.entries.map { it.localUserTrackRefId })
        assertEquals(listOf(chorus, edit), queue.entries.map { MomentClip.decode(it.moment) })
        val snapshot = queue.snapshot.queueSnapshotId
        val playing = queue.entries.last().queueEntryId
        val current = MomentRepository(db, profile)
        val remaining = current.dao.snapshot(profile, a)
        assertEquals(first.id, current.playingEntry(a, snapshot, playing, remaining))
        assertNull(current.playingEntry(b, snapshot, playing, remaining))
        assertNull(current.playingEntry(a, snapshot, queue.entries.first().queueEntryId, remaining))
        assertEquals(8_000L, current.summaries.first().single { it.playlist.id == a }.durationMs)

        persistence.activateQueue(LocalId.random(), listOf(
            NewPlaybackQueueEntry(LocalId.random(), LocalId(ref), "LIBRARY", "LOCAL_THEN_VAULT"),
        ), "LIBRARY", null, profile, "GENERAL", System.currentTimeMillis())
        assertNull(checkNotNull(persistence.restoreActive()).entries.single().moment)
        assertEquals(180_000L, db.libraryDao().trackRef(ref)?.rawDurationMs)
        assertEquals(1, db.playlistDao().activeEntryCount(legacy))
    }

    @Test fun momentReleaseDayUsesHeardTimeNotTheClipEndOrRest(): Unit = runBlocking {
        val scope = "legacy-unscoped"
        val day = 86_400_000L
        val today = System.currentTimeMillis() / day * day + day / 2
        val until = today + 1_000_000L
        val refId = LocalId(localRef)
        val track = checkNotNull(db.libraryDao().trackRef(localRef))
        assertEquals(180_000L, track.rawDurationMs)
        db.libraryDao().upsertTrackRef(track.copy(rawArtist = "Fixture"))
        val history = LibraryVerticalSliceRepository(db)
        for (start in listOf(today - 2 * day, today - day)) {
            history.recordListening(null, LocalId.random(), refId, 30_000, 180_000, false, "ORGANIC",
                now = start + 30_000, startedAtMs = start)
        }
        suspend fun checkDays(count: Int) {
            val activity = db.recommendationPackDao().releaseArtistActivity(scope, until - 30 * day, until)
            assertEquals(count, activity.map { it.day }.distinct().size)
            // Neither three different days nor a long rest earns an hour of actual play.
            assertTrue(recommendedReleaseArtists(db.historyDao().releaseArtistTotals(scope, until)).isEmpty())
        }
        checkDays(2)
        val moments = MomentRepository(db, scope)
        val list = moments.configure(null, "Intervals", MomentMode.INTERVAL, 45)
        val short = intro.copy(endMs = 10_000)
        val longer = chorus.copy(endMs = 100_000)
        moments.save(list, localRef, short)
        moments.save(list, localRef, longer)
        val rows = moments.dao.snapshot(scope, list)
        val player = PlaybackPersistenceRepository(db)
        suspend fun finish(index: Int, elapsed: Long, at: Long, excluded: Boolean = false): String {
            moments.play(rows[index], object : PlaybackSessionOwner {
                override suspend fun dispatch(command: PlaybackCommand) = Unit
            })
            val queue = checkNotNull(player.restoreActive())
            val active = player.startSession(LocalId(queue.entries[index].queueEntryId), 0, at, null)
            val current = if (excluded) player.setCurrentListenTasteExcluded(active, true, at + 1) else active
            val length = if (index == 0) 5_000L else 30_000L
            if (index == 0) {
                player.finishMomentRest(queue.snapshot.queueSnapshotId, queue.entries[0].queueEntryId,
                    queue.entries[1].queueEntryId, current, elapsed, at + length + 45_000)
            } else {
                player.finalizeSession(current, length, length, elapsed, at + length + 45_000, "AUTO")
            }
            val event = checkNotNull(db.historyDao().event(current.listeningEventId.value))
            assertEquals(elapsed, event.playedMs)
            assertEquals("AUTO", event.momentEnd)
            assertNull(event.completionRatio)
            assertNull(event.trackDurationMs)
            assertTrue(event.excludedFromTaste)
            return event.listeningEventId
        }
        finish(0, 5_000, today)
        checkDays(2)
        finish(1, 29_999, today + 100_000)
        finish(1, 30_000, today + 200_000, excluded = true)
        checkDays(2)
        val third = finish(1, 30_000, today + 300_000)
        checkDays(3)
        val event = checkNotNull(db.historyDao().event(third))
        repeat(RETAINED_LISTENING_EVENTS) { i ->
            db.historyDao().insert(event.copy(listeningEventId = LocalId.random().value,
                startedAtMs = today + 500_000 + i, playedMs = 0, createdAtMs = until))
        }
        assertNull(db.historyDao().event(third))
        reopen()
        checkDays(3)
        assertTrue(db.recommendationPackDao().releaseArtistActivity(profile, 0, until).isEmpty())
        assertTrue(db.recommendationPackDao().releaseArtistActivity(scope, event.startedAtMs + 1, until).isEmpty())
    }

    @Test fun observedTimeSurvivesFinalizationWithoutCountingRestOrVotingForAWholeSong(): Unit = runBlocking {
        val repo = MomentRepository(db, "legacy-unscoped")
        val id = repo.configure(null, "Для подхода", MomentMode.SETS, 45)
        repo.save(id, localRef, chorus)
        repo.save(id, localRef, intro)
        val rows = repo.dao.snapshot(repo.profile, id)
        repo.play(rows.first(), object : PlaybackSessionOwner {
            override suspend fun dispatch(command: PlaybackCommand) = Unit
        })
        val player = PlaybackPersistenceRepository(db)
        val queue = checkNotNull(player.restoreActive())
        val current = player.startSession(LocalId(queue.entries.first().queueEntryId), 0L, 1_000L, null)
        player.finalizeSession(current, 35_000, 35_000, 35_000, 81_000, "AUTO")
        val event = checkNotNull(db.historyDao().event(current.listeningEventId.value))
        assertEquals(35_000L, event.playedMs)
        assertEquals(70_000L, event.sessionStartPositionMs)
        assertEquals(105_000L, event.sessionEndPositionMs)
        assertEquals("AUTO", event.momentEnd)
        assertEquals(chorus.encode(), event.momentRange)
        assertNull(event.completionRatio)
        assertNull(event.trackDurationMs)
        assertTrue(event.excludedFromTaste)
        assertNull(db.queueDao().activeSnapshotOnce()?.activeListeningEventId)
        val next = player.startSession(LocalId(queue.entries.last().queueEntryId), 0L, 90_000L, null)
        player.finalizeSession(next, 2_500, 10_000, 2_500, 92_500, "MANUAL_NEXT")
        val skip = checkNotNull(db.historyDao().event(next.listeningEventId.value))
        assertEquals(2_500L, skip.playedMs)
        assertEquals("MANUAL_NEXT", skip.momentEnd)
        assertNotEquals(event.listeningEventId, skip.listeningEventId)
    }

    @Test fun shutdownFinishesOnlyTheDepartingMomentAndKeepsTheNextPaused(): Unit = runBlocking {
        val repo = MomentRepository(db, "legacy-unscoped")
        val id = repo.configure(null, "Rest", MomentMode.INTERVAL, 10)
        repo.save(id, localRef, intro)
        repo.save(id, localRef, chorus)
        repo.play(repo.dao.snapshot(repo.profile, id).first(), object : PlaybackSessionOwner {
            override suspend fun dispatch(command: PlaybackCommand) = Unit
        })
        val player = PlaybackPersistenceRepository(db)
        val queue = checkNotNull(player.restoreActive())
        val from = queue.entries.first().queueEntryId
        val next = queue.entries.last().queueEntryId
        val snapshot = queue.snapshot.queueSnapshotId
        val current = player.startSession(LocalId(from), 0, 1_000, null)
        player.finishMomentRest(snapshot, from, next, current, 9_850, 11_000)
        val event = checkNotNull(db.historyDao().event(current.listeningEventId.value))
        assertEquals(9_850L, event.playedMs)
        assertEquals("AUTO", event.momentEnd)
        assertEquals(intro.endMs, event.sessionEndPositionMs)
        val paused = checkNotNull(db.queueDao().activeSnapshotOnce())
        assertEquals(next, paused.currentEntryId)
        assertEquals(0L, paused.currentPositionMs)
        assertNull(paused.activeListeningEventId)
        val started = player.startSession(LocalId(next), 800, 14_000, null)
        player.finishMomentRest(snapshot, from, next, current, 9_900, 14_500)
        val active = checkNotNull(db.queueDao().activeSnapshotOnce())
        assertEquals(started.listeningEventId.value, active.activeListeningEventId)
        assertEquals(800L, active.currentPositionMs)
        assertEquals(event, db.historyDao().event(current.listeningEventId.value))
    }

    @Test fun themesFollowNameOncePerRecordingAndRespectVeto(): Unit = runBlocking {
        val repo = MomentRepository(db, profile)
        val id = repo.configure(null, "Для подхода", MomentMode.SETS, 45)
        suspend fun weights() = PlaylistWaveWeights.load(db, profile, emptyMap()).byTrack
        suspend fun current() = checkNotNull(repo.dao.playlist(profile, id))
        repo.save(id, ref, intro)
        val once = weights()
        val score = once.getValue(ref)
        assertEquals(1.0, score.getValue("workout"), 0.0)
        for (topic in listOf("sport", "running", "energy")) {
            assertTrue(topic, score.getValue(topic) > 0 && score.getValue(topic) < 1)
        }
        repo.save(id, ref, chorus)
        assertEquals(once, weights())
        repo.configure(current(), "Для подхода", MomentMode.CONTINUOUS, 60)
        assertEquals(once, weights())
        repo.configure(current(), "Любимое", MomentMode.CONTINUOUS, 60)
        assertTrue(weights().isEmpty())
        assertEquals(listOf(intro, chorus), repo.dao.snapshot(profile, id).map { it.clip() })
        repo.configure(current(), "Для подхода", MomentMode.CONTINUOUS, 60)
        repo.remove(repo.dao.snapshot(profile, id).first().entry)
        assertEquals(once, weights())
        db.libraryDao().upsertPreference(UserTrackPreferenceEntity(ref, "DISLIKED", null, false, "CLEAN", 0, 1, profile))
        assertTrue(weights().isEmpty())
    }

    private fun MomentRow.clip() = MomentClip(entry.version, entry.startMs, entry.endMs)
}
