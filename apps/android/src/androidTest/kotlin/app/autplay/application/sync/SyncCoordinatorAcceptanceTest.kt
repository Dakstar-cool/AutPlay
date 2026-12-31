package app.autplay.application.sync

import android.util.Base64
import androidx.room3.Room
import androidx.room3.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.DeviceArtistExclusion
import app.autplay.data.local.MomentEntry
import app.autplay.data.local.MomentPlaylist
import app.autplay.data.local.entity.JournalLineageEntity
import app.autplay.data.local.entity.SyncCursorEntity
import app.autplay.data.local.entity.SyncBootstrapStateEntity
import app.autplay.data.local.entity.OfflineJournalEventEntity
import app.autplay.data.local.entity.PlaylistEntity
import app.autplay.data.local.entity.TrackSearchContentEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.local.entity.WaveQuestionDisplayEntity
import app.autplay.data.local.entity.WaveQuestionEntity
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionRequiredException
import app.autplay.application.library.AddLocalTrackCommand
import app.autplay.application.library.AddLocalTrackResult
import app.autplay.application.library.LocalLibraryCommandRepository
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.artist.ArtistId
import app.autplay.application.artist.ArtistKey
import app.autplay.application.artist.ArtistCreditId
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.search.LocalTrackSearchRepository
import app.autplay.application.search.SafeFtsQueryBuilder
import app.autplay.application.recommendation.selectSongRefs
import app.autplay.application.recommendation.ActivityListening
import app.autplay.application.recommendation.PlaylistAnalysis
import app.autplay.application.recommendation.PlaylistWaveWeights
import app.autplay.application.recommendation.rankActivityTracks
import app.autplay.application.portableaccount.PortableAccountDataRepository
import app.autplay.application.portableaccount.ArtistExclusionRule
import app.autplay.application.portableaccount.PortableAccountDataCodec
import app.autplay.application.portableaccount.PortableDataPage
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.ServerId
import app.autplay.domain.UserId
import app.autplay.application.server.RemoteHistoryEntry
import app.autplay.application.server.RemoteHistoryPage
import java.io.IOException
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** Real Room/API26 acceptance seams for cursor atomicity and profile isolation. */
@RunWith(AndroidJUnit4::class)
class SyncCoordinatorAcceptanceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val db = Room.inMemoryDatabaseBuilder<AutPlayDatabase>(context).setDriver(BundledSQLiteDriver()).build()
    private val profile = ServerProfileId("11111111-1111-4111-8111-111111111111")
    private val otherProfile = ServerProfileId("22222222-2222-4222-8222-222222222222")
    private val binding = ClientEventBinding(UserId("33333333-3333-4333-8333-333333333333"), DeviceId("44444444-4444-4444-8444-444444444444"), profile, LocalId("55555555-5555-4555-8555-555555555555"))
    @After fun close() = db.close()

    @Test fun openStatusUpdatesForBindingBootstrapFailureAndSuccess() = runBlocking {
        val updates = kotlinx.coroutines.channels.Channel<SyncStatus>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val collector = launch { SyncStatusRepository(db).observe(binding).collect { updates.send(it) } }
        suspend fun nextMatching(predicate: (SyncStatus) -> Boolean): SyncStatus = kotlinx.coroutines.withTimeout(5_000) {
            suspend fun next(): SyncStatus = updates.receive().also {
                assertFalse(it.lastErrorCode == "OTHER_PROFILE_ERROR" || it.lastSuccessAtMs == 999L)
            }
            var status = next()
            while (!predicate(status)) status = next()
            status
        }
        try {
            nextMatching { it.bootstrapState == "NOT_BOUND" }
            seed(profile, "cursor-a")
            nextMatching { it.bootstrapState == "READY" }
            val cursor = requireNotNull(db.syncDao().cursor(profile.value))
            db.syncDao().upsertCursor(cursor.copy(bootstrapState = "RESET_REQUIRED"))
            nextMatching { it.bootstrapState == "RESET_REQUIRED" }
            db.syncDao().upsertRuntimeStatus(app.autplay.data.local.entity.SyncRuntimeStatusEntity(
                profile.value, "NETWORK_UNAVAILABLE", 10, null))
            nextMatching { it.lastErrorCode == "NETWORK_UNAVAILABLE" }
            db.syncDao().upsertRuntimeStatus(app.autplay.data.local.entity.SyncRuntimeStatusEntity(
                otherProfile.value, "OTHER_PROFILE_ERROR", 20, 999))
            db.syncDao().upsertRuntimeStatus(app.autplay.data.local.entity.SyncRuntimeStatusEntity(
                profile.value, null, 30, 30))
            val success = nextMatching { it.lastSuccessAtMs == 30L }
            assertEquals(null, success.lastErrorCode)
            assertEquals(0, success.pending)
        } finally { collector.cancelAndJoin(); updates.close() }
    }

    @Test fun nativeAndPortableReplayShareOneWaveOutcomeAcrossTwoDatabases(): Unit = runBlocking {
        val name = "wave-sender-${System.nanoTime()}.db"
        val source = AutPlayDatabase.open(context, name)
        try {
            val now = System.currentTimeMillis()
            val sender = binding.copy(serverProfileId = otherProfile, deviceId = DeviceId(UUID.randomUUID().toString()),
                journalEpoch = LocalId.random())
            val account = binding.userId.value
            val original = LocalId.random()
            val target = LocalId.random()
            val ref = UUID.randomUUID().toString()
            val track = UserTrackRefEntity(original.value, ref, null, null, "UNRESOLVED",
                "Song", null, null, null, null, "CLEAN", null, 0, 1, 1, null, otherProfile.value)
            source.libraryDao().upsertTrackRef(track)
            db.libraryDao().upsertTrackRef(track.copy(localUserTrackRefId = target.value, serverProfileId = profile.value))
            seed(profile, "initial")
            val outgoing = PortableAccountDataRepository(source)
            val incoming = PortableAccountDataRepository(db)
            outgoing.persistOwnership(account, otherProfile.value)
            incoming.persistOwnership(account, profile.value)
            val library = LibraryVerticalSliceRepository(source)
            val events = mutableListOf<RemoteEvent>()
            suspend fun listen(activity: String, reason: String, played: Long, excluded: Boolean = false) {
                val id = LocalId.random()
                library.recordListening(sender, id, original, played, 180_000, excluded, "WAVE",
                    now = now, startedAtMs = now - 900_000L + events.size * 180_000L, waveActivityId = activity,
                    waveSessionId = LocalId.random().value, waveMetadataRevision = 17, waveEndReason = reason)
                val fact = requireNotNull(source.journalDao().event(id.value))
                assertEquals(!excluded, fact.payloadJson.contains("\"wave_activity\""))
                events += RemoteEvent(fact.eventId, fact.deviceSequence, fact.eventType, fact.schemaVersion, fact.payloadJson)
            }
            listen("sleep", "MANUAL_NEXT", 4_000)
            listen("sleep", "MANUAL_NEXT", 0)
            listen("sleep", "SLEEP_TIMER", 2_000)
            listen("calm", "AUTO", 160_000)
            listen("sleep", "MANUAL_NEXT", 1_000, excluded = true)
            val scope = requireNotNull(source.portableAccountDao().scope(otherProfile.value))
            assertTrue(outgoing.capturePage(account, otherProfile.value, scope, "LISTENING"))
            val records = requireNotNull(outgoing.uploadPage(account, otherProfile.value)).records
            assertEquals(4, records.count { "wave_activity" in it.document })
            val candidates = listOf(target.value, LocalId.random().value, LocalId.random().value)
            val expected = source.historyDao().activityListens(otherProfile.value, 0, now, null)
            val expectedScores = ActivityListening.preferences(expected, now)
            assertTrue(expectedScores.getValue("calm") > expectedScores.getValue("sleep"))
            suspend fun compare() {
                val rows = db.historyDao().activityListens(profile.value, 0, now, null)
                assertEquals(expected.map { it.copy(refId = target.value) }, rows)
                assertEquals(expectedScores, ActivityListening.preferences(rows, now))
                assertEquals(2.0, ActivityListening.penalties(rows, "sleep", now).getValue(target.value), .01)
                assertEquals(target.value, db.rankActivityTracks(profile.value, "sleep", candidates, now).last())
                assertEquals(candidates, db.rankActivityTracks(profile.value, "calm", candidates, now))
                assertEquals(candidates, db.rankActivityTracks(otherProfile.value, "sleep", candidates, now))
            }
            suspend fun pull(page: List<RemoteEvent>) {
                val reply = PullPage(UUID.randomUUID().toString(), false, page)
                assertTrue(SyncCoordinator(db, FakeTransport(pull = reply)).run(binding))
            }
            repeat(2) {
                pull(events.take(2))
                assertTrue(db.libraryDao().recentlyPlayedWaveRecordings(profile.value, 0, now, "", 10).isEmpty())
                assertEquals(2, db.historyDao().activityListens(profile.value, 0, now, "sleep").size)
                assertEquals(null, db.libraryDao().preference(target.value))
            }
            assertEquals(17L, db.historyDao().event(events.first().eventId)?.waveMetadataRevision)
            repeat(2) {
                incoming.applyPage(account, profile.value, "records", PortableDataPage(account, records, null, null))
                compare()
                pull(events)
                compare()
            }
            db.libraryDao().upsertPreference(app.autplay.data.local.entity.UserTrackPreferenceEntity(
                target.value, "NEUTRAL", null, true, "CLEAN", 0, now, profile.value))
            assertTrue(db.historyDao().activityListens(profile.value, 0, now, null).isEmpty())
        } finally {
            source.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun replayOfEvictedListenDoesNotIncreaseRecommendationTime() = runBlocking {
        val name = "wave-sync-${System.nanoTime()}.db"
        val database = AutPlayDatabase.open(context, name)
        try {
            seed(profile, "before-listening", database)
            val ref = UUID.randomUUID().toString()
            val local = UUID.randomUUID().toString()
            database.libraryDao().upsertTrackRef(UserTrackRefEntity(local, ref, null, null, "UNRESOLVED",
                "Song", null, null, null, null, "CLEAN", null, 0, 1, 1, null, profile.value))
            val start = System.currentTimeMillis() - 150_000L
            val events = (1L..101L).map { seq ->
                RemoteEvent(UUID.randomUUID().toString(), seq, "LISTENING_EVENT_RECORDED", 1,
                    """{"local_user_track_ref_id":"$ref","server_user_track_ref_id":null,"started_at_ms":${start + seq * 1000},"played_ms":1000}""")
            }
            for (page in events.chunked(50) + listOf(events.take(1))) {
                val coordinator = SyncCoordinator(database, FakeTransport(pull = PullPage(UUID.randomUUID().toString(), false, page)))
                assertTrue(coordinator.run(binding))
            }
            assertNull(database.historyDao().event(events.first().eventId))
            assertTrue(database.syncDao().isServerEventApplied(profile.value, events.first().eventId))
            assertEquals(101_000L, database.historyDao().ownerListenedMs(profile.value, System.currentTimeMillis()))
            assertEquals(1_000L, database.useWriterConnection { connection ->
                connection.usePrepared("SELECT sum(played_ms) FROM recommendation_listen") { row ->
                    check(row.step())
                    row.getLong(0)
                }
            })
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
        Unit
    }

    @Test fun aRemoteMusicResetClearsTheOfflineJournalBeforeAcknowledging() = runBlocking {
        seed(profile, "before-reset")
        val account = binding.userId.value
        val portable = PortableAccountDataRepository(db)
        portable.persistOwnership(account, profile.value)
        val rule = ArtistExclusionRule("mb:458a5c4c-f705-43d9-b1fa-17bcc996fdfd", 1, true)
        portable.mergeRecords(account, listOf(PortableAccountDataCodec.checked(
            rule.recordId(account), "ARTIST_EXCLUSION", rule.document(),
        )))
        assertNotNull(portable.exclusionPage(account, profile.value))
        val list = MomentPlaylist(profile.value, "list", "Sets", "SETS", 45, 1)
        val clip = MomentEntry(profile.value, "clip", list.id, "track", null, "sha256:${"a".repeat(64)}", 5000, 15000, 1, 2)
        for (scope in listOf(profile, otherProfile)) {
            db.artistExclusions().put(DeviceArtistExclusion(scope.value, "local", null, null, "Artist", 1, true))
            db.momentDao().put(list.copy(profile = scope.value))
            db.momentDao().put(clip.copy(profile = scope.value))
        }
        val pending = pending(1)
        db.journalDao().insert(pending)
        val own = UserTrackRefEntity("owned", null, null, null, "UNRESOLVED", "Song", null, null, null,
            null, "LOCAL_ONLY", null, 0, 1, 1, null, profile.value)
        db.libraryDao().upsertTrackRef(own)
        db.libraryDao().upsertTrackRef(own.copy(localUserTrackRefId = "other", serverProfileId = otherProfile.value))
        for ((scope, ref) in listOf(profile.value to "owned", otherProfile.value to "other")) {
            db.libraryDao().setWaveQuestionDisplay(WaveQuestionDisplayEntity(scope, ref, "r:$ref"))
            // A quiet queue has no track FK, so deleting user_track_ref alone is insufficient.
            db.libraryDao().setWaveQuestion(WaveQuestionEntity(
                scope, "quiet", 3, 1, 0, null, null, null, "running", null))
        }
        db.useWriterConnection { connection ->
            connection.usePrepared("""
                INSERT INTO recommendation_listen (server_profile_id,listening_event_id,local_user_track_ref_id,
                    started_at_ms,played_ms,event_origin)
                VALUES (?, 'event1', 'owned', 1, 1000, 'ORGANIC'), (?, 'event2', 'other', 1, 1000, 'ORGANIC')
            """) { row ->
                row.bindText(1, profile.value)
                row.bindText(2, otherProfile.value)
                row.step()
            }
        }
        val operation = "c0000000-0000-4000-8000-000000000001"
        val methods = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.encodedPath == "/api/v1/account/music-reset")
            methods += request.method
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body("""{"reset_id":"$operation","pending":${request.method == "GET"}}"""
                    .toResponseBody("application/json".toMediaType())).build()
        }.build()
        val transport = OkHttpSyncTransport("https://sona.example/api/v1", StaticCredentialStore("test-access", profile), client)
        var stops = 0
        val reset = MusicAccountReset(db, transport) { stops++ }
        val recovered = reset.recover(binding)
        assertTrue(recovered.journalEpoch != binding.journalEpoch)
        assertEquals(recovered.journalEpoch?.value, db.syncDao().cursor(profile.value)?.journalEpoch)
        assertNull(db.journalDao().event(pending.eventId))
        assertNull(portable.exclusionPage(account, profile.value))
        assertTrue(db.artistExclusions().rules(profile.value).isEmpty())
        assertEquals("local", db.artistExclusions().rules(otherProfile.value).single().artistId)
        assertNull(db.momentDao().playlist(profile.value, list.id))
        assertNull(db.momentDao().entry(profile.value, clip.id))
        assertEquals(list.copy(profile = otherProfile.value), db.momentDao().playlist(otherProfile.value, list.id))
        assertEquals(clip.copy(profile = otherProfile.value), db.momentDao().entry(otherProfile.value, clip.id))
        assertNull(db.libraryDao().trackRef("owned"))
        assertNotNull(db.libraryDao().trackRef("other"))
        assertNull(db.libraryDao().waveQuestionDisplay(profile.value))
        assertNull(db.libraryDao().waveQuestion(profile.value))
        assertEquals("other", db.libraryDao().waveQuestionDisplay(otherProfile.value)?.refId)
        assertEquals("quiet", db.libraryDao().waveQuestion(otherProfile.value)?.snapshot)
        db.useWriterConnection { connection ->
            connection.usePrepared("SELECT server_profile_id FROM recommendation_listen") { rows ->
                assertTrue(rows.step())
                assertEquals(otherProfile.value, rows.getText(0))
                assertFalse(rows.step())
            }
        }
        assertEquals(recovered, reset.recover(binding))
        assertEquals(1, stops)
        assertEquals(listOf("GET", "PUT", "GET", "PUT"), methods)
    }

    @Test fun failedEmptyJournalKeepsPreviousSuccessfulExchange() = runBlocking {
        seed(profile, "cursor-a")
        var now = 100L
        var online = true
        val transport = object : SyncTransport by FakeTransport() {
            override suspend fun pull(binding: ClientEventBinding, cursor: String?): PullPage {
                if (!online) throw java.io.IOException()
                return PullPage("cursor-b", false, emptyList())
            }
        }
        val coordinator = SyncCoordinator(db, transport, nowMs = { now })
        assertTrue(coordinator.run(binding))
        now = 200
        online = false
        assertTrue(runCatching { coordinator.run(binding) }.exceptionOrNull() is java.io.IOException)
        val failed = SyncStatusRepository(db).observe(binding).first()
        assertEquals(0, failed.pending)
        assertEquals(100L, failed.lastSuccessAtMs)
        assertEquals(200L, failed.lastAttemptAtMs)
        assertEquals("NETWORK_INTERRUPTED", failed.lastErrorCode)
        assertFalse(failed.serverUnavailable)
        now = 300
        online = true
        assertTrue(coordinator.run(binding))
        val recovered = SyncStatusRepository(db).observe(binding).first()
        assertEquals(300L, recovered.lastSuccessAtMs)
        assertNull(recovered.lastErrorCode)
    }

    @Test fun timeoutAndRetryRetainTheLastCompletedEmptyExchange() = runBlocking {
        seed(profile, "empty")
        val status = SyncStatusRepository(db).observe(binding)
        var now = 100L
        var interrupted = false
        val transport = object : SyncTransport by FakeTransport() {
            override suspend fun pull(binding: ClientEventBinding, cursor: String?): PullPage {
                now += 10
                if (interrupted) throw java.net.SocketTimeoutException()
                return PullPage("empty", false, emptyList())
            }
        }
        val coordinator = SyncCoordinator(db, transport, nowMs = { now })
        assertTrue(coordinator.run(binding))
        assertEquals(110L, status.first().lastSuccessAtMs)
        interrupted = true
        assertTrue(runCatching { coordinator.run(binding) }.exceptionOrNull() is java.net.SocketTimeoutException)
        val failed = status.first()
        assertTrue(failed.timedOut)
        assertFalse(failed.serverUnavailable)
        assertFalse(failed.sessionRequired)
        assertEquals(110L, failed.lastSuccessAtMs)
        interrupted = false
        assertTrue(coordinator.run(binding))
        assertEquals(130L, status.first().lastSuccessAtMs)
        assertNull(status.first().lastErrorCode)
    }

    @Test fun earlierPageOrFailureCannotOverwriteNewerAttemptInTheSameMillisecond() = runBlocking {
        seed(profile, "initial")
        for (fail in listOf(false, true)) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val slow = object : SyncTransport by FakeTransport() {
                override suspend fun pull(binding: ClientEventBinding, cursor: String?): PullPage {
                    entered.complete(Unit)
                    release.await()
                    if (fail) throw java.net.SocketTimeoutException()
                    return PullPage("obsolete", false, emptyList())
                }
            }
            val pending = async { SyncCoordinator(db, slow, nowMs = { 100 }).runForWorker(binding) }
            try {
                kotlinx.coroutines.withTimeout(5_000) { entered.await() }
                assertTrue(SyncCoordinator(db, FakeTransport(), nowMs = { 100 }).run(binding))
            } finally { release.complete(Unit) }
            assertEquals(SyncRunOutcome.SUPERSEDED, pending.await())
            assertEquals("next", db.syncDao().cursor(profile.value)?.opaqueCursor)
            val result = SyncStatusRepository(db).observe(binding).first()
            assertEquals(100L, result.lastSuccessAtMs)
            assertNull(result.lastErrorCode)
        }
    }

    @Test fun retiredBindingCannotPublishAnErrorOrReadAnotherOwnersSuccess() = runBlocking {
        seed(profile, "initial")
        assertTrue(SyncCoordinator(db, FakeTransport(), nowMs = { 100 }).run(binding))
        val retired = object : SyncTransport by FakeTransport() {
            var active = true
            override suspend fun checkCurrentBinding() = check(active) { "SYNC_PROFILE_NOT_ACTIVE" }
            override suspend fun pull(binding: ClientEventBinding, cursor: String?): PullPage {
                active = false
                throw java.net.SocketTimeoutException()
            }
        }
        assertEquals("SYNC_PROFILE_NOT_ACTIVE",
            runCatching { SyncCoordinator(db, retired, nowMs = { 200 }).run(binding) }.exceptionOrNull()?.message)
        val result = SyncStatusRepository(db).observe(binding).first()
        assertEquals(100L, result.lastAttemptAtMs)
        assertNull(result.lastErrorCode)
        val other = binding.copy(userId = UserId(UUID.randomUUID().toString()))
        assertNull(SyncStatusRepository(db).observe(other).first().lastSuccessAtMs)
    }

    @Test fun bindRecoversOnlyResetDeadLettersWithoutChangingIdentity() = runBlocking {
        seed(profile, "cursor-a")
        val recoverable = pending(1).copy(state = "DEAD_LETTER", lastErrorCode = "JOURNAL_RESET_REQUIRED")
        val unrelated = pending(2).copy(state = "DEAD_LETTER", lastErrorCode = "NETWORK_UNAVAILABLE")
        db.journalDao().insert(recoverable)
        db.journalDao().insert(unrelated)
        var bound = false
        val transport = object : SyncTransport by FakeTransport() {
            override suspend fun bind(binding: ClientEventBinding) { bound = true }
            override suspend fun push(binding: ClientEventBinding, events: List<OfflineJournalEventEntity>): List<SyncAck> {
                org.junit.Assert.assertTrue(bound)
                assertEquals(listOf(recoverable.eventId), events.map { it.eventId })
                org.junit.Assert.assertArrayEquals(recoverable.requestHash, events.single().requestHash)
                assertEquals(recoverable.payloadJson, events.single().payloadJson)
                assertEquals(recoverable.deviceSequence, events.single().deviceSequence)
                return emptyList()
            }
        }
        SyncCoordinator(db, transport).run(binding)
        assertEquals("PENDING", db.journalDao().event(recoverable.eventId)?.state)
        assertEquals("DEAD_LETTER", db.journalDao().event(unrelated.eventId)?.state)
    }

    @Test fun manualRetryRestoresInterruptedSequenceWithoutChangingWireIdentity() = runBlocking {
        seed(profile, "cursor-a")
        val first = pending(411).copy(state = "DEAD_LETTER", attemptCount = 8, lastErrorCode = "NETWORK_UNAVAILABLE")
        val later = pending(412).copy(nextAttemptAtMs = 20_000, lastErrorCode = "DEVICE_SEQUENCE_GAP")
        val rejected = pending(413).copy(state = "DEAD_LETTER", lastErrorCode = "REQUEST_VALIDATION_FAILED")
        val otherBinding = binding.copy(
            deviceId = DeviceId("44444444-4444-4444-8444-444444444445"),
            serverProfileId = otherProfile,
            journalEpoch = LocalId("55555555-5555-4555-8555-555555555556"),
        )
        seedSecondDevice(db, otherBinding, 1)
        val other = pending(4).copy(
            journalLineageId = requireNotNull(db.syncDao().cursor(otherProfile.value)).journalLineageId,
            deviceId = otherBinding.deviceId.value,
            serverProfileId = otherProfile.value,
            state = "DEAD_LETTER",
            lastErrorCode = "NETWORK_UNAVAILABLE",
        )
        listOf(first, later, rejected, other).forEach { db.journalDao().insert(it) }

        SyncBindingInitializer(db).retryInterruptedEvents(binding)

        val recovered = db.journalDao().nextPending(first.journalLineageId, 10, 100)
        assertEquals(listOf(first.eventId, later.eventId), recovered.map { it.eventId })
        recovered.zip(listOf(first, later)).forEach { (saved, original) ->
            assertEquals(original.deviceSequence, saved.deviceSequence)
            assertEquals(original.payloadJson, saved.payloadJson)
            org.junit.Assert.assertArrayEquals(original.requestHash, saved.requestHash)
            assertEquals(0, saved.attemptCount)
            assertNull(saved.lastErrorCode)
        }
        assertEquals("DEAD_LETTER", db.journalDao().event(rejected.eventId)?.state)
        assertEquals("DEAD_LETTER", db.journalDao().event(other.eventId)?.state)
    }

    @Test fun failedBindingPreservesDeadLettersAndNeverPushes() = runBlocking {
        seed(profile, "cursor-a")
        val event = pending(1).copy(state = "DEAD_LETTER", lastErrorCode = "JOURNAL_RESET_REQUIRED")
        db.journalDao().insert(event)
        val transport = object : SyncTransport by FakeTransport() {
            override suspend fun bind(binding: ClientEventBinding) { error("SYNC_BINDING_MISMATCH") }
            override suspend fun push(binding: ClientEventBinding, events: List<OfflineJournalEventEntity>): List<SyncAck> = error("MUST_NOT_PUSH")
        }
        assertEquals("SYNC_BINDING_MISMATCH", runCatching { SyncCoordinator(db, transport).run(binding) }.exceptionOrNull()?.message)
        assertEquals("DEAD_LETTER", db.journalDao().event(event.eventId)?.state)
        org.junit.Assert.assertArrayEquals(event.requestHash, db.journalDao().event(event.eventId)?.requestHash)
    }

    @Test fun resetAcknowledgementPreservesPendingIntent() = runBlocking {
        seed(profile, "cursor-a")
        val event = pending(1)
        db.journalDao().insert(event)
        val transport = FakeTransport(acks = listOf(SyncAck(event.eventId, "REJECTED", errorCode = "JOURNAL_RESET_REQUIRED")))
        assertEquals("JOURNAL_RESET_REQUIRED", runCatching { SyncCoordinator(db, transport).run(binding) }.exceptionOrNull()?.message)
        val saved = db.journalDao().event(event.eventId)!!
        assertEquals("PENDING", saved.state)
        assertEquals(event.attemptCount, saved.attemptCount)
        org.junit.Assert.assertArrayEquals(event.requestHash, saved.requestHash)
    }

    @Test fun unknownPageIsDeferredWithoutCursorAdvance() = runBlocking {
        seed(profile, "cursor-a")
        val coordinator = SyncCoordinator(db, FakeTransport(pull = PullPage("cursor-b", false, listOf(RemoteEvent("66666666-6666-4666-8666-666666666666", 1, "FUTURE_EVENT", 99, "{}")))))
        coordinator.run(binding)
        assertEquals("cursor-a", db.syncDao().cursor(profile.value)?.opaqueCursor)
        assertNotNull(db.syncDao().runtimeStatus(profile.value))
    }

    @Test fun collectionImportAppliesPreviouslyDeferredEvents() = runBlocking {
        seed(profile, "before-import")
        val track = UUID.randomUUID().toString()
        val playlist = UUID.randomUUID().toString()
        val entry = UUID.randomUUID().toString()
        fun projected(sequence: Long, type: String, id: String, payload: String) = RemoteEvent(
            UUID.randomUUID().toString(), sequence, "EXTERNAL_COLLECTION_PROJECTED", 1, payload, type, id, 1,
        )
        val events = listOf(
            projected(1, "USER_TRACK_REF", track, """{"title":"Imported track","artist":"Artist"}"""),
            projected(2, "LIBRARY_ENTRY", UUID.randomUUID().toString(),
                """{"server_user_track_ref_id":"$track","source":"IMPORT","availability_status":"PENDING","personal_save":true}"""),
            projected(3, "USER_TRACK_PREFERENCE", track,
                """{"server_user_track_ref_id":"$track","preference":"LIKED","excluded_from_taste":true}"""),
            projected(4, "PLAYLIST", playlist, """{"name":"Imported playlist"}"""),
            projected(5, "PLAYLIST_ENTRY", entry,
                """{"server_playlist_id":"$playlist","server_user_track_ref_id":"$track","position_key":"00000000:$entry"}"""),
        )
        val unsupported = events.map { it.copy(schemaVersion = 2) }
        val beforeUpgrade = SyncCoordinator(db, FakeTransport(pull = PullPage("after-import", false, unsupported)))
        assertEquals(SyncRunOutcome.RETRY, beforeUpgrade.runForWorker(binding))
        assertEquals("before-import", db.syncDao().cursor(profile.value)?.opaqueCursor)

        val replay = SyncCoordinator(db, FakeTransport(pull = PullPage("after-import", false, events)))
        assertTrue(replay.run(binding))
        assertTrue(replay.run(binding))
        assertEquals("after-import", db.syncDao().cursor(profile.value)?.opaqueCursor)
        assertTrue(events.all { db.syncDao().isServerEventApplied(profile.value, it.eventId) })
        assertEquals(0, db.syncDao().clearDeferred(profile.value, events.map { it.eventId }))

        val imported = requireNotNull(db.libraryDao().trackRefByServerId(profile.value, track))
        assertEquals("Imported track", imported.rawTitle)
        assertEquals("PENDING", db.libraryDao().entryForTrack(imported.localUserTrackRefId)?.availabilityStatus)
        val like = requireNotNull(db.libraryDao().preference(imported.localUserTrackRefId))
        assertEquals("LIKED", like.preference)
        assertTrue(like.excludedFromTaste)
        val saved = requireNotNull(db.playlistDao().playlistByServerId(profile.value, playlist))
        assertEquals("Imported playlist", saved.name)
        val member = db.playlistDao().activeEntryList(saved.localPlaylistId, 10).single()
        assertEquals(imported.localUserTrackRefId, member.localUserTrackRefId)
        assertEquals("00000000:$entry", member.positionKey)
    }

    @Test fun invalidCursorPreservesPendingJournalAndRequestsReset() = runBlocking {
        seed(profile, "cursor-a")
        db.journalDao().insert(OfflineJournalEventEntity("99999999-9999-4999-8999-999999999999", "77777777-7777-4777-8777-777777777777", "99999999-9999-4999-8999-999999999999", binding.userId.value, binding.deviceId.value, profile.value, 1, "USER_TRACK_REF_CREATED", 1, "USER_TRACK_REF", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", null, null, "{}", byteArrayOf(1), 1, "PENDING", 0, null, null, null, null, null))
        val coordinator = SyncCoordinator(db, FakeTransport(throwInvalidCursor = true))
        coordinator.run(binding)
        assertEquals("RESET_REQUIRED", db.syncDao().cursor(profile.value)?.bootstrapState)
        assertEquals("PENDING", db.journalDao().event("99999999-9999-4999-8999-999999999999")?.state)
    }

    @Test fun profileStateIsIsolated() = runBlocking {
        seed(profile, "one"); seed(otherProfile, "two")
        SyncCoordinator(db, FakeTransport(pull = PullPage("next", false, emptyList()))).run(binding)
        assertEquals("next", db.syncDao().cursor(profile.value)?.opaqueCursor)
        assertEquals("two", db.syncDao().cursor(otherProfile.value)?.opaqueCursor)
    }

    @Test fun duplicateOriginalConflictLeavesJournalRecoverable() = runBlocking {
        seed(profile, "cursor-a"); val event = pending(1)
        db.journalDao().insert(event)
        SyncCoordinator(db, FakeTransport(acks = listOf(SyncAck(event.eventId, "DUPLICATE", originalOutcome = "CONFLICT", errorCode = "STALE_VERSION", aggregateType = event.aggregateType, aggregateLocalId = event.aggregateLocalId)))).run(binding)
        assertEquals("CONFLICT", db.journalDao().event(event.eventId)?.state)
        assertEquals(1, db.syncDao().observeOpenConflictCount(profile.value).first())
    }

    @Test fun missingAcknowledgementsHoldBackLaterJournalSequences() = runBlocking {
        seed(profile, "cursor-a")
        (1L..101L).forEach { db.journalDao().insert(pending(it)) }
        val transport = FakeTransport()
        assertFalse(SyncCoordinator(db, transport, nowMs = { 1_000L }).run(binding))
        assertEquals((1L..100L).toList(), transport.sent.map { it.deviceSequence })
        assertEquals(listOf(100), transport.sentBatchSizes)
        assertEquals("PARTIAL_ACK", db.journalDao().event(pending(1).eventId)?.lastErrorCode)
        val unsent = requireNotNull(db.journalDao().event(pending(101).eventId))
        assertEquals("PENDING", unsent.state)
        assertEquals(0, unsent.attemptCount)
    }

    @Test fun validAcknowledgementsDrain101EventsWithOriginalIdentitiesAndHashes() = runBlocking {
        seed(profile, "cursor-a")
        val events = (1L..101L).map { pending(it).copy(aggregateType = "LISTENING_EVENT", eventType = "LISTENING_EVENT_RECORDED") }
        events.forEach { db.journalDao().insert(it) }
        val transport = FakeTransport(acks = events.map { event ->
            SyncAck(event.eventId, "APPLIED", aggregateType = event.aggregateType,
                aggregateLocalId = event.aggregateLocalId, aggregateServerId = event.eventId, serverRowVersion = 1)
        })
        org.junit.Assert.assertTrue(SyncCoordinator(db, transport).run(binding))
        assertEquals(listOf(100, 1), transport.sentBatchSizes)
        assertEquals(events.map { it.eventId }, transport.sent.map { it.eventId })
        // Successful compaction retains the safety window of the last 100 acknowledgements.
        assertEquals(null, db.journalDao().event(events.first().eventId))
        events.drop(1).forEach { original ->
            val persisted = requireNotNull(db.journalDao().event(original.eventId))
            assertEquals("ACKED", persisted.state)
            org.junit.Assert.assertArrayEquals(original.requestHash, persisted.requestHash)
        }
    }

    @Test fun replacementCannotFinishWhilePreviousWorkerStillOwnsALease() = runBlocking {
        seed(profile, "cursor-a")
        val event = pending(1).copy(aggregateType = "LISTENING_EVENT", eventType = "LISTENING_EVENT_RECORDED",
            state = "SENDING", attemptCount = 1, leaseToken = "previous-worker", leaseExpiresAtMs = 10_000)
        db.journalDao().insert(event)
        val transport = FakeTransport(acks = listOf(SyncAck(event.eventId, "APPLIED",
            aggregateType = event.aggregateType, aggregateLocalId = event.aggregateLocalId,
            aggregateServerId = event.eventId, serverRowVersion = 1)))
        val coordinator = SyncCoordinator(db, transport, nowMs = { 1_000 })
        assertFalse(coordinator.run(binding))
        val sending = requireNotNull(db.journalDao().event(event.eventId))
        assertEquals("SENDING", sending.state)
        assertEquals(1, sending.attemptCount)
        assertEquals("previous-worker", sending.leaseToken)
        assertEquals(0, transport.sent.size)
        assertEquals("PUSH_DRAIN_PENDING", db.syncDao().runtimeStatus(profile.value)?.lastErrorCode)
        assertNull(SyncStatusRepository(db).observe(binding).first().lastSuccessAtMs)
        db.journalDao().releaseCancelledLease(event.journalLineageId, "previous-worker")
        assertEquals(true, coordinator.run(binding))
        val acknowledged = requireNotNull(db.journalDao().event(event.eventId))
        assertEquals("ACKED", acknowledged.state)
        org.junit.Assert.assertArrayEquals(event.requestHash, acknowledged.requestHash)
        assertEquals(listOf(event.eventId), transport.sent.map { it.eventId })
    }

    @Test fun cancelledPushReleasesLeaseWithoutSpendingRetryBudgetOrChangingIdentity() = runBlocking {
        seed(profile, "cursor-a")
        val event = pending(1)
        db.journalDao().insert(event)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val transport = object : SyncTransport by FakeTransport() {
            override suspend fun push(binding: ClientEventBinding, events: List<OfflineJournalEventEntity>): List<SyncAck> {
                entered.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            SyncCoordinator(db, transport).run(binding)
        }
        try {
            kotlinx.coroutines.withTimeout(5_000) { entered.await() }
            assertEquals("SENDING", db.journalDao().event(event.eventId)?.state)
            kotlinx.coroutines.withTimeout(5_000) { job.cancelAndJoin() }
            val restored = requireNotNull(db.journalDao().event(event.eventId))
            assertEquals("PENDING", restored.state)
            assertEquals(0, restored.attemptCount)
            assertEquals(null, restored.leaseToken)
            assertEquals(null, restored.lastErrorCode)
            org.junit.Assert.assertArrayEquals(event.requestHash, restored.requestHash)
        } finally { job.cancelAndJoin() }
    }

    @Test fun socketOutagesThenPartialAckDoNotExhaustEventBudget() = runBlocking {
        seed(profile, "cursor-a")
        val event = pending(1).copy(aggregateType = "LISTENING_EVENT", eventType = "LISTENING_EVENT_RECORDED")
        db.journalDao().insert(event)
        var clock = 1_000L
        val offline = object : SyncTransport by FakeTransport() {
            override suspend fun push(binding: ClientEventBinding, events: List<OfflineJournalEventEntity>): List<SyncAck> {
                if (clock == 1_000L) throw java.net.SocketTimeoutException()
                throw java.net.SocketException("reset")
            }
        }
        val interrupted = SyncCoordinator(db, offline, nowMs = { clock })
        repeat(SyncAttemptPolicy.MAX_ATTEMPTS - 1) {
            assertTrue(runCatching { interrupted.run(binding) }.exceptionOrNull() is IOException)
            val retained = requireNotNull(db.journalDao().event(event.eventId))
            assertEquals("PENDING", retained.state)
            assertEquals(0, retained.attemptCount)
            assertNull(retained.nextAttemptAtMs)
            assertNull(retained.leaseToken)
            clock++
        }
        assertTrue(SyncStatusRepository(db).observe(binding).first().serverUnavailable)
        val partial = SyncCoordinator(db, FakeTransport(), nowMs = { clock })
        assertEquals(SyncRunOutcome.RETRY, partial.runForWorker(binding))
        val waiting = requireNotNull(db.journalDao().event(event.eventId))
        assertEquals("PARTIAL_ACK", waiting.lastErrorCode)
        assertEquals("PENDING", waiting.state)
        assertEquals(1, waiting.attemptCount)
        clock = requireNotNull(waiting.nextAttemptAtMs) + 1
        val online = FakeTransport(acks = listOf(SyncAck(event.eventId, "APPLIED",
            aggregateType = event.aggregateType, aggregateLocalId = event.aggregateLocalId,
            aggregateServerId = event.eventId, serverRowVersion = 1)))
        assertTrue(SyncCoordinator(db, online, nowMs = { clock }).run(binding))
        assertEquals("ACKED", db.journalDao().event(event.eventId)?.state)
        org.junit.Assert.assertArrayEquals(event.requestHash, online.sent.single().requestHash)
    }

    @Test fun gatewayOutagePreservesEventBudgetAndResumesWithoutLosingIdentity() = runBlocking {
        seed(profile, "cursor-a")
        val event = pending(1).copy(aggregateType = "LISTENING_EVENT", eventType = "LISTENING_EVENT_RECORDED",
            attemptCount = SyncAttemptPolicy.MAX_ATTEMPTS - 1)
        db.journalDao().insert(event)
        val unavailable = object : SyncTransport by FakeTransport() {
            override suspend fun push(binding: ClientEventBinding, events: List<OfflineJournalEventEntity>): List<SyncAck> =
                error("SYNC_HTTP_503")
        }
        val status = SyncStatusRepository(db).observe(binding)
        val coordinator = SyncCoordinator(db, unavailable)
        repeat(2) {
            assertEquals("SYNC_HTTP_503", runCatching { coordinator.run(binding) }.exceptionOrNull()?.message)
            assertTrue(status.first().serverUnavailable)
            val retained = requireNotNull(db.journalDao().event(event.eventId))
            assertEquals("PENDING", retained.state)
            assertEquals(event.attemptCount, retained.attemptCount)
            assertNull(retained.leaseToken)
        }
        val online = FakeTransport(acks = listOf(SyncAck(event.eventId, "APPLIED",
            aggregateType = event.aggregateType, aggregateLocalId = event.aggregateLocalId,
            aggregateServerId = event.eventId, serverRowVersion = 1)))
        assertTrue(SyncCoordinator(db, online).run(binding))
        assertFalse(status.first().serverUnavailable)
        assertEquals("ACKED", db.journalDao().event(event.eventId)?.state)
        org.junit.Assert.assertArrayEquals(event.requestHash, online.sent.single().requestHash)
    }

    @Test fun serverAvailabilityTracksConnectionFailureAndRecoveryWithNetworkStillPresent() = runBlocking {
        seed(profile, "cursor-a")
        val transport = object : SyncTransport by FakeTransport() {
            override suspend fun pull(binding: ClientEventBinding, cursor: String?): PullPage {
                throw java.net.ConnectException()
            }
        }
        val status = SyncStatusRepository(db).observe(binding)
        val failed = runCatching { SyncCoordinator(db, transport).run(binding) }.exceptionOrNull()
        org.junit.Assert.assertTrue(failed is java.net.ConnectException)
        org.junit.Assert.assertTrue(status.first().serverUnavailable)
        SyncCoordinator(db, FakeTransport()).run(binding)
        assertFalse(status.first().serverUnavailable)
    }

    @Test fun sessionRequiredReleasesJournalWithoutConsumingRetryBudget() = runBlocking {
        seed(profile, "cursor-a")
        val event = pending(1)
        db.journalDao().insert(event)

        runCatching { SyncCoordinator(db, FakeTransport(throwSessionRequired = true)).run(binding) }

        val preserved = db.journalDao().event(event.eventId)!!
        assertEquals("PENDING", preserved.state)
        assertEquals(0, preserved.attemptCount)
        assertEquals("SESSION_REQUIRED", preserved.lastErrorCode)
    }

    @Test fun unacknowledgedImportIsNotAdoptedUnderAnotherLocalId() = runBlocking {
        seed(profile, "before-create")
        val create = pending(1).copy(state = "SENDING", attemptCount = 1, leaseToken = "sender", leaseExpiresAtMs = 10_000)
        db.journalDao().insert(create)
        val event = RemoteEvent(create.eventId, 1, create.eventType, 1, "{}", create.aggregateType, create.aggregateLocalId, 1)
        val transport = FakeTransport(pull = PullPage("after-create", false, listOf(event)))
        assertFalse(SyncCoordinator(db, transport, nowMs = { 1_000 }).run(binding))
        assertEquals("before-create", db.syncDao().cursor(profile.value)?.opaqueCursor)
        assertNull(db.libraryDao().trackRefByServerId(profile.value, create.aggregateLocalId))
    }

    @Test fun dirtyRemoteDeleteCreatesConflictWithoutOverwrite() = runBlocking {
        seed(profile, "cursor-a")
        val local = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"; val server = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        db.playlistDao().upsertPlaylist(PlaylistEntity(local, server, "Local name", null, "PRIVATE", "MANUAL", null, null, "DIRTY", 1, 1, 1, 1, null, profile.value))
        val event = RemoteEvent("cccccccc-cccc-4ccc-8ccc-cccccccccccc", 1, "AGGREGATE_DELETED", 1, "{}", "PLAYLIST", server, 2, "DELETE", "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
        SyncCoordinator(db, FakeTransport(pull = PullPage("next", false, listOf(event)))).run(binding)
        assertEquals("Local name", db.playlistDao().playlist(local)?.name)
        assertEquals("DIRTY", db.playlistDao().playlist(local)?.syncState)
        assertEquals(1, db.syncDao().observeOpenConflictCount(profile.value).first())
    }

    @Test fun reorderedPageRollsBackCursor() = runBlocking {
        seed(profile, "cursor-a")
        val events = listOf(RemoteEvent("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee", 2, "FUTURE", 99, "{}"), RemoteEvent("ffffffff-ffff-4fff-8fff-ffffffffffff", 1, "FUTURE", 99, "{}"))
        runCatching { SyncCoordinator(db, FakeTransport(pull = PullPage("next", false, events))).run(binding) }
        assertEquals("cursor-a", db.syncDao().cursor(profile.value)?.opaqueCursor)
    }

    @Test fun bootstrapCutsOverOnlyOnFinalPageAndKeepsPendingJournal() = runBlocking {
        seed(profile, "old-cursor")
        val pending = pending(1); db.journalDao().insert(pending)
        db.syncDao().upsertCursor(db.syncDao().cursor(profile.value)!!.copy(bootstrapState = "NOT_STARTED"))
        val server = "abababab-abab-4bab-8bab-abababababab"
        val aggregate = RemoteEvent(server, 0, "USER_TRACK_REF_CREATED", 1, "{\"title\":\"Remote\"}", "USER_TRACK_REF", server, 1)
        val delete = RemoteEvent("cdcdcdcd-cdcd-4dcd-8dcd-cdcdcdcdcdcd", 0, "AGGREGATE_DELETED", 1, "{}", "USER_TRACK_REF", server, 2, "DELETE", "dededede-dede-4ede-8ede-dededededede", 9_999)
        val fake = FakeTransport(bootstrapPages = listOf(BootstrapPage("efefefef-efef-4fef-8fef-efefefefefef", "page-two", null, true, listOf(aggregate)), BootstrapPage("efefefef-efef-4fef-8fef-efefefefefef", null, "final-cursor", false, listOf(delete))))
        val coordinator = SyncCoordinator(db, fake)
        coordinator.run(binding)
        // The coordinator deliberately drains bounded pages in one worker run; the cursor is
        // committed only after the second/final bootstrap page has applied atomically.
        assertEquals("final-cursor", db.syncDao().cursor(profile.value)?.opaqueCursor)
        assertEquals("PENDING", db.journalDao().event(pending.eventId)?.state)
        assertFalse(db.syncDao().isServerEventApplied(profile.value, server))
    }

    @Test fun expiredBootstrapSnapshotRestartsWithoutLosingLocalJournal() = runBlocking {
        seed(profile, "old-cursor")
        val pending = pending(1)
        db.journalDao().insert(pending)
        val stale = "efefefef-efef-4fef-8fef-efefefefefef"
        db.syncDao().upsertCursor(db.syncDao().cursor(profile.value)!!.copy(
            bootstrapSnapshotId = stale, bootstrapState = "BOOTSTRAPPING",
        ))
        db.syncDao().upsertBootstrapState(SyncBootstrapStateEntity(
            profile.value, stale, "stale-page", null, "BOOTSTRAPPING", 1,
        ))
        val fresh = "abababab-abab-4bab-8bab-abababababab"
        val transport = FakeTransport(
            bootstrapPages = listOf(BootstrapPage(fresh, null, "fresh-cursor", false, emptyList())),
            throwInvalidBootstrapOnce = true,
        )
        val coordinator = SyncCoordinator(db, transport)

        assertEquals(SyncRunOutcome.RETRY, coordinator.runForWorker(binding))
        assertEquals("old-cursor", db.syncDao().cursor(profile.value)?.opaqueCursor)
        assertEquals(null, db.syncDao().bootstrapState(profile.value)?.snapshotId)
        assertEquals("PENDING", db.journalDao().event(pending.eventId)?.state)

        assertEquals(SyncRunOutcome.RETRY, coordinator.runForWorker(binding))
        assertEquals(listOf(stale to "stale-page", null to null), transport.bootstrapRequests)
        assertEquals("fresh-cursor", db.syncDao().cursor(profile.value)?.opaqueCursor)
        assertEquals("PENDING", db.journalDao().event(pending.eventId)?.state)
    }

    @Test fun repeatedPageCannotCreateAnEndlessWorkerChain() = runBlocking {
        seed(profile, "same")
        val pull = SyncCoordinator(db, FakeTransport(pull = PullPage("same", true, emptyList())))
        assertEquals("SYNC_PAGE_STALLED", runCatching { pull.runForWorker(binding) }.exceptionOrNull()?.message)
        val cursor = requireNotNull(db.syncDao().cursor(profile.value))
        db.syncDao().upsertCursor(cursor.copy(bootstrapState = "NOT_STARTED"))
        val page = BootstrapPage("abababab-abab-4bab-8bab-abababababab", "next", null, true, emptyList())
        val transfer = FakeTransport(bootstrapPages = listOf(page, page))
        val snapshot = SyncCoordinator(db, transfer)
        assertEquals("SYNC_PAGE_STALLED", runCatching { snapshot.runForWorker(binding) }.exceptionOrNull()?.message)
        assertEquals(2, transfer.bootstrapRequests.size)
        assertEquals("same", db.syncDao().cursor(profile.value)?.opaqueCursor)
        assertNull(SyncStatusRepository(db).observe(binding).first().lastSuccessAtMs)
    }

    @Test fun slowBootstrapContinuesAtLastCommittedPage() = runBlocking {
        seed(profile, "old")
        db.syncDao().upsertCursor(requireNotNull(db.syncDao().cursor(profile.value)).copy(bootstrapState = "NOT_STARTED"))
        val id = "abababab-abab-4bab-8bab-abababababab"
        val transfer = FakeTransport(bootstrapPages = listOf(
            BootstrapPage(id, "next", null, true, emptyList()),
            BootstrapPage(id, null, "done", false, emptyList()),
        ))
        var clock = 0L
        val coordinator = SyncCoordinator(db, transfer, monotonicNanos = { clock.also { clock += 130_000_000_000L } })
        assertEquals(SyncRunOutcome.CONTINUE, coordinator.runForWorker(binding))
        assertEquals("next", db.syncDao().bootstrapState(profile.value)?.pageToken)
        assertEquals(SyncRunOutcome.COMPLETE, coordinator.runForWorker(binding))
        assertEquals(id to "next", transfer.bootstrapRequests.last())
        assertEquals("done", db.syncDao().cursor(profile.value)?.opaqueCursor)
    }

    @Test fun healthyLargeBootstrapContinuesWithoutFailureBackoff() = runBlocking {
        seed(profile, "old-cursor")
        db.syncDao().upsertCursor(db.syncDao().cursor(profile.value)!!.copy(bootstrapState = "NOT_STARTED"))
        val snapshot = "abababab-abab-4bab-8bab-abababababab"
        val pages = (1..10).map { index ->
            BootstrapPage(snapshot, "page-$index", null, true, emptyList())
        } + BootstrapPage(snapshot, null, "complete-cursor", false, emptyList())
        val coordinator = SyncCoordinator(db, FakeTransport(bootstrapPages = pages))

        assertEquals(SyncRunOutcome.CONTINUE, coordinator.runForWorker(binding))
        assertNull(SyncStatusRepository(db).observe(binding).first().lastSuccessAtMs)
        assertEquals("BOOTSTRAPPING", db.syncDao().cursor(profile.value)?.bootstrapState)
        assertEquals(null, db.syncDao().runtimeStatus(profile.value)?.lastErrorCode)
        assertEquals(SyncRunOutcome.COMPLETE, coordinator.runForWorker(binding))
        assertNotNull(SyncStatusRepository(db).observe(binding).first().lastSuccessAtMs)
        assertEquals("complete-cursor", db.syncDao().cursor(profile.value)?.opaqueCursor)
    }

    @Test fun sameServerAggregateIdMaterializesSeparatelyPerProfile() = runBlocking {
        seed(profile, "one"); seed(otherProfile, "two")
        val server = "abababab-abab-4bab-8bab-abababababab"
        val event = RemoteEvent("cdcdcdcd-cdcd-4dcd-8dcd-cdcdcdcdcdcd", 1, "USER_TRACK_REF_CREATED", 1, "{\"title\":\"Remote\"}", "USER_TRACK_REF", server, 1)
        SyncCoordinator(db, FakeTransport(pull = PullPage("one-next", false, listOf(event)))).run(binding)
        val secondBinding = binding.copy(serverProfileId = otherProfile)
        SyncCoordinator(db, FakeTransport(pull = PullPage("two-next", false, listOf(event.copy(eventId = "dededede-dede-4ede-8ede-dededededede"))))).run(secondBinding)
        val first = db.libraryDao().trackRefByServerId(profile.value, server)
        val second = db.libraryDao().trackRefByServerId(otherProfile.value, server)
        assertNotNull(first); assertNotNull(second)
        assertFalse(first!!.localUserTrackRefId == second!!.localUserTrackRefId)
    }

    @Test fun syncedMusicBrainzPerformanceControlsWaveEligibility() = runBlocking {
        seed(profile, "before-performance")
        val rawEvents = InstrumentationRegistry.getArguments().getString("musicbrainzSyncPayload")
            ?.let { Base64.decode(it, Base64.DEFAULT).decodeToString() }
            ?: InstrumentationRegistry.getInstrumentation().context.assets
                .open("musicbrainz-performance-sync.json").bufferedReader().use { it.readText() }
        val (cover, recordingChanged) = Json.parseToJsonElement(rawEvents).jsonArray
        val server = "abababab-abab-4bab-8bab-abababababab"
        val event = RemoteEvent(
            "cdcdcdcd-cdcd-4dcd-8dcd-cdcdcdcdcdcd", 1, "USER_TRACK_REF_PATCHED", 1,
            cover.toString(), "USER_TRACK_REF", server, 1,
        )
        val coverSync = SyncCoordinator(db, FakeTransport(pull = PullPage("cover", false, listOf(event))))
        assertTrue(coverSync.run(binding))
        val library = db.libraryDao()
        val ref = requireNotNull(library.trackRefByServerId(profile.value, server)).localUserTrackRefId
        val row = library.waveRecordings(profile.value, listOf(ref)).single()
        assertEquals("COVER", row.performanceRole)
        assertEquals("10000000-0000-4000-8000-000000000002", row.workMbid)
        assertEquals("10000000-0000-4000-8000-000000000003", row.originalRecordingMbid)
        assertFalse(row.livePerformance)
        assertTrue(library.selectSongRefs(profile.value, listOf(ref), 10_000, wave = true).isEmpty())

        val update = event.copy(
            eventId = "dededede-dede-4ede-8ede-dededededede", sequence = 2,
            payloadJson = recordingChanged.toString(), serverRowVersion = 2,
        )
        val updateSync = SyncCoordinator(db, FakeTransport(pull = PullPage("updated", false, listOf(update))))
        assertTrue(updateSync.run(binding))
        val updated = library.waveRecordings(profile.value, listOf(ref)).single()
        assertEquals("10000000-0000-4000-8000-000000000004", updated.recordingMbid)
        assertNull(updated.performanceRole)
        assertNull(updated.workMbid)
        assertNull(updated.originalRecordingMbid)
        assertEquals(listOf(ref), library.selectSongRefs(profile.value, listOf(ref), 10_000, wave = true))
    }

    @Test fun updatedSnapshotRestoresLikesAndPortableChangesUseAccountTrackIdentity() = runBlocking {
        seed(profile, "previous")
        val ref = "12121212-1212-4212-8212-121212121212"
        val other = "13131313-1313-4313-8313-131313131313"
        val snapshot = BootstrapPage("14141414-1414-4414-8414-141414141414", null, "library", false, listOf(
            RemoteEvent(ref, 0, "USER_TRACK_REF_CREATED", 1, """{"title":"From account"}""", "USER_TRACK_REF", ref, 1),
            RemoteEvent(ref, 0, "USER_TRACK_PREFERENCE_SET", 1,
                """{"server_user_track_ref_id":"$ref","preference":"LIKED","rating":5,"updated_at_ms":9000}""", "USER_TRACK_PREFERENCE", ref, 1),
        ), personalLibraryVersion = 2)
        val portable = RemoteEvent("15151515-1515-4515-8515-151515151515", 1, "PORTABLE_TRACK_PREFERENCE_PROJECTED", 1,
            """{"server_user_track_ref_id":"$other","title":"Portable favorite","preference":"LIKED","rating":4,"liked_at_ms":3200}""",
            "USER_TRACK_PREFERENCE", other, 1)
        val remote = FakeTransport(pull = PullPage("current", false, listOf(portable), 2), bootstrapPages = listOf(snapshot))
        assertTrue(SyncCoordinator(db, remote).run(binding))
        val library = app.autplay.application.library.CoreProductRepository(db)
        val updates = kotlinx.coroutines.channels.Channel<List<app.autplay.application.library.CoreLibraryEntrySummary>>(
            kotlinx.coroutines.channels.Channel.UNLIMITED,
        )
        val collector = launch { library.libraryEntries(profile.value, ownerUserId = binding.userId.value).collect { updates.send(it) } }
        try {
            val favorites = kotlinx.coroutines.withTimeout(5_000) { updates.receive().filter { it.loved } }
            assertEquals(setOf("From account", "Portable favorite"), favorites.map { it.title }.toSet())
            assertTrue(favorites.none { it.onDevice })
            assertEquals(2, db.syncDao().cursor(profile.value)?.personalLibraryVersion)

            val original = favorites.single { it.serverUserTrackRefId == ref }
            assertNull(original.likedAtMs)
            assertEquals(3200L, favorites.single { it.serverUserTrackRefId == other }.likedAtMs)

            val imported = RemoteEvent("17171717-1717-4717-8717-171717171717", 2, "EXTERNAL_COLLECTION_PROJECTED", 1,
                """{"server_user_track_ref_id":"$ref","preference":"LIKED","liked_at_ms":4100,"updated_at_ms":10000}""",
                "USER_TRACK_PREFERENCE", ref, 2)
            val edit = RemoteEvent("18181818-1818-4818-8818-181818181818", 3, "USER_TRACK_PREFERENCE_SET", 1,
                """{"server_user_track_ref_id":"$ref","preference":"LIKED","excluded_from_taste":true,"updated_at_ms":20000}""",
                "USER_TRACK_PREFERENCE", ref, 3)
            val afterImport = PullPage("after-import", false, listOf(imported, edit), 2)
            assertTrue(SyncCoordinator(db, FakeTransport(pull = afterImport)).run(binding))
            val edited = requireNotNull(db.libraryDao().preference(original.localUserTrackRefId))
            assertTrue(edited.excludedFromTaste)
            assertEquals(4100L, edited.likedAtMs)
            assertEquals(5, edited.rating)

            val removeLike = RemoteEvent("16161616-1616-4616-8616-161616161616", 4, "USER_TRACK_PREFERENCE_SET", 1,
                """{"server_user_track_ref_id":"$ref","preference":"NEUTRAL"}""", "USER_TRACK_PREFERENCE", ref, 4)
            assertTrue(SyncCoordinator(db, FakeTransport(pull = PullPage("after-unlike", false, listOf(removeLike), 2))).run(binding))
            val afterSync = kotlinx.coroutines.withTimeout(5_000) {
                var currentlyLiked: List<String?>
                do {
                    currentlyLiked = updates.receive().filter { it.loved }.map { it.title }
                } while ("From account" in currentlyLiked)
                currentlyLiked
            }
            assertEquals(listOf("Portable favorite"), afterSync)
            val unliked = requireNotNull(db.libraryDao().preference(original.localUserTrackRefId))
            assertNull(unliked.likedAtMs)
            assertEquals(5, unliked.rating)

            val portableRef = favorites.single { it.serverUserTrackRefId == other }.localUserTrackRefId
            assertEquals(4, db.libraryDao().preference(portableRef)?.rating)
            val clearRating = portable.copy(
                eventId = "19191919-1919-4919-8919-191919191919", sequence = 5, serverRowVersion = 2,
                payloadJson = """{"server_user_track_ref_id":"$other","preference":"LIKED","rating":null}""",
            )
            val replay = PullPage("after-clear", false, listOf(portable, clearRating), 2)
            assertTrue(SyncCoordinator(db, FakeTransport(pull = replay)).run(binding))
            val cleared = requireNotNull(db.libraryDao().preference(portableRef))
            assertNull(cleared.rating)
            assertEquals(3200L, cleared.likedAtMs)
            assertEquals(5, db.libraryDao().preference(original.localUserTrackRefId)?.rating)
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test fun catalogArtistReplayAndStaleVersionCannotReplaceNewerIdentity() = runBlocking {
        seed(profile, "catalog-start")
        val artistId = "12121212-1212-4212-8212-121212121212"
        val newer = RemoteEvent(
            "13131313-1313-4313-8313-131313131313",
            1,
            "CATALOG_ARTIST_UPSERTED",
            1,
            """{"artist_id":"$artistId","name":"New Name","sort_name":"New Name","artist_type":"FUTURE_TYPE","disambiguation":null,"country_code":null,"identity_status":"FUTURE_STATUS","deleted_at":null}""",
            "ARTIST",
            artistId,
            2,
        )
        val stale = newer.copy(
            eventId = "14141414-1414-4414-8414-141414141414",
            sequence = 2,
            payloadJson = """{"artist_id":"$artistId","name":"Old Name","sort_name":"Old Name","artist_type":"PERSON","disambiguation":null,"country_code":null,"identity_status":"ACTIVE","deleted_at":null}""",
            serverRowVersion = 1,
        )
        val page = PullPage("catalog-next", false, listOf(newer, stale))
        val coordinator = SyncCoordinator(db, FakeTransport(pull = page))

        assertEquals(true, coordinator.run(binding))
        assertEquals("New Name", db.catalogProjectionDao().artist(profile.value, artistId)?.name)
        assertEquals(2L, db.catalogProjectionDao().artist(profile.value, artistId)?.serverRowVersion)

        // Process/restart replay with the same event IDs is a no-op and still advances safely.
        assertEquals(true, coordinator.run(binding))
        assertEquals("New Name", db.catalogProjectionDao().artist(profile.value, artistId)?.name)
    }

    @Test fun serverFormatArtistBootstrapAndPullReachTypedOwnedPort() = runBlocking { exerciseJointEdition(false) }

    @Test fun jointEditionFromEitherArtistCreatesFirstPrivatePlaylist() = runBlocking { exerciseJointEdition(true) }

    private suspend fun exerciseJointEdition(addFirstPlaylist: Boolean) {
        seed(profile, "before-bootstrap")
        db.syncDao().upsertCursor(db.syncDao().cursor(profile.value)!!.copy(bootstrapState = "NOT_STARTED"))
        val trackRefId = "15151515-1515-4515-8515-151515151515"
        val recordingId = "16161616-1616-4616-8616-161616161616"
        val releaseId = "17171717-1717-4717-8717-171717171717"
        val artistOne = "18181818-1818-4818-8818-181818181818"
        val artistTwo = "19191919-1919-4919-8919-191919191919"
        val creditId = "20202020-2020-4020-8020-202020202020"
        val unresolvedCreditId = "21212121-2121-4121-8121-212121212121"
        val positionId = "45454545-4545-4545-8545-454545454545"
        val ownerIds = """["$recordingId"]"""
        val ownerScope = "a".repeat(64)
        val bootstrapEvents = listOf(
            RemoteEvent(positionId, 0, "CATALOG_EDITION_TRACK_UPSERTED", 1,
                """{"release_track_id":"$positionId","release_id":"$releaseId","release_group_id":"$releaseId","recording_id":"$recordingId","album":"Joint edition","album_artist":"SVRGN & RAGETRAIN","primary_type":"SINGLE","disc":1,"sequence_no":2,"title":"BASS PESADÃO","track_artist":"SVRGN & RAGETRAIN"}""",
                "EDITION_TRACK", positionId, 1),
            RemoteEvent(trackRefId, 0, "USER_TRACK_REF_PATCHED", 1, """{"recording_id":"$recordingId","title":"BASS PESADÃO","artist":"SVRGN","album":null,"duration_ms":1,"resolution_status":"RESOLVED"}""", "USER_TRACK_REF", trackRefId, 2),
            RemoteEvent("10101010-1010-4010-8010-101010101010", 0, "LIBRARY_ENTRY_UPSERTED", 1, """{"server_user_track_ref_id":"$trackRefId","source":"SEARCH","availability_status":"VAULT"}""", "LIBRARY_ENTRY", "10101010-1010-4010-8010-101010101010", 1),
            RemoteEvent(artistOne, 0, "CATALOG_ARTIST_UPSERTED", 1, """{"artist_id":"$artistOne","name":"SVRGN","sort_name":"SVRGN","artist_type":"PERSON","disambiguation":null,"country_code":null,"identity_status":"ACTIVE","deleted_at":null}""", "ARTIST", artistOne, 1),
            RemoteEvent(artistTwo, 0, "CATALOG_ARTIST_UPSERTED", 1, """{"artist_id":"$artistTwo","name":"RAGETRAIN","sort_name":"RAGETRAIN","artist_type":"FUTURE_TYPE","disambiguation":"Other","country_code":null,"identity_status":"FUTURE_STATUS","deleted_at":null}""", "ARTIST", artistTwo, 1),
            RemoteEvent(creditId, 0, "CATALOG_ARTIST_CREDIT_UPSERTED", 1, """{"artist_credit_id":"$creditId","display_name":"Lead feat. Guest","names":[{"artist_id":"$artistOne","position":0,"credited_name":"SVRGN","join_phrase":" feat. ","role":"PRIMARY"},{"artist_id":"$artistTwo","position":1,"credited_name":"RAGETRAIN","join_phrase":"","role":"PRIMARY"}],"deleted_at":null}""", "ARTIST_CREDIT", creditId, 3),
            RemoteEvent(unresolvedCreditId, 0, "CATALOG_ARTIST_CREDIT_UPSERTED", 1, """{"artist_credit_id":"$unresolvedCreditId","display_name":"Unresolved","names":[],"deleted_at":null}""", "ARTIST_CREDIT", unresolvedCreditId, 1),
            RemoteEvent(recordingId, 0, "CATALOG_RECORDING_CREDIT_LINK_UPSERTED", 1, """{"recording_id":"$recordingId","artist_credit_id":"$creditId","owner_scope_id":"$ownerScope","owner_recording_page":0,"owner_recording_page_count":1,"owner_recording_ids":$ownerIds,"deleted_at":null}""", "RECORDING_ARTIST_CREDIT", recordingId, 2),
            RemoteEvent(releaseId, 0, "CATALOG_RELEASE_CREDIT_LINK_UPSERTED", 1, """{"release_id":"$releaseId","artist_credit_id":"$creditId","owner_scope_id":"$ownerScope","owner_recording_page":0,"owner_recording_page_count":1,"owner_recording_ids":$ownerIds,"deleted_at":null}""", "RELEASE_ARTIST_CREDIT", releaseId, 1),
        )
        val snapshot = BootstrapPage("22222222-3333-4333-8333-222222222222", null, "artist-cursor", false, bootstrapEvents)
        assertEquals(true, SyncCoordinator(db, FakeTransport(bootstrapPages = listOf(snapshot))).run(binding))

        val port = RoomArtistCatalogPort(db)
        assertEquals(listOf(artistOne, artistTwo), port.browse(profile, 10).map { it.key.artistId.value }.sorted())
        val detail = port.detail(ArtistKey(profile, ArtistId(artistOne)), 10, 10)!!
        assertEquals(listOf(0, 1), detail.credits.single().members.map { it.position })
        assertEquals("PRIMARY", detail.credits.single().members[1].role)
        assertNull(port.credit(profile, ArtistCreditId(unresolvedCreditId), 10))
        assertEquals(creditId, port.subjectCredits(profile, "RECORDING", ServerId(recordingId), 10).single().creditId.value)
        assertEquals(creditId, port.subjectCredits(profile, "RELEASE", ServerId(releaseId), 10).single().creditId.value)
        assertEquals(0, port.browse(otherProfile, 10).size)
        assertEquals(recordingId, db.libraryDao().trackRefByServerId(profile.value, trackRefId)?.serverRecordingId)

        val product = app.autplay.application.library.CoreProductRepository(db)
        val edition = product.releases(profile.value).first().single()
        val release = requireNotNull(product.releaseDetail(edition.stableId, profile.value))
        val row = release.tracks.single()
        assertEquals(2, row.sequenceNo)
        assertNull(product.releaseDetail(edition.stableId, otherProfile.value))
        for ((id, label) in listOf(artistOne to "SVRGN", artistTwo to "RAGETRAIN")) {
            val appearance = port.appearances(ArtistKey(profile, ArtistId(id)), 10).single { it.subjectType == "RELEASE" }
            assertEquals(app.autplay.application.artist.ArtistLocalTarget.Release(edition.stableId), appearance.localTarget)
            val hit = app.autplay.application.search.LocalTrackSearchRepository(db)
                .search(label, profile.value, kind = app.autplay.application.search.LibrarySearchKind.Artist).single()
            assertEquals(row.localUserTrackRefId, hit.localUserTrackRefId)
        }
        if (addFirstPlaylist) {
            val playlists = app.autplay.application.library.LibraryVerticalSliceRepository(db)
            val playlist = app.autplay.domain.LocalId.random()
            playlists.createPlaylistWithTrack(binding, playlist, "First", null, app.autplay.domain.LocalId(requireNotNull(row.localUserTrackRefId)), 1000)
            assertEquals(row.localUserTrackRefId, product.playlistDetail(playlist.value, profile.value)?.entries?.single()?.localUserTrackRefId)
            assertNull(product.playlistDetail(playlist.value, otherProfile.value))
            return
        }

        val rename = RemoteEvent(
            "23232323-2323-4323-8323-232323232323", 10, "CATALOG_ARTIST_UPSERTED", 1,
            """{"artist_id":"$artistOne","name":"Renamed","sort_name":"Renamed","artist_type":"PERSON","disambiguation":null,"country_code":null,"identity_status":"ACTIVE","deleted_at":null}""",
            "ARTIST", artistOne, 2,
        )
        assertEquals(true, SyncCoordinator(db, FakeTransport(pull = PullPage("artist-next", false, listOf(rename)))).run(binding))
        assertEquals("Renamed", port.detail(ArtistKey(profile, ArtistId(artistOne)), 10, 10)?.summary?.name)

        val removedOwner = RemoteEvent(
            "28282828-2828-4828-8828-282828282828", 11, "AGGREGATE_DELETED", 1,
            "{}", "USER_TRACK_REF", trackRefId, 3, "DELETE",
            "29292929-2929-4929-8929-292929292929",
        )
        assertEquals(true, SyncCoordinator(db, FakeTransport(pull = PullPage("artist-pruned", false, listOf(removedOwner)))).run(binding))
        assertEquals(0, port.subjectCredits(profile, "RELEASE", ServerId(releaseId), 10).size)


    }

    @Test fun artistCreditMemberBoundaryAcceptsOneThousandAndRejectsOverflowAtomically() = runBlocking {
        seed(profile, "member-start")
        val creditId = "24242424-2424-4424-8424-242424242424"
        val artistId = "25252525-2525-4525-8525-252525252525"
        fun payload(count: Int) = (0 until count).joinToString(
            prefix = """{"artist_credit_id":"$creditId","display_name":"Large","names":[""",
            postfix = """],"deleted_at":null}""",
        ) { position ->
            """{"artist_id":"$artistId","position":$position,"credited_name":"Member","join_phrase":"","role":"OTHER"}"""
        }
        val accepted = RemoteEvent(
            "26262626-2626-4626-8626-262626262626", 1,
            "CATALOG_ARTIST_CREDIT_UPSERTED", 1, payload(1_000),
            "ARTIST_CREDIT", creditId, 1,
        )
        assertEquals(true, SyncCoordinator(db, FakeTransport(pull = PullPage("member-next", false, listOf(accepted)))).run(binding))
        assertEquals(1_000, db.catalogProjectionDao().namesForCredit(profile.value, creditId, 1_000).size)

        val overflow = accepted.copy(
            eventId = "27272727-2727-4727-8727-272727272727",
            sequence = 2,
            payloadJson = payload(1_001),
            serverRowVersion = 2,
        )
        runCatching {
            SyncCoordinator(db, FakeTransport(pull = PullPage("must-not-advance", false, listOf(overflow)))).run(binding)
        }
        assertEquals("member-next", db.syncDao().cursor(profile.value)?.opaqueCursor)
        assertEquals(1L, db.catalogProjectionDao().artistCredit(profile.value, creditId)?.serverRowVersion)
        assertEquals(1_000, db.catalogProjectionDao().namesForCredit(profile.value, creditId, 1_000).size)
    }

    @Test fun pagedOwnerScopeStaysHiddenUntilItsFinalBoundedPage() = runBlocking {
        seed(profile, "paged-owner-start")
        db.syncDao().upsertCursor(db.syncDao().cursor(profile.value)!!.copy(bootstrapState = "NOT_STARTED"))
        val ownerOne = "30303030-3030-4030-8030-303030303030"
        val ownerTwo = "31313131-3131-4131-8131-313131313131"
        val refOne = "32323232-3232-4232-8232-323232323232"
        val refTwo = "33333333-3333-4333-8333-333333333333"
        val releaseId = "34343434-3434-4434-8434-343434343434"
        val creditId = "35353535-3535-4535-8535-353535353535"
        val artistId = "36363636-3636-4636-8636-363636363636"
        val scope = "b".repeat(64)
        val pageZero = RemoteEvent(
            releaseId, 0, "CATALOG_RELEASE_CREDIT_LINK_UPSERTED", 1,
            """{"release_id":"$releaseId","artist_credit_id":"$creditId","owner_scope_id":"$scope","owner_recording_page":0,"owner_recording_page_count":2,"owner_recording_ids":["$ownerOne"],"deleted_at":null}""",
            "RELEASE_ARTIST_CREDIT", releaseId, 1,
        )
        val bootstrap = BootstrapPage(
            "37373737-3737-4737-8737-373737373737", null, "paged-owner-mid", false,
            listOf(
                RemoteEvent(refOne, 0, "USER_TRACK_REF_PATCHED", 1, """{"recording_id":"$ownerOne","title":"One","artist":"Paged","album":null,"duration_ms":1,"resolution_status":"RESOLVED"}""", "USER_TRACK_REF", refOne, 1),
                RemoteEvent("39393939-3939-4939-8939-393939393939", 0, "LIBRARY_ENTRY_UPSERTED", 1, """{"server_user_track_ref_id":"$refOne","source":"SEARCH","availability_status":"VAULT"}""", "LIBRARY_ENTRY", "39393939-3939-4939-8939-393939393939", 1),
                RemoteEvent(refTwo, 0, "USER_TRACK_REF_PATCHED", 1, """{"recording_id":"$ownerTwo","title":"Two","artist":"Paged","album":null,"duration_ms":1,"resolution_status":"RESOLVED"}""", "USER_TRACK_REF", refTwo, 1),
                RemoteEvent(artistId, 0, "CATALOG_ARTIST_UPSERTED", 1, """{"artist_id":"$artistId","name":"Paged","sort_name":"Paged","artist_type":"PERSON","disambiguation":null,"country_code":null,"identity_status":"ACTIVE","deleted_at":null}""", "ARTIST", artistId, 1),
                RemoteEvent(creditId, 0, "CATALOG_ARTIST_CREDIT_UPSERTED", 1, """{"artist_credit_id":"$creditId","display_name":"Paged","names":[{"artist_id":"$artistId","position":0,"credited_name":"Paged","join_phrase":"","role":"PRIMARY"}],"deleted_at":null}""", "ARTIST_CREDIT", creditId, 1),
                pageZero,
            ),
        )
        assertEquals(true, SyncCoordinator(db, FakeTransport(bootstrapPages = listOf(bootstrap))).run(binding))
        val port = RoomArtistCatalogPort(db)
        assertFalse(port.browse(profile, 10).any { it.key.artistId.value == artistId })

        val pageOne = pageZero.copy(
            eventId = "38383838-3838-4838-8838-383838383838",
            sequence = 1,
            payloadJson = """{"release_id":"$releaseId","artist_credit_id":"$creditId","owner_scope_id":"$scope","owner_recording_page":1,"owner_recording_page_count":2,"owner_recording_ids":["$ownerTwo"],"deleted_at":null}""",
        )
        assertEquals(true, SyncCoordinator(db, FakeTransport(pull = PullPage("paged-owner-done", false, listOf(pageOne)))).run(binding))
        val artists = port.browse(profile, 10)
        val paged = artists.single { it.name == "Paged" }
        assertEquals("ACTIVE", paged.identityStatus)
        assertEquals(artistId, paged.key.artistId.value)
        assertTrue(port.appearances(paged.key, 10).any {
            it.subjectType == "RECORDING" && it.subjectId?.value == ownerOne && it.creditId == null
        })
        assertEquals(creditId, port.subjectCredits(profile, "RELEASE", ServerId(releaseId), 10).single().creditId.value)
    }

    @Test fun malformedAppliedAckIsRetriedBeforeAnyProfileOrVersionMutation() = runBlocking {
        seed(profile, "cursor-a")
        val local = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        db.playlistDao().upsertPlaylist(PlaylistEntity(local, null, "Local", null, "PRIVATE", "MANUAL", null, null, "DIRTY", null, 1, 1, 1, null, "legacy-unscoped"))
        val event = pending(1).copy(aggregateType = "PLAYLIST", aggregateLocalId = local)
        db.journalDao().insert(event)
        val malformed = SyncAck(event.eventId, "APPLIED", aggregateType = "PLAYLIST", aggregateLocalId = "wrong", aggregateServerId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", serverRowVersion = 2)
        SyncCoordinator(db, FakeTransport(acks = listOf(malformed))).run(binding)
        assertEquals("PENDING", db.journalDao().event(event.eventId)?.state)
        assertEquals("legacy-unscoped", db.playlistDao().playlist(local)?.serverProfileId)
        assertEquals(null, db.playlistDao().playlist(local)?.serverRowVersion)
    }

    @Test fun bootstrapDeleteWithoutLiveParentsPersistsTombstonesAndRecordingRedirect() = runBlocking {
        seed(profile, "cursor-a")
        db.syncDao().upsertCursor(db.syncDao().cursor(profile.value)!!.copy(bootstrapState = "NOT_STARTED"))
        val library = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val playlistEntry = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        val alias = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        val canonical = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val events = listOf(
            RemoteEvent("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee", 0, "AGGREGATE_DELETED", 1, "{}", "LIBRARY_ENTRY", library, 1, "DELETE", "f1111111-1111-4111-8111-111111111111", 8_000),
            RemoteEvent("f2222222-2222-4222-8222-222222222222", 0, "AGGREGATE_DELETED", 1, "{}", "PLAYLIST_ENTRY", playlistEntry, 1, "DELETE", "f3333333-3333-4333-8333-333333333333", 8_000),
            RemoteEvent("f4444444-4444-4444-8444-444444444444", 0, "AGGREGATE_REDIRECT", 1, "{}", "RECORDING", alias, null, "REDIRECT", redirectServerId = canonical),
        )
        SyncCoordinator(db, FakeTransport(bootstrapPages = listOf(BootstrapPage("f5555555-5555-4555-8555-555555555555", null, "final", false, events)))).run(binding)
        assertNotNull(db.syncDao().tombstoneByServerId(profile.value, "LIBRARY_ENTRY", library))
        assertNotNull(db.syncDao().tombstoneByServerId(profile.value, "PLAYLIST_ENTRY", playlistEntry))
        assertEquals(canonical, db.syncDao().redirectByServerId(profile.value, "RECORDING", alias)?.canonicalServerId)
    }

    @Test fun ftsSearchIsProfileScopedAndStandaloneIsExplicitlyLegacyOnly() = runBlocking {
        val first = UserTrackRefEntity("track-one", "server-one", null, null, "UNRESOLVED", "Needle first", null, null, null, null, "CLEAN", null, 0, 1, 1, null, profile.value)
        val second = UserTrackRefEntity("track-two", "server-two", null, null, "UNRESOLVED", "Needle second", null, null, null, null, "CLEAN", null, 0, 1, 1, null, otherProfile.value)
        val legacy = UserTrackRefEntity("track-legacy", null, null, null, "UNRESOLVED", "Needle local", null, null, null, null, "LOCAL_ONLY", null, 0, 1, 1, null, "legacy-unscoped")
        db.libraryDao().upsertTrackRefs(listOf(first, second, legacy))
        db.searchDao().insertContents(listOf(TrackSearchContentEntity(0, first.localUserTrackRefId, first.rawTitle, null, null, null, null), TrackSearchContentEntity(0, second.localUserTrackRefId, second.rawTitle, null, null, null, null), TrackSearchContentEntity(0, legacy.localUserTrackRefId, legacy.rawTitle, null, null, null, null)))
        val search = LocalTrackSearchRepository(db)
        assertEquals(listOf("track-one"), search.search("needle", profile.value).map { it.localUserTrackRefId })
        assertEquals(listOf("track-two"), search.search("needle", otherProfile.value).map { it.localUserTrackRefId })
        assertEquals(listOf("track-legacy"), search.search("needle").map { it.localUserTrackRefId })
    }

    @Test fun offlineRoomJournalSurvivesProcessDeathAndProjectsExactlyOnceToSecondDevice() = runBlocking {
        val firstDatabaseName = "p14-release-e2e-first.db"
        val secondDatabaseName = "p14-release-e2e-second.db"
        context.deleteDatabase(firstDatabaseName)
        context.deleteDatabase(secondDatabaseName)
        val arguments = InstrumentationRegistry.getArguments()
        val realBaseUrl = arguments.getString("p14BaseUrl")
        val firstProfile = ServerProfileId("10000000-0000-4000-8000-000000000001")
        val secondProfile = ServerProfileId("10000000-0000-4000-8000-000000000002")
        val user = UserId(arguments.getString("p14UserId") ?: "10000000-0000-4000-8000-000000000003")
        val firstBinding = ClientEventBinding(
            user,
            DeviceId(arguments.getString("p14FirstDeviceId") ?: "10000000-0000-4000-8000-000000000004"),
            firstProfile,
            LocalId("10000000-0000-4000-8000-000000000005"),
        )
        val secondBinding = ClientEventBinding(
            user,
            DeviceId(arguments.getString("p14SecondDeviceId") ?: "10000000-0000-4000-8000-000000000006"),
            secondProfile,
            LocalId("10000000-0000-4000-8000-000000000007"),
        )
        val scenario = if (realBaseUrl == null) {
            val relay = CrashAfterCommitRelay()
            SyncScenario(relay, relay, { relay.serverAggregateId }, { relay.acceptedEventCount })
        } else {
            val firstToken = requireNotNull(arguments.getString("p14FirstToken"))
            val secondToken = requireNotNull(arguments.getString("p14SecondToken"))
            bindDevice(realBaseUrl, firstToken, firstBinding)
            bindDevice(realBaseUrl, secondToken, secondBinding)
            val first = AckLosingTransport(
                OkHttpSyncTransport(realBaseUrl, StaticCredentialStore(firstToken)),
            )
            SyncScenario(
                first,
                OkHttpSyncTransport(realBaseUrl, StaticCredentialStore(secondToken)),
                { requireNotNull(first.serverAggregateId) },
                { null },
            )
        }
        val trackId = LocalId("10000000-0000-4000-8000-000000000008")
        val entryId = LocalId("10000000-0000-4000-8000-000000000009")
        val eventId = LocalId("10000000-0000-4000-8000-000000000010")
        var firstDatabase: AutPlayDatabase? = null
        var secondDatabase: AutPlayDatabase? = null
        var clock = 100L

        try {
            firstDatabase = AutPlayDatabase.open(context, firstDatabaseName)
            val committed = LocalLibraryCommandRepository(firstDatabase).add(
                AddLocalTrackCommand(
                    binding = firstBinding,
                    trackRefId = trackId,
                    libraryEntryId = entryId,
                    localChangeId = eventId,
                    title = "Offline release track",
                    artist = "AutPlay",
                    occurredAtMs = clock,
                ),
            ) as AddLocalTrackResult.Journaled
            assertEquals(1L, committed.deviceSequence)
            assertEquals("PENDING", firstDatabase.journalDao().event(eventId.value)?.state)

            // A real file-backed Room close/reopen models the client process dying after the
            // local transaction and before any network work starts.
            firstDatabase.close()
            firstDatabase = AutPlayDatabase.open(context, firstDatabaseName)
            runCatching {
                SyncCoordinator(firstDatabase, scenario.firstTransport, nowMs = { clock }).run(firstBinding)
            }.onSuccess { error("FIRST_PUSH_MUST_LOSE_ACK") }
                .onFailure { assertEquals("SIMULATED_ACK_LOSS", it.message) }
            scenario.acceptedEventCount()?.let { assertEquals(1, it) }
            assertEquals("PENDING", firstDatabase.journalDao().event(eventId.value)?.state)

            // The server committed the event, but the client died before receiving its ACK.
            // Reopening Room and retrying later must reuse the immutable ID/hash and consume the
            // relay's duplicate-APPLIED outcome without creating a second server event.
            firstDatabase.close()
            firstDatabase = AutPlayDatabase.open(context, firstDatabaseName)
            clock = 10_000L
            assertEquals(true, SyncCoordinator(firstDatabase, scenario.firstTransport, nowMs = { clock }).run(firstBinding))
            scenario.acceptedEventCount()?.let { assertEquals(1, it) }
            assertEquals("ACKED", firstDatabase.journalDao().event(eventId.value)?.state)
            val firstProjection = requireNotNull(firstDatabase.libraryDao().trackRef(trackId.value))
            assertEquals(scenario.serverAggregateId(), firstProjection.serverUserTrackRefId)
            assertEquals("CLEAN", firstProjection.syncState)

            secondDatabase = AutPlayDatabase.open(context, secondDatabaseName)
            seedSecondDevice(secondDatabase, secondBinding, clock)
            assertEquals(true, SyncCoordinator(secondDatabase, scenario.secondTransport, nowMs = { clock }).run(secondBinding))
            val secondProjection = requireNotNull(
                secondDatabase.libraryDao().trackRefByServerId(
                    secondProfile.value,
                    scenario.serverAggregateId(),
                ),
            )
            assertEquals("Offline release track", secondProjection.rawTitle)
            assertEquals("AutPlay", secondProjection.rawArtist)
            assertEquals("CLEAN", secondProjection.syncState)

            // A second pull is idempotent: no duplicate projection or server event is created.
            assertEquals(true, SyncCoordinator(secondDatabase, scenario.secondTransport, nowMs = { clock + 1 }).run(secondBinding))
            scenario.acceptedEventCount()?.let { assertEquals(1, it) }
            assertEquals(1, secondDatabase.libraryDao().trackRefCount())
        } finally {
            firstDatabase?.close()
            secondDatabase?.close()
            context.deleteDatabase(firstDatabaseName)
            context.deleteDatabase(secondDatabaseName)
        }
    }

    @Test fun syncedDurationFillsMissingValuesAndPreservesKnownMeasurements() = runBlocking {
        seed(profile, "before")
        val serverId = UUID.randomUUID().toString()
        var sequence = 0L
        suspend fun apply(payload: String): UserTrackRefEntity {
            sequence++
            val event = RemoteEvent(UUID.randomUUID().toString(), sequence, "USER_TRACK_REF_PATCHED", 1,
                payload, "USER_TRACK_REF", serverId, sequence)
            val page = PullPage("cursor-$sequence", false, listOf(event))
            assertTrue(SyncCoordinator(db, FakeTransport(pull = page)).run(binding))
            return requireNotNull(db.libraryDao().trackRefByServerId(profile.value, serverId))
        }

        assertNull(apply("""{"title":"Track"}""").rawDurationMs)
        for (invalid in listOf("null", "0", "-1", "3.5", "\"120000\"", "604800001")) {
            assertNull(apply("""{"duration_ms":$invalid}""").rawDurationMs)
        }
        assertEquals(180_000L, apply("""{"duration_ms":180000}""").rawDurationMs)
        assertEquals(180_000L, apply("""{"album":"Album"}""").rawDurationMs)
        val track = apply("""{"duration_ms":null}""")
        assertEquals(180_000L, track.rawDurationMs)
        db.libraryDao().upsertTrackRef(track.copy(rawDurationMs = 181_000L))
        assertEquals(181_000L, apply("""{"duration_ms":180000}""").rawDurationMs)
    }

    @Test fun syncedMetadataMaintainsSearchAndDistinguishesNullFromMissing() = runBlocking {
        seed(profile, "before")
        val serverId = "aaaaaaaa-0000-4000-8000-000000000001"
        var sequence = 0L
        suspend fun apply(payload: String, type: String = "USER_TRACK_REF_PATCHED", operation: String = "UPSERT") {
            sequence++
            val event = RemoteEvent(UUID.randomUUID().toString(), sequence, type, 1, payload, "USER_TRACK_REF", serverId, sequence, operation)
            assertEquals(true, SyncCoordinator(db, FakeTransport(pull = PullPage("cursor-$sequence", false, listOf(event)))).run(binding))
        }
        apply("""{"title":"Before","artist":"Artist","album":"Album"}""")
        val search = LocalTrackSearchRepository(db)
        val track = db.libraryDao().trackRefByServerId(profile.value, serverId)!!
        assertEquals(listOf(track.localUserTrackRefId), search.search("Before", profile.value).map { it.localUserTrackRefId })
        assertEquals(0, search.search("Before", otherProfile.value).size)
        val content = db.searchDao().contentForTrack(track.localUserTrackRefId)!!
        db.searchDao().updateContent(content.copy(aliases = "Nickname", transliterations = "Alias"))
        apply("""{"title":"After","album":null}""")
        val updated = db.libraryDao().trackRef(track.localUserTrackRefId)!!
        assertEquals("Artist", updated.rawArtist)
        assertEquals(null, updated.rawAlbum)
        assertEquals(0, search.search("Before", profile.value).size)
        assertEquals(1, search.search("After", profile.value).size)
        val aliasQuery = requireNotNull(SafeFtsQueryBuilder().build("Nickname"))
        assertEquals(listOf(track.localUserTrackRefId), db.searchDao().searchForProfile(aliasQuery, profile.value, 50))
        val preservedContent = db.searchDao().contentForTrack(track.localUserTrackRefId)!!
        assertEquals("Nickname", preservedContent.aliases)
        assertEquals("Alias", preservedContent.transliterations)
        assertEquals(content.rowId, db.searchDao().contentForTrack(track.localUserTrackRefId)?.rowId)
        apply("""{"title":null,"artist":null,"album":"null"}""")
        val cleared = db.libraryDao().trackRef(track.localUserTrackRefId)!!
        assertEquals(null, cleared.rawTitle)
        assertEquals(null, cleared.rawArtist)
        assertEquals("null", cleared.rawAlbum)
        apply("{}", "AGGREGATE_DELETED", "DELETE")
        assertEquals(emptyList<String>(), db.searchDao().searchForProfile(aliasQuery, profile.value, 50))
    }

    @Test fun authoritativeBootstrapRepairsOldNullTextAndPreservesLiteralText() = runBlocking {
        seed(profile, "before")
        val serverId = "aaaaaaaa-0000-4000-8000-000000000003"
        val original = RemoteEvent(UUID.randomUUID().toString(), 1, "USER_TRACK_REF_PATCHED", 1,
            """{"title":"Title","artist":"Artist","album":"null"}""", "USER_TRACK_REF", serverId, 1)
        assertEquals(true, SyncCoordinator(db, FakeTransport(pull = PullPage("old", false, listOf(original)))).run(binding))
        db.syncDao().upsertCursor(db.syncDao().cursor(profile.value)!!.copy(bootstrapState = "RESET_REQUIRED"))
        val snapshotEvent = original.copy(eventId = UUID.randomUUID().toString(), sequence = 0,
            payloadJson = """{"title":"Title","artist":"null","album":null,"duration_ms":216000}""")
        val page = BootstrapPage(UUID.randomUUID().toString(), null, "repaired", false, listOf(snapshotEvent))
        assertEquals(true, SyncCoordinator(db, FakeTransport(bootstrapPages = listOf(page))).run(binding))
        val repaired = db.libraryDao().trackRefByServerId(profile.value, serverId)!!
        assertEquals(216_000L, repaired.rawDurationMs)
        assertEquals(null, repaired.rawAlbum)
        assertEquals("null", repaired.rawArtist)
        assertEquals(1L, repaired.serverRowVersion)
        assertEquals(null, db.searchDao().contentForTrack(repaired.localUserTrackRefId)?.album)
    }

    @Test fun playlistConflictKeepsTheChosenVersionWithoutReplayingStaleIntent() = runBlocking {
        seed(profile, "before")
        val playlistId = UUID.randomUUID().toString()
        val trackId = UUID.randomUUID().toString()
        val entryId = UUID.randomUUID().toString()
        val otherEntryId = UUID.randomUUID().toString()
        fun event(sequence: Long, type: String, kind: String, id: String, payload: String, version: Long = 1) =
            RemoteEvent(UUID.randomUUID().toString(), sequence, type, 1, payload, kind, id, version)
        fun position(key: String) =
            """{"server_playlist_id":"$playlistId","server_user_track_ref_id":"$trackId","position_key":"$key"}"""
        val original = listOf(
            event(1, "USER_TRACK_REF_CREATED", "USER_TRACK_REF", trackId, """{"title":"Track"}"""),
            event(2, "PLAYLIST_CREATED", "PLAYLIST", playlistId, """{"name":"Playlist"}"""),
            event(3, "PLAYLIST_ENTRY_UPSERTED", "PLAYLIST_ENTRY", entryId, position("00000000:$entryId")),
            event(4, "PLAYLIST_ENTRY_UPSERTED", "PLAYLIST_ENTRY", otherEntryId, position("00000001:$otherEntryId")),
        )
        assertTrue(SyncCoordinator(db, FakeTransport(pull = PullPage("original", false, original))).run(binding))
        val repository = LibraryVerticalSliceRepository(db)
        val local = requireNotNull(db.playlistDao().entryByServerId(profile.value, entryId))
        val localId = LocalId(local.localPlaylistEntryId)
        val neighbour = requireNotNull(db.playlistDao().entryByServerId(profile.value, otherEntryId))

        suspend fun conflict(sequence: Long, version: Long, key: String, localAnchor: LocalId?): PlaylistOrderConflict {
            val move = LocalId.random()
            repository.reorderPlaylistEntry(binding, localId, localAnchor, move, 10)
            val ack = SyncAck(move.value, "CONFLICT", "STALE_VERSION", aggregateType = "PLAYLIST_ENTRY",
                aggregateLocalId = localId.value, aggregateServerId = entryId)
            val remote = event(sequence, "PLAYLIST_ENTRY_MOVED", "PLAYLIST_ENTRY", entryId, position(key), version)
            assertTrue(SyncCoordinator(db, FakeTransport(pull = PullPage("remote-$sequence", false, listOf(remote)),
                acks = listOf(ack))).run(binding))
            assertEquals("CONFLICT", db.journalDao().event(move.value)?.state)
            return repository.observePlaylistOrderConflicts(profile.value).first().single()
        }

        val remoteKey = "00000000:$entryId"
        val first = conflict(5, 2, remoteKey, null)
        assertEquals(neighbour.localPlaylistEntryId, first.serverNextId)
        assertEquals(null, first.localNextId)
        assertFalse(repository.resolvePlaylistOrder(binding.copy(serverProfileId = otherProfile), first, PlaylistOrderChoice.Server))
        assertTrue(repository.resolvePlaylistOrder(binding, first, PlaylistOrderChoice.Server))
        assertEquals(remoteKey, db.playlistDao().entry(localId.value)?.activePositionKey)
        assertEquals("CLEAN", db.playlistDao().entry(localId.value)?.syncState)
        assertFalse(repository.resolvePlaylistOrder(binding, first, PlaylistOrderChoice.Local))

        val second = conflict(6, 3, "00000002:$entryId", LocalId(neighbour.localPlaylistEntryId))
        assertEquals(neighbour.localPlaylistEntryId, second.localNextId)
        assertEquals(null, second.serverNextId)
        assertTrue(repository.resolvePlaylistOrder(binding, second, PlaylistOrderChoice.Local))
        val cursor = requireNotNull(db.syncDao().cursor(profile.value))
        val newMove = db.journalDao().nextPending(cursor.journalLineageId, Long.MAX_VALUE, 10).single()
        assertEquals(3L, newMove.baseServerRowVersion)
        assertEquals("PLAYLIST_ENTRY_MOVED", newMove.eventType)
        assertTrue(newMove.payloadJson.contains(otherEntryId))
        assertEquals(second.localPosition, db.playlistDao().entry(localId.value)?.activePositionKey)
        assertTrue(repository.observePlaylistOrderConflicts(profile.value).first().isEmpty())
    }

    @Test fun replayAndRemovalPreserveOnlyTheRemainingPlaylistSignals(): Unit = runBlocking {
        seed(profile, "before")
        fun id() = UUID.randomUUID().toString()
        val track = id()
        val gym = id()
        val run = id()
        val gymEntry = id()
        val runEntry = id()
        fun playlist(seq: Long, list: String, entry: String, title: String) = listOf(
            RemoteEvent(id(), seq, "PLAYLIST_CREATED", 1, """{"name":"Imported"}""", "PLAYLIST", list, 1),
            RemoteEvent(id(), seq + 1, "PLAYLIST_METADATA_PATCHED", 1, """{"name":"$title"}""", "PLAYLIST", list, 2),
            RemoteEvent(id(), seq + 2, "PLAYLIST_ENTRY_UPSERTED", 1,
                """{"server_playlist_id":"$list","server_user_track_ref_id":"$track","position_key":"00000000:$entry"}""",
                "PLAYLIST_ENTRY", entry, 1),
        )
        fun remove(seq: Long, entry: String) = RemoteEvent(id(), seq, "AGGREGATE_DELETED", 1,
            "{}", "PLAYLIST_ENTRY", entry, 2, "DELETE", id(), Long.MAX_VALUE)
        suspend fun pull(cursor: String, events: List<RemoteEvent>): Map<String, Double> {
            val transport = FakeTransport(pull = PullPage(cursor, false, events))
            assertTrue(SyncCoordinator(db, transport).run(binding))
            val ref = requireNotNull(db.libraryDao().trackRefByServerId(profile.value, track))
            return PlaylistWaveWeights.load(db, profile.value).byTrack[ref.localUserTrackRefId].orEmpty()
        }
        val events = listOf(RemoteEvent(id(), 1, "USER_TRACK_REF_CREATED", 1,
            """{"title":"Test song"}""", "USER_TRACK_REF", track, 1)) +
            playlist(2, gym, gymEntry, "Тренировка") + playlist(5, run, runEntry, "Для бега")
        val direct = pull("both", events)
        assertEquals(1.0, direct["workout"])
        assertEquals(1.0, direct["running"])
        assertEquals(direct, pull("replay", events))
        assertEquals(2, db.playlistDao().waveMembers(profile.value).size)
        val adjacent = pull("gym", listOf(remove(8, runEntry)))
        assertEquals(1.0, adjacent["workout"])
        assertEquals(.55, adjacent.getValue("running"), .0001)
        assertTrue(pull("empty", listOf(remove(9, gymEntry))).isEmpty())
    }

    @Test fun nightlyAnalysisFollowsRenameAndDeletionOnTwoSyncedInstallations(): Unit = runBlocking {
        org.junit.Assume.assumeTrue(PlaylistAnalysis.enabled)
        val secondDb = Room.inMemoryDatabaseBuilder<AutPlayDatabase>(context).setDriver(BundledSQLiteDriver()).build()
        try {
            seed(profile, "initial")
            val second = binding.copy(serverProfileId = otherProfile,
                deviceId = DeviceId(UUID.randomUUID().toString()), journalEpoch = LocalId.random())
            seedSecondDevice(secondDb, second, 1)
            val cursor = requireNotNull(secondDb.syncDao().cursor(otherProfile.value))
            secondDb.syncDao().upsertCursor(cursor.copy(opaqueCursor = "initial", bootstrapState = "READY"))
            fun id() = UUID.randomUUID().toString()
            val track = id()
            val playlist = id()
            val entry = id()
            val title = "Качалочка 💪"
            val signature = PlaylistAnalysis.digest("$title\n$track")
            val reply = Json.parseToJsonElement("""{"$playlist":{"owner_user_id":"${binding.userId.value}",
                "playlist_id":"$playlist","signature":"$signature","topics":{"workout":0.74},
                "expires_ms":${System.currentTimeMillis() + 120000}}}""").jsonObject
            suspend fun pull(target: AutPlayDatabase, device: ClientEventBinding, events: List<RemoteEvent>) {
                val transport = FakeTransport(pull = PullPage(id(), false, events))
                assertTrue(SyncCoordinator(target, transport).run(device))
            }
            val devices = listOf(db to binding, secondDb to second)
            for ((target, device) in devices) {
                val initial = if (device == binding) "Imported" else title
                // The second device only knows the current title from a snapshot.
                pull(target, device, buildList {
                    add(RemoteEvent(id(), 1, "USER_TRACK_REF_CREATED", 1,
                        """{"title":"Test song"}""", "USER_TRACK_REF", track, 1))
                    add(RemoteEvent(id(), 2, "PLAYLIST_CREATED", 1,
                        """{"name":"$initial"}""", "PLAYLIST", playlist, 1))
                    add(RemoteEvent(id(), 3, "PLAYLIST_ENTRY_UPSERTED", 1,
                        """{"server_playlist_id":"$playlist","server_user_track_ref_id":"$track","position_key":"00000000:$entry"}""",
                        "PLAYLIST_ENTRY", entry, 1))
                    if (device == binding) add(RemoteEvent(id(), 4, "PLAYLIST_METADATA_PATCHED", 1,
                        """{"name":"$title"}""", "PLAYLIST", playlist, 2))
                })
                val owner = device.serverProfileId.value
                val titles = PlaylistAnalysis.titles(target, owner).first()
                PlaylistAnalysis.refresh(target, device, titles) { _, readOnly ->
                    assertEquals(device == second, readOnly)
                    reply
                }
                val weights = PlaylistWaveWeights.load(target, owner, binding = device)
                assertEquals(.74, weights.forTheme("workout").values.single(), .0001)
            }
            for ((target, device) in devices) {
                val owner = device.serverProfileId.value
                val titles = PlaylistAnalysis.titles(target, owner).first()
                PlaylistAnalysis.refresh(target, device, titles) { _, _ ->
                    pull(target, device, listOf(RemoteEvent(id(), if (device == binding) 5L else 4L,
                        "PLAYLIST_METADATA_PATCHED", 1, """{"name":"Джаз"}""", "PLAYLIST", playlist, 3)))
                    reply
                }
                assertNull(target.playlistDao().playlistByServerId(owner, playlist)?.waveAnalysisJson)
                val renamed = PlaylistWaveWeights.load(target, owner, binding = device)
                assertTrue(renamed.forTheme("workout").isEmpty())
                assertEquals(1.0, renamed.forTheme("jazz").values.single(), .0001)
                pull(target, device, listOf(RemoteEvent(id(), if (device == binding) 6L else 5L,
                    "AGGREGATE_DELETED", 1, "{}", "PLAYLIST", playlist, 4, "DELETE", id(), Long.MAX_VALUE)))
                assertTrue(PlaylistAnalysis.titles(target, owner).first().isEmpty())
                assertTrue(PlaylistWaveWeights.load(target, owner, binding = device).byTrack.isEmpty())
            }
        } finally {
            secondDb.close()
        }
    }

    @Test fun playlistDescriptionCanBeClearedWithoutClearingMissingFields() = runBlocking {
        seed(profile, "before")
        val id = "aaaaaaaa-0000-4000-8000-000000000004"
        val original = RemoteEvent(UUID.randomUUID().toString(), 1, "PLAYLIST_CREATED", 1,
            """{"name":"Playlist","description":"Details"}""", "PLAYLIST", id, 1)
        assertEquals(true, SyncCoordinator(db, FakeTransport(pull = PullPage("one", false, listOf(original)))).run(binding))
        val patch = original.copy(eventId = UUID.randomUUID().toString(), sequence = 2, eventType = "PLAYLIST_METADATA_PATCHED",
            payloadJson = """{"description":null}""", serverRowVersion = 2)
        assertEquals(true, SyncCoordinator(db, FakeTransport(pull = PullPage("two", false, listOf(patch)))).run(binding))
        val playlist = db.playlistDao().playlistByServerId(profile.value, id)!!
        assertEquals("Playlist", playlist.name)
        assertEquals(null, playlist.description)
        assertFalse(playlist.ownerNamed)
        val rename = patch.copy(eventId = UUID.randomUUID().toString(), sequence = 3, serverRowVersion = 3,
            payloadJson = """{"name":"Тренировка"}""")
        for (cursor in listOf("three", "replay")) {
            assertTrue(SyncCoordinator(db, FakeTransport(pull = PullPage(cursor, false, listOf(rename)))).run(binding))
            assertEquals("Тренировка", db.playlistDao().ownerNamed(profile.value).single().name)
        }
    }

    @Test fun invalidTextRollsBackTheWholePageIncludingSearchAndCursor() = runBlocking {
        seed(profile, "before")
        val serverId = "aaaaaaaa-0000-4000-8000-000000000002"
        val first = RemoteEvent(UUID.randomUUID().toString(), 1, "USER_TRACK_REF_PATCHED", 1,
            """{"title":"Rollback","artist":"Artist"}""", "USER_TRACK_REF", serverId, 1)
        val second = first.copy(eventId = UUID.randomUUID().toString(), sequence = 2, serverRowVersion = 2,
            payloadJson = """{"album":["invalid"]}""")
        runCatching { SyncCoordinator(db, FakeTransport(pull = PullPage("bad", false, listOf(first, second)))).run(binding) }
        assertEquals("before", db.syncDao().cursor(profile.value)?.opaqueCursor)
        assertEquals(null, db.libraryDao().trackRefByServerId(profile.value, serverId))
        assertEquals(0, LocalTrackSearchRepository(db).search("Rollback", profile.value).size)
    }

    @Test fun savedListeningRecoveryClearsOnlyConfirmedRejections() = runBlocking {
        seed(profile, "cursor-a")
        val verifiedByTrack = rejectedListening(411)
        val verifiedByRecording = rejectedListening(412)
        val wrongTime = rejectedListening(413)
        val wrongLength = rejectedListening(414)
        val wrongTrack = rejectedListening(415)
        val absent = rejectedListening(416)
        val otherCode = rejectedListening(417).copy(lastErrorCode = "REQUEST_VALIDATION_FAILED")
        val otherBinding = ClientEventBinding(
            UserId("33333333-3333-4333-8333-333333333334"),
            DeviceId("44444444-4444-4444-8444-444444444445"),
            otherProfile,
            LocalId("55555555-5555-4555-8555-555555555556"),
        )
        seedSecondDevice(db, otherBinding, 1)
        val otherAccount = rejectedListening(418).copy(
            journalLineageId = requireNotNull(db.syncDao().cursor(otherProfile.value)).journalLineageId,
            userId = otherBinding.userId.value,
            deviceId = otherBinding.deviceId.value,
            serverProfileId = otherProfile.value,
        )
        val unrelated = pending(419).copy(state = "DEAD_LETTER", lastErrorCode = "EVENT_HASH_MISMATCH")
        val untouched = listOf(wrongTime, wrongLength, wrongTrack, absent, otherCode, otherAccount, unrelated)
        (untouched + verifiedByTrack + verifiedByRecording).forEach { db.journalDao().insert(it) }
        val checkedCursors = mutableListOf<String?>()
        val recovery = ListeningSyncRecovery(db, { limit, cursor ->
            assertEquals(100, limit)
            checkedCursors.add(cursor)
            if (cursor == null) RemoteHistoryPage(listOf(
                historyFact(verifiedByTrack).copy(recordingId = null),
                historyFact(wrongLength).copy(playedMs = 10),
                historyFact(otherCode),
                historyFact(otherAccount),
                historyFact(unrelated),
            ), "next")
            else RemoteHistoryPage(listOf(
                historyFact(wrongTime).copy(startedAt = Instant.ofEpochMilli(3_000)),
                historyFact(wrongTrack).copy(userTrackRefId = "different", recordingId = null),
                historyFact(verifiedByRecording).copy(userTrackRefId = "redirected"),
            ), null)
        }, checkBinding = {}, nowMs = { 7_000L })

        recovery.reconcile(binding)

        assertEquals(listOf(null, "next"), checkedCursors)
        for (verified in listOf(verifiedByTrack, verifiedByRecording)) {
            val actual = requireNotNull(db.journalDao().event(verified.eventId))
            assertEquals("ACKED", actual.state)
            assertEquals(7_000L, actual.ackedAtMs)
            assertEquals(verified.payloadJson, actual.payloadJson)
            assertTrue(verified.requestHash.contentEquals(actual.requestHash))
        }
        for (original in untouched) {
            val actual = requireNotNull(db.journalDao().event(original.eventId))
            assertEquals("DEAD_LETTER", actual.state)
            assertEquals(original.lastErrorCode, actual.lastErrorCode)
        }
        assertEquals("cursor-a", db.syncDao().cursor(profile.value)?.opaqueCursor)
    }

    @Test fun savedListeningRecoveryRechecksBindingAfterHistoryRead() = runBlocking {
        seed(profile, "cursor-a")
        val verified = rejectedListening(411)
        db.journalDao().insert(verified)
        var active = true
        val recovery = ListeningSyncRecovery(db, { _, _ ->
            active = false
            RemoteHistoryPage(listOf(historyFact(verified)), null)
        }, checkBinding = { check(active) { "PROFILE_CHANGED" } })

        assertEquals("PROFILE_CHANGED", runCatching { recovery.reconcile(binding) }.exceptionOrNull()?.message)
        assertEquals("DEAD_LETTER", db.journalDao().event(verified.eventId)?.state)
    }

    private fun rejectedListening(sequence: Long): OfflineJournalEventEntity {
        val event = pending(sequence)
        return event.copy(
            state = "DEAD_LETTER",
            eventType = "LISTENING_EVENT_RECORDED",
            aggregateType = "LISTENING_EVENT",
            aggregateLocalId = event.eventId,
            payloadJson = """{"started_at_ms":2000,"played_ms":1234,"server_user_track_ref_id":"track","recording_id":"recording"}""",
            lastErrorCode = "EVENT_HASH_MISMATCH",
        )
    }

    private fun historyFact(event: OfflineJournalEventEntity) =
        RemoteHistoryEntry(event.eventId, "track", "recording", 1234, "ORGANIC", Instant.ofEpochMilli(2_000))

    private suspend fun seed(id: ServerProfileId, cursor: String, db: AutPlayDatabase = this.db) {
        val lineage = JournalLineageEntity("77777777-7777-4777-8777-777777777777", binding.userId.value, binding.deviceId.value, binding.journalEpoch!!.value, 1, 1)
        if (db.journalDao().lineageById(lineage.lineageId) == null) db.journalDao().insertLineage(lineage)
        db.syncDao().upsertCursor(SyncCursorEntity(id.value, lineage.lineageId, lineage.deviceId, lineage.journalEpoch, cursor, 0, 0, null, "READY", null, 1))
    }

    private fun pending(sequence: Long) = OfflineJournalEventEntity("${sequence.toString().padStart(8, '0')}-0000-4000-8000-000000000000", "77777777-7777-4777-8777-777777777777", "p$sequence", binding.userId.value, binding.deviceId.value, profile.value, sequence, "USER_TRACK_REF_CREATED", 1, "USER_TRACK_REF", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", null, null, "{}", byteArrayOf(1), 1, "PENDING", 0, null, null, null, null, null)

    private suspend fun seedSecondDevice(
        target: AutPlayDatabase,
        targetBinding: ClientEventBinding,
        now: Long,
    ) {
        val lineageId = "10000000-0000-4000-8000-000000000011"
        target.journalDao().insertLineage(
            JournalLineageEntity(
                lineageId,
                targetBinding.userId.value,
                targetBinding.deviceId.value,
                requireNotNull(targetBinding.journalEpoch).value,
                1,
                now,
            ),
        )
        target.syncDao().upsertCursor(
            SyncCursorEntity(
                targetBinding.serverProfileId.value,
                lineageId,
                targetBinding.deviceId.value,
                targetBinding.journalEpoch.value,
                null,
                0,
                0,
                null,
                "NOT_STARTED",
                null,
                now,
            ),
        )
    }

    private suspend fun bindDevice(
        baseUrl: String,
        token: String,
        targetBinding: ClientEventBinding,
    ) = withContext(Dispatchers.IO) {
        val body = """{"protocol_version":1,"device_id":"${targetBinding.deviceId.value}","server_profile_id":"${targetBinding.serverProfileId.value}","journal_epoch":"${requireNotNull(targetBinding.journalEpoch).value}","user_id":"${targetBinding.userId.value}","device_name":"P14 Android E2E","platform":"ANDROID","app_version":"rc1"}"""
        val request = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/devices/bind")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        OkHttpClient().newCall(request).execute().use { response ->
            check(response.isSuccessful) { "DEVICE_BIND_HTTP_${response.code}" }
        }
    }

    private data class SyncScenario(
        val firstTransport: SyncTransport,
        val secondTransport: SyncTransport,
        val serverAggregateId: () -> String,
        val acceptedEventCount: () -> Int?,
    )

    private class StaticCredentialStore(token: String, private val owner: ServerProfileId? = null) : CredentialStore {
        private val tokenBytes = token.toByteArray()
        override suspend fun read(profileId: ServerProfileId): ByteArray? =
            if (owner == null || profileId == owner) tokenBytes.copyOf() else null
        override suspend fun write(profileId: ServerProfileId, material: ByteArray) = Unit
        override suspend fun clear(profileId: ServerProfileId) = Unit
    }

    private class AckLosingTransport(private val delegate: SyncTransport) : SyncTransport {
        override suspend fun bind(binding: ClientEventBinding) = delegate.bind(binding)
        private var loseFirstAck = true
        var serverAggregateId: String? = null
            private set

        override suspend fun push(
            binding: ClientEventBinding,
            events: List<OfflineJournalEventEntity>,
        ): List<SyncAck> {
            val acknowledgements = delegate.push(binding, events)
            acknowledgements.firstOrNull()?.aggregateServerId?.let { serverAggregateId = it }
            if (loseFirstAck) {
                loseFirstAck = false
                throw IOException("SIMULATED_ACK_LOSS")
            }
            return acknowledgements
        }

        override suspend fun pull(binding: ClientEventBinding, cursor: String?): PullPage =
            delegate.pull(binding, cursor)

        override suspend fun bootstrap(
            binding: ClientEventBinding,
            snapshotId: String?,
            pageToken: String?,
            pendingCount: Int,
        ): BootstrapPage = delegate.bootstrap(binding, snapshotId, pageToken, pendingCount)
    }

    private class CrashAfterCommitRelay : SyncTransport {
        override suspend fun bind(binding: ClientEventBinding) = Unit
        val serverAggregateId = "20000000-0000-4000-8000-000000000001"
        private val accepted = linkedMapOf<String, AcceptedEvent>()
        private var loseFirstAck = true
        val acceptedEventCount: Int get() = accepted.size

        override suspend fun push(
            binding: ClientEventBinding,
            events: List<OfflineJournalEventEntity>,
        ): List<SyncAck> {
            val acknowledgements = events.map { event ->
                val existing = accepted[event.eventId]
                val acceptedEvent = existing ?: AcceptedEvent(
                    requestHash = event.requestHash.copyOf(),
                    remote = RemoteEvent(
                        eventId = UUID.nameUUIDFromBytes("server:${event.eventId}".toByteArray()).toString(),
                        sequence = accepted.size.toLong() + 1,
                        eventType = event.eventType,
                        schemaVersion = event.schemaVersion,
                        payloadJson = event.payloadJson,
                        aggregateType = event.aggregateType,
                        aggregateServerId = serverAggregateId,
                        serverRowVersion = 1,
                    ),
                ).also { accepted[event.eventId] = it }
                check(acceptedEvent.requestHash.contentEquals(event.requestHash)) {
                    "IDEMPOTENCY_HASH_MISMATCH"
                }
                SyncAck(
                    eventId = event.eventId,
                    outcome = if (existing == null) "APPLIED" else "DUPLICATE",
                    originalOutcome = if (existing == null) null else "APPLIED",
                    aggregateType = event.aggregateType,
                    aggregateLocalId = event.aggregateLocalId,
                    aggregateServerId = serverAggregateId,
                    serverRowVersion = 1,
                )
            }
            if (loseFirstAck) {
                loseFirstAck = false
                throw IOException("SIMULATED_ACK_LOSS")
            }
            return acknowledgements
        }

        override suspend fun pull(binding: ClientEventBinding, cursor: String?): PullPage =
            PullPage("cursor-${accepted.size}", false, eventsAfter(cursor))

        override suspend fun bootstrap(
            binding: ClientEventBinding,
            snapshotId: String?,
            pageToken: String?,
            pendingCount: Int,
        ): BootstrapPage = BootstrapPage(
            snapshotId = "30000000-0000-4000-8000-000000000001",
            nextPageToken = null,
            snapshotCursor = "cursor-${accepted.size}",
            hasMore = false,
            events = accepted.values.map { it.remote },
        )

        private fun eventsAfter(cursor: String?): List<RemoteEvent> {
            val sequence = cursor?.substringAfter("cursor-", "0")?.toLongOrNull() ?: 0
            return accepted.values.map { it.remote }.filter { it.sequence > sequence }
        }

        private data class AcceptedEvent(
            val requestHash: ByteArray,
            val remote: RemoteEvent,
        )
    }

    private class FakeTransport(
        private val pull: PullPage = PullPage("next", false, emptyList()),
        private val throwInvalidCursor: Boolean = false,
        private val acks: List<SyncAck> = emptyList(),
        private val bootstrapPages: List<BootstrapPage> = emptyList(),
        private val throwSessionRequired: Boolean = false,
        private val throwInvalidBootstrapOnce: Boolean = false,
    ) : SyncTransport {
        override suspend fun bind(binding: ClientEventBinding) = Unit
        val sent = mutableListOf<app.autplay.data.local.entity.OfflineJournalEventEntity>()
        val sentBatchSizes = mutableListOf<Int>()
        override suspend fun push(binding: ClientEventBinding, events: List<app.autplay.data.local.entity.OfflineJournalEventEntity>): List<SyncAck> {
            sent += events
            sentBatchSizes += events.size
            if (throwSessionRequired) throw SessionRequiredException()
            return acks.filter { ack -> events.any { it.eventId == ack.eventId } }
        }
        override suspend fun pull(binding: ClientEventBinding, cursor: String?): PullPage { if (throwInvalidCursor) throw InvalidCursorException(); return pull }
        private var bootstrapIndex = 0
        val bootstrapRequests = mutableListOf<Pair<String?, String?>>()
        private var invalidBootstrapThrown = false
        override suspend fun bootstrap(binding: ClientEventBinding, snapshotId: String?, pageToken: String?, pendingCount: Int): BootstrapPage {
            bootstrapRequests += snapshotId to pageToken
            if (throwInvalidBootstrapOnce && !invalidBootstrapThrown) {
                invalidBootstrapThrown = true
                throw InvalidBootstrapSnapshotException()
            }
            return bootstrapPages.getOrElse(bootstrapIndex++) { BootstrapPage("88888888-8888-4888-8888-888888888888", null, "next", false, emptyList()) }
        }
    }
}
