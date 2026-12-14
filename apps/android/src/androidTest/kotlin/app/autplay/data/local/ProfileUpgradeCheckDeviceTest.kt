package app.autplay.data.local

import androidx.room3.testing.MigrationTestHelper
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.portableaccount.PortableAccountDataCodec
import app.autplay.application.portableaccount.PortableAccountDataRepository
import app.autplay.application.portableaccount.PortableAccountDataSync
import app.autplay.application.portableaccount.PortableAccountDataSyncOutcome
import app.autplay.application.portableaccount.PortableAccountDataTransport
import app.autplay.application.portableaccount.PortableDataCursor
import app.autplay.application.portableaccount.PortableDataPage
import app.autplay.application.portableaccount.PortableDataRecord
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.sync.ClientEventBinding
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Disposable QA only. No account store, HTTP, content resolver, media service or real track. */
@RunWith(AndroidJUnit4::class)
class ProfileUpgradeCheckDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "profile-check-117-${UUID.randomUUID()}.db"
    private val lease = "test-lease"
    private val now = System.currentTimeMillis()
    private fun id(n: Int) = UUID(0L, n.toLong()).toString()
    private val account = id(1)
    private val profile = id(2)
    private val device = id(3)
    private val epoch = id(4)
    private val lineage = id(5)
    private val binding = ClientEventBinding(UserId(account), DeviceId(device), ServerProfileId(profile), LocalId(epoch))
    private val wave = PersonalWaveSession(LocalId(id(6)), "GENERAL", LocalDate.of(2026, 12, 1), 8, "running")
    private fun track(n: Int) = id(100 + n)
    private fun recording(n: Int) = id(200 + n)
    private fun entry(n: Int) = id(300 + n)
    private fun event(n: Int) = id(1000 + n)
    private fun started(n: Int) = now - (105L - n) * 200_000L
    private fun played(n: Int) = when (n) {
        100 -> 0L
        101 -> 5_000L
        102 -> 2_000L
        103 -> 170_000L
        else -> 1_000L
    }
    private fun duration(n: Int): Long? = if (n == 99) null else 180_000L

    private enum class Progress { PAUSED, PLAYED_TO_TAIL, MOVED_BY_APPEND, MOVED_BEFORE_SECOND_SYNC }
    private enum class Coverage { NORMAL, OUTBOX, LOST_OUTBOX, LOST_ALIAS, UPLOAD_ONLY }

    private fun seedOutbox(db: SQLiteConnection) {
        // 1 is compacted, 2 retained, 201 survives only in the outbox.
        for (n in listOf(1, 2, 201)) {
            val local = event(n)
            val journal = id(9500 + n)
            val at = started(minOf(n, 2))
            val payload = """{"local_user_track_ref_id":"${track(1)}","played_ms":${played(n)},"started_at_ms":$at,
                "track_duration_ms":180000,"excluded_from_taste":false,"event_origin":"WAVE","context":"GENERAL"}"""
            db.execSQL("""INSERT INTO offline_journal_event (event_id,journal_lineage_id,idempotency_key,user_id,device_id,
                server_profile_id,device_sequence,event_type,schema_version,aggregate_type,aggregate_local_id,payload_json,
                request_hash,occurred_at_ms,state,attempt_count) VALUES
                ('$journal','$lineage','$journal','$account','$device','$profile',$n,'LISTENING_EVENT_RECORDED',1,
                'LISTENING_EVENT','$local','$payload',zeroblob(32),$at,'PENDING',0)""")
            db.execSQL("""INSERT INTO local_mutation_outbox VALUES
                ('$local','LISTENING_EVENT_RECORDED',1,'LISTENING_EVENT','$local','$payload',$at,'MATERIALIZED','$journal',$at)""")
        }
    }

    private fun seed24(db: SQLiteConnection, queue: List<Int>) {
        // MigrationTestHelper restores the schema, not the app's retention triggers.
        installHistoryRetention(db, retainRecommendations = false)
        db.execSQL("INSERT INTO portable_account_scope VALUES ('$profile','$account',0)")
        db.execSQL("INSERT INTO journal_lineage VALUES ('$lineage','$account','$device','$epoch',1,1)")
        db.execSQL("""INSERT INTO sync_cursor (server_profile_id,journal_lineage_id,device_id,journal_epoch,
            last_pulled_server_sequence,last_acked_device_sequence,bootstrap_state,updated_at_ms)
            VALUES ('$profile','$lineage','$device','$epoch',0,0,'READY',1)""")
        val recent = Instant.ofEpochMilli(now - 86_400_000L)
        for (src in listOf("records", "history")) {
            db.execSQL("""INSERT INTO portable_account_cursor VALUES
                ('$account','$profile','remote:$src','$recent','${id(99)}',0,1)""")
        }
        for (n in 1..maxOf(4, queue.max())) {
            val ref = track(n)
            db.execSQL("""INSERT INTO user_track_ref (local_user_track_ref_id,server_recording_id,
                resolution_status,raw_title,raw_artist,sync_state,last_local_sequence,created_at_ms,
                updated_at_ms,server_profile_id)
                VALUES ('$ref','${recording(n)}','RESOLVED','Song $n','Artist $n','CLEAN',0,1,1,'$profile')""")
            db.execSQL("""INSERT INTO library_entry (local_library_entry_id,local_user_track_ref_id,added_at_ms,
                source,availability_status,sync_state,last_local_sequence,updated_at_ms,server_profile_id)
                VALUES ('${id(400+n)}','$ref',1,'LOCAL','AVAILABLE','CLEAN',0,1,'$profile')""")
            // These are inert opaque strings for the candidate query. No provider exists or is accessed.
            db.execSQL("""INSERT INTO local_audio_state (local_audio_state_id,local_user_track_ref_id,
                content_uri,persisted_uri_permission,status,storage_class,created_at_ms,updated_at_ms)
                VALUES ('${id(500+n)}','$ref','content://invalid.fixture/$n',1,'AVAILABLE','USER_IMPORT',1,1)""")
            val mood = if (n == 4) "calm" else "running"
            db.execSQL("""INSERT INTO track_metadata_projection VALUES ('$profile','$ref',1,
                '{"revision":1,"state":"LOCAL","fields":{"moods":["$mood"]}}',NULL,1)""")
        }
        db.execSQL("""INSERT INTO queue_snapshot (queue_snapshot_id,queue_type,source_context_id,current_entry_id,
            current_position_ms,shuffle_mode,repeat_mode,is_active,active_slot,created_at_ms,updated_at_ms,
            server_profile_id,listening_context)
            VALUES ('${wave.id.value}','USER','${wave.queueContext(binding)}','${entry(2)}',
            5432,'OFF','OFF',1,'ACTIVE',1,2,'$profile','GENERAL')""")
        for ((position, n) in queue.withIndex()) {
            db.execSQL("""INSERT INTO queue_entry (queue_entry_id,queue_snapshot_id,local_user_track_ref_id,
                position,source_origin,source_audio_policy,created_at_ms)
                VALUES ('${entry(n)}','${wave.id.value}','${track(n)}',$position,'WAVE','LOCAL_THEN_VAULT',1)""")
        }
        for (n in 1..101) {
            db.execSQL("""INSERT INTO listening_event (listening_event_id,local_user_track_ref_id,
                server_recording_id,started_at_ms,played_ms,track_duration_ms,event_origin,context,
                explicit_feedback,excluded_from_taste,sync_state,created_at_ms,server_profile_id)
                VALUES ('${event(n)}','${track(1)}','${recording(1)}',${started(n)},${played(n)},
                ${duration(n)?.toString() ?: "NULL"},'WAVE','GENERAL','NONE',0,'CLEAN',${started(n)+played(n)},'$profile')""")
        }
        db.prepare("""SELECT (SELECT count(*) FROM listening_event),
            (SELECT count(*) FROM portable_listening_pending),
            (SELECT sum(listened_ms) FROM listening_track_totals)""").use { row ->
            check(row.step() && row.getLong(0) == 100L && row.getLong(1) == 1L && row.getLong(2) == played(1))
        }
    }

    private fun incoming(n: Int): PortableDataRecord {
        val reason = when (n) { 102 -> "SLEEP_TIMER"; 103 -> "AUTO"; else -> "MANUAL_NEXT" }
        return PortableAccountDataCodec.listening(PortableLocalListeningRow(
            eventId = event(n), materializedEventId = if (n == 101) id(9001) else null,
            trackKey = recording(1), title = "Song 1", artist = "Artist 1", metadata = null,
            startedAtMs = started(n), playedMs = played(n), durationMs = duration(n),
            excluded = n == 104, origin = "WAVE", context = "GENERAL", updatedAtMs = started(n) + played(n),
            waveActivityId = if (n == 103) "calm" else "sleep", waveSessionId = id(2000 + n),
            waveMetadataRevision = 17L, waveEndReason = reason,
        ))
    }

    private val pageEnd = PortableDataCursor(Instant.ofEpochMilli(now).toString(), event(104))

    private inner class Loopback(val pauseAtEnd: Boolean) : PortableAccountDataTransport {
        override val waveActivitySupported = true
        var recordPages = 0
        var historyPages = 0
        var elapsed = 0L
        val uploads = mutableListOf<List<String>>()

        override suspend fun upload(accountId: String, records: List<PortableDataRecord>) {
            check(accountId == account && records.size in 1..32 && records.all { it.kind == "LISTENING" })
            uploads.add(records.map { it.recordId })
        }

        override suspend fun download(accountId: String, source: String, after: PortableDataCursor): PortableDataPage {
            check(accountId == account)
            if (source == "records") {
                recordPages++
                if (recordPages == 1) {
                    check(after.id == PortableAccountDataCodec.ZERO_ID)
                    // Elapse the budget while the page is in flight. Its merge must commit before CONTINUE.
                    if (!pauseAtEnd) elapsed = 61_000_000_000L
                } else {
                    check(recordPages == 2 && after == pageEnd)
                }
                // Deliberate duplicate on a later pass, including the alias and the excluded event.
                return PortableDataPage(account, (101..104).map { incoming(it) }, pageEnd, null)
            }
            if (source == "history") historyPages++
            if (pauseAtEnd && source == PortableAccountDataCodec.sources.last()) elapsed = 61_000_000_000L
            return PortableDataPage(account, emptyList(), null, null)
        }
    }

    private suspend fun sync(db: AutPlayDatabase, transport: Loopback): PortableAccountDataSyncOutcome =
        PortableAccountDataSync(PortableAccountDataRepository(db), transport,
            monotonicNanos = { transport.elapsed }, maxPages = 32, deadlineMs = 60_000L).run(account, profile)

    private suspend fun exercise(enabled: Boolean, drift: Boolean = false, missingLocal: Boolean = false,
        progress: Progress = Progress.PAUSED, coverage: Coverage = Coverage.NORMAL) {
        assumeTrue(context.packageName == "app.autplay.qa.musicshare")
        check(instrumentation.context.packageName == context.packageName + ".test")
        val file = context.getDatabasePath(name)
        check(!file.exists())
        val helper = MigrationTestHelper(instrumentation, file, BundledSQLiteDriver(), AutPlayDatabase::class)
        val session = if (enabled) ProfileUpgradeSession() else null
        val transport = Loopback(coverage == Coverage.UPLOAD_ONLY)
        val withOutbox = coverage in setOf(Coverage.OUTBOX, Coverage.LOST_OUTBOX, Coverage.LOST_ALIAS)
        val callbacks = mutableListOf<String>()
        try {
            val queue = if (progress == Progress.PAUSED) listOf(1, 2) else listOf(1, 2, 5, 6, 7)
            helper.createDatabase(24).use {
                seed24(it, queue)
                if (withOutbox) seedOutbox(it)
            }
            val db = AutPlayDatabase.open(context, name, session, { connection ->
                callbacks.add("before")
                val active = requireNotNull(session)
                active.before(connection, account, profile, lease)
                if (active.state.value.migration != ProfileUpgradeCheck.Step.WAITING) callbacks.add("premature")
                if (drift) connection.execSQL("UPDATE queue_snapshot SET current_position_ms=5433 WHERE is_active=1")
            }) { connection ->
                callbacks.add("after")
                val active = requireNotNull(session)
                active.after(connection, account, profile, lease)
                if (active.state.value.migration != ProfileUpgradeCheck.Step.WAITING) callbacks.add("premature")
            }
            try {
                db.useWriterConnection { c ->
                    c.usePrepared("PRAGMA user_version") { row -> check(row.step() && row.getLong(0) == 28L) }
                    c.usePrepared("PRAGMA foreign_key_check") { row -> check(!row.step()) }
                }
                check(callbacks == if (enabled) listOf("before", "after") else emptyList())
                val repo = PlaybackPersistenceRepository(db)
                val original = requireNotNull(repo.restoreActive())
                check(original.media.currentIndex == 1 && original.media.currentPositionMs == (if (drift) 5433L else 5432L))
                check(original.snapshot.currentEntryId == entry(2) && original.snapshot.repeatMode == "OFF")
                check(original.entries.map { it.queueEntryId } == queue.map(::entry))
                check(repo.prepareWaveContinuation(original, binding)?.session == wave)
                val retained = db.historyDao().recentForProfile(profile, 105).first().sortedBy { it.listeningEventId }
                check(retained.size == 100)
                retained.forEachIndexed { index, row ->
                    val n = index + 2
                    check(row.listeningEventId == event(n) && row.playedMs == played(n))
                    check(row.trackDurationMs == duration(n) && row.waveActivityId == null)
                }
                if (drift) {
                    val failed = requireNotNull(session).state.value
                    check(failed.migration == ProfileUpgradeCheck.Step.INCONCLUSIVE)
                    check(failed.queue == ProfileUpgradeCheck.Step.INCONCLUSIVE)
                    return
                }
                session?.state?.value?.let { status ->
                    check(status.migration == ProfileUpgradeCheck.Step.MATCH)
                    check(status.queue == ProfileUpgradeCheck.Step.MATCH && status.history == ProfileUpgradeCheck.Step.MATCH)
                    check(status.sync == ProfileUpgradeCheck.Step.WAITING)
                }
                val lost = when (coverage) {
                    Coverage.LOST_OUTBOX -> 201
                    Coverage.LOST_ALIAS -> 2
                    else -> null
                }
                if (lost != null) db.useWriterConnection { writer ->
                    writer.usePrepared("DELETE FROM local_mutation_outbox WHERE local_change_id=?1") {
                        it.bindText(1, event(lost))
                        it.step()
                    }
                }
                val expected = (1..101).map { event(it) } +
                    if (withOutbox && lost != 201) listOf(event(201)) else emptyList()
                check(sync(db, transport) == PortableAccountDataSyncOutcome.CONTINUE)
                check(transport.recordPages == 1 && transport.historyPages == (if (transport.pauseAtEnd) 1 else 0))
                check(transport.uploads.flatten().sorted() == expected)
                if (session != null) check(session.state.value.sync == ProfileUpgradeCheck.Step.WAITING)
                if (transport.pauseAtEnd) {
                    val active = requireNotNull(session)
                    val fresh = object : PortableAccountDataTransport {
                        override suspend fun upload(accountId: String, records: List<PortableDataRecord>) =
                            transport.upload(accountId, records)
                        override suspend fun download(accountId: String, source: String, after: PortableDataCursor): PortableDataPage =
                            error("Unexpected download during final upload")
                    }
                    val outcome = PortableAccountDataSync(PortableAccountDataRepository(db), fresh).run(account, profile)
                    check(outcome == PortableAccountDataSyncOutcome.COMPLETE && fresh.waveActivitySupported == null)
                    check(transport.uploads.flatten().size == expected.size + 4)
                    active.completed(db, account, profile, lease, fresh.waveActivitySupported)
                    check(active.state.value.sync == ProfileUpgradeCheck.Step.INCONCLUSIVE)
                    return
                }
                check(sync(db, transport) == PortableAccountDataSyncOutcome.COMPLETE)
                check(transport.recordPages == 1 && transport.historyPages == 1)
                check(transport.uploads.flatten().size == expected.size + 4)
                val dao = db.portableAccountDao()
                val sources = PortableAccountDataCodec.sources + PortableAccountDataCodec.ARTIST_PREFERENCES_SOURCE
                check(sources.size == 7 && sources.all { dao.cursor(account, profile, "remote:$it")?.complete == true })
                check(dao.cursor(account, profile, "pass")?.complete == true)
                val local = PortableAccountDataRepository.localKinds.map { kind ->
                    requireNotNull(dao.cursor(account, profile, "local:$profile:$kind"))
                }
                check(local.size == 5 && local.all { it.complete })
                if (missingLocal) {
                    val active = requireNotNull(session)
                    val listens = local.single { it.source == "local:$profile:LISTENING" }
                    dao.putCursor(listens.copy(complete = false))
                    check(dao.cursor(account, profile, "pass")?.complete == true)
                    check(dao.cursor(account, profile, listens.source)?.complete == false)
                    active.completed(db, account, profile, lease, transport.waveActivitySupported)
                    check(active.state.value.sync == ProfileUpgradeCheck.Step.INCONCLUSIVE)
                    return
                }
                session?.completed(db, account, profile, lease, false)
                if (session != null) check(session.state.value.sync == ProfileUpgradeCheck.Step.WAITING)
                session?.completed(db, account, profile, lease, transport.waveActivitySupported)
                if (withOutbox) {
                    val active = requireNotNull(session)
                    for (n in listOf(1, 2, 201)) {
                        val matched = dao.listeningMatches(account, listOf(id(9500 + n)))
                        if (n == lost) check(matched.isEmpty()) else check(matched.single().recordId == event(n))
                    }
                    val result = if (lost == null) ProfileUpgradeCheck.Step.MATCH else ProfileUpgradeCheck.Step.INCONCLUSIVE
                    check(active.state.value.sync == result)
                    return
                }
                session?.state?.value?.let { status ->
                    check(status.sync == ProfileUpgradeCheck.Step.MATCH)
                    check(status.repeatSync == ProfileUpgradeCheck.Step.WAITING)
                }
                val revision = dao.latestRevision(account)
                if (progress == Progress.MOVED_BEFORE_SECOND_SYNC) {
                    db.queueDao().upsertSnapshot(original.snapshot.copy(currentPositionMs = 5433L))
                }
                check(sync(db, transport) == PortableAccountDataSyncOutcome.COMPLETE)
                check(transport.recordPages == 2 && transport.historyPages == 2)
                check(transport.uploads.flatten().size == 105 && dao.latestRevision(account) == revision)
                check(dao.listeningMatches(account, listOf(id(9001))).single().recordId == event(101))
                val visible = db.historyDao().accountPresentationPage(account, profile, null, null, 105)
                check(visible.map { it.listeningEventId } == (104 downTo 5).map { event(it) })
                session?.completed(db, account, profile, lease, transport.waveActivitySupported)
                if (progress == Progress.MOVED_BEFORE_SECOND_SYNC) {
                    check(requireNotNull(session).state.value.repeatSync == ProfileUpgradeCheck.Step.INCONCLUSIVE)
                    return
                }
                session?.state?.value?.let { status ->
                    check(status.repeatSync == ProfileUpgradeCheck.Step.MATCH)
                    check(status.extension == ProfileUpgradeCheck.Step.WAITING)
                }
                val tail = entry(queue.last())
                // The normal player cannot extend from the second of five items. Simulate reaching the tail.
                if (progress != Progress.PAUSED) {
                    db.queueDao().upsertSnapshot(original.snapshot.copy(currentEntryId = tail, currentPositionMs = 8910L))
                }
                if (progress == Progress.MOVED_BY_APPEND) db.useWriterConnection { writer ->
                    writer.usePrepared("""CREATE TRIGGER test_drift AFTER INSERT ON queue_entry BEGIN
                        UPDATE queue_snapshot SET current_position_ms = current_position_ms + 1 WHERE active_slot='ACTIVE';
                        END""") { it.step() }
                }
                val beforeAppend = requireNotNull(repo.restoreActive())
                val append = session?.let { WaveAppendCheck() }
                val added = repo.extendWave(wave.id.value, tail, queue.size, binding, online = false, appendCheck = append)
                check(added.single().localUserTrackRefId == track(3))
                if (session != null) session.extended(db, account, profile, lease, requireNotNull(append))
                if (progress == Progress.MOVED_BY_APPEND) {
                    check(requireNotNull(session).state.value.extension == ProfileUpgradeCheck.Step.INCONCLUSIVE)
                    check(requireNotNull(repo.restoreActive()).snapshot.currentPositionMs == 8911L)
                    return
                }
                if (session != null) check(session.state.value.extension == ProfileUpgradeCheck.Step.MATCH)
                check(repo.extendWave(wave.id.value, tail, queue.size, binding, online = false).isEmpty())
                val extended = requireNotNull(repo.restoreActive())
                check(extended.snapshot == beforeAppend.snapshot && extended.entries == original.entries + added)
            } finally {
                db.close()
            }
        } finally {
            session?.stop()
            context.deleteDatabase(name)
            check(!file.exists())
        }
        session?.state?.value?.let { status ->
            check(!status.enabled)
            check(listOf(status.migration, status.queue, status.history, status.sync, status.repeatSync,
                status.extension).all { it == ProfileUpgradeCheck.Step.WAITING })
        }
    }

    @Test fun v24OptedInChecksMigrationTwoSyncPassesAndWave(): Unit = runBlocking {
        exercise(enabled = true)
    }

    @Test fun v24OptedOutSkipsCaptureAndKeepsSameData(): Unit = runBlocking {
        exercise(enabled = false)
    }

    @Test fun oneMillisecondDriftCannotConfirmMigrationOrBlockOpening(): Unit = runBlocking {
        exercise(enabled = true, drift = true)
    }

    @Test fun completedPassCannotHideMissingLocalListeningCursor(): Unit = runBlocking {
        exercise(enabled = true, missingLocal = true)
    }

    @Test fun waveMayAdvanceAfterBothPausedSyncChecks(): Unit = runBlocking {
        exercise(enabled = true, progress = Progress.PLAYED_TO_TAIL)
    }

    @Test fun appendCannotHideOneMillisecondOfDrift(): Unit = runBlocking {
        exercise(enabled = true, progress = Progress.MOVED_BY_APPEND)
    }

    @Test fun repeatSyncStillRequiresTheOriginalPausedPosition(): Unit = runBlocking {
        exercise(enabled = true, progress = Progress.MOVED_BEFORE_SECOND_SYNC)
    }

    @Test fun outboxAndRetainedAliasesSurviveSync(): Unit = runBlocking {
        exercise(enabled = true, coverage = Coverage.OUTBOX)
    }

    @Test fun missingOutboxOnlyListenCannotPassSync(): Unit = runBlocking {
        exercise(enabled = true, coverage = Coverage.LOST_OUTBOX)
    }

    @Test fun retainedListenCannotLoseItsJournalAlias(): Unit = runBlocking {
        exercise(enabled = true, coverage = Coverage.LOST_ALIAS)
    }

    @Test fun uploadOnlyContinuationCannotProveWaveSupport(): Unit = runBlocking {
        exercise(enabled = true, coverage = Coverage.UPLOAD_ONLY)
    }
}
