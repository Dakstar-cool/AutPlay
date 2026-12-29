package app.autplay.application.recommendation

import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.OrdinaryQueueReplacementGuard
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.server.ServerRecommendationItem
import app.autplay.application.server.ServerRecommendationResult
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.ListeningEventEntity
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.local.entity.RecommendationPackEntity
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.security.SessionRequiredException
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.playback.PlaybackSessionOwnerBinding
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.erdtman.jcs.JsonCanonicalizer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class PersonalWaveFallbackRoomTest {
    private fun id() = LocalId.random().value
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "wave-fallback-${id()}.db"
    private val owner = ClientEventBinding(UserId(id()), DeviceId.random(), ServerProfileId(id()))
    private val profile = owner.serverProfileId.value
    private val guard = OrdinaryQueueReplacementGuard(null, null, profile)
    private lateinit var db: AutPlayDatabase

    @Before fun open() { db = AutPlayDatabase.open(context, name) }

    @After fun close() {
        if (::db.isInitialized) db.close()
        context.deleteDatabase(name)
    }

    private suspend fun add(artist: String, status: String? = "VAULT", local: Boolean = false): String {
        val ref = id()
        db.libraryDao().upsertTrackRef(UserTrackRefEntity(
            ref, id(), null, id(), "RESOLVED", ref, artist, null, 180000, null,
            "CLEAN", 1, 0, 1, 1, null, profile,
        ))
        if (status != null) db.libraryDao().upsertEntry(LibraryEntryEntity(
            id(), id(), ref, 1, "IMPORT", status, "CLEAN", 1, 0, null, 1, profile,
        ))
        if (local) db.localAudioDao().upsertState(LocalAudioStateEntity(
            id(), ref, null, null, "content://media/audio/$ref", true, null,
            null, null, null, null, null, null, null, null, 180000, "AVAILABLE", "USER_IMPORT",
            null, null, null, 1, 1,
        ))
        return ref
    }

    @Test fun timeoutBalancesSixLocalSongsAndASingleAgainstVaultAndRefillsWithoutRepeats(): Unit = runBlocking {
        val local = List(6) { add("One artist", local = true) } + add("Single", "PENDING", local = true)
        val vault = List(45) { add("Other $it") }
        val allowed = (local + vault).toSet()
        add("No audio", "PENDING")
        add("Synced without a library entry", null)
        val blocked = add("Disliked")
        db.libraryDao().upsertPreference(UserTrackPreferenceEntity(blocked, "DISLIKED", null, false, "CLEAN", 0, 1, profile))
        val wave = requireNotNull(PersonalWaveQueue(db).start(owner, guard, true, { true }) { _, _ -> throw IOException() })
        val first = db.queueDao().entries(wave.value, 200)
        assertEquals(20, first.size)
        val next = PlaybackPersistenceRepository(db).extendWave(wave.value, first.last().queueEntryId, first.size,
            owner, online = true, remote = null)
        assertEquals(20, next.size)
        val refs = (first + next).map { it.localUserTrackRefId }
        assertEquals(40, refs.distinct().size)
        assertTrue(allowed.containsAll(refs))
        assertTrue(first.count { it.localUserTrackRefId in vault } >= 18)
        assertTrue((first + next).all { it.sourceOrigin == "WAVE" && it.recommendationAttributionJson == null })
    }

    @Test fun offlineDisconnectedAndExpiredSessionsDoNotAcquireVaultCandidates(): Unit = runBlocking {
        add("Stream only")
        val queue = PersonalWaveQueue(db)
        assertNull(queue.start(owner, guard, false, { true }) { _, _ -> error("Offline request") })
        assertNull(queue.start(owner, guard, true, { true }) { _, _ -> throw SessionRequiredException() })
        assertNull(PersonalWaveQueue(db) { false }.start(owner, guard, true, { true }) { _, _ -> throw IOException() })
        val local = add("On the phone", "PENDING", local = true)
        val wave = requireNotNull(queue.start(owner, guard, false, { true }) { _, _ -> error("Offline request") })
        assertEquals(local, db.queueDao().entries(wave.value, 200).single().localUserTrackRefId)
    }

    @Test fun unfamiliarWaveSkipsTheCurrentListenBeforeFinalization(): Unit = runBlocking {
        val ref = add("Current")
        val recording = requireNotNull(db.libraryDao().trackRef(ref)?.serverRecordingId)
        val current = LocalId.random()
        val playing = LocalId.random()
        val persistence = PlaybackPersistenceRepository(db)
        persistence.activateQueue(current,
            listOf(NewPlaybackQueueEntry(playing, LocalId(ref), "LIBRARY", "LOCAL_THEN_VAULT")),
            "USER", null, profile, "GENERAL", 1)
        persistence.startSession(playing, 0, 2,
            PlaybackSessionOwnerBinding(owner.userId.value, owner.deviceId.value, profile))
        val replace = guard.copy(snapshotId = current.value, queueType = "USER")
        val next = PersonalWaveQueue(db).start(owner, replace, true, { true }, unfamiliarOnly = true) { _, _ ->
            ServerRecommendationResult(id(), "served",
                listOf(ServerRecommendationItem(recording, 1, 0.8, "AUDIO_SIMILARITY", "for_you")))
        }
        assertNull(next)
        assertEquals(current.value, db.queueDao().activeSnapshotOnce()?.queueSnapshotId)
    }

    @Test fun unfamiliarWaveIgnoresPreparedOrdinaryRankingOnFailure(): Unit = runBlocking {
        val local = add("Local", local = true)
        val recording = requireNotNull(db.libraryDao().trackRef(local)?.serverRecordingId)
        val queue = PersonalWaveQueue(db)
        val ready = CompletableDeferred<Unit>()
        val preparation = launch {
            queue.prepare(owner, { _, wave ->
                assertFalse(wave.unfamiliarOnly)
                ready.complete(Unit)
                ServerRecommendationResult(id(), "served",
                    listOf(ServerRecommendationItem(recording, 1, 0.8, "LIKED_TRACK", "for_you")))
            }) {}
        }
        try {
            withTimeout(5_000) { ready.await() }
            var requests = 0
            val failure = runCatching {
                queue.start(owner, guard, true, { true }, unfamiliarOnly = true) { _, session ->
                    requests++
                    assertTrue(session.unfamiliarOnly)
                    throw IOException()
                }
            }.exceptionOrNull()
            assertEquals(1, requests)
            assertEquals("UNFAMILIAR_WAVE_UNAVAILABLE", failure?.message)
            assertNull(db.queueDao().activeSnapshotOnce())
        } finally {
            preparation.cancelAndJoin()
        }
    }

    @Test fun unfamiliarWaveChecksLocalHistoryAndDoesNotRecycleOrSubstitute(): Unit = runBlocking {
        val liked = add("Saved", local = true)
        val rated = add("Rated")
        val heard = add("Heard")
        val fresh = add("Fresh")
        val extra = add("Unranked", local = true)
        db.libraryDao().upsertPreference(UserTrackPreferenceEntity(liked, "LIKED", null, false, "DIRTY", 0, 1, profile))
        db.libraryDao().upsertPreference(UserTrackPreferenceEntity(rated, "NEUTRAL", 4, false, "DIRTY", 0, 1, profile))
        db.historyDao().insert(ListeningEventEntity(
            id(), heard, null, 1, 2000, 180000, null, "WAVE", "GENERAL", null, "NONE",
            false, "DIRTY", 1, serverProfileId = profile, waveActivityId = "work",
        ))
        suspend fun page(vararg refs: String) = ServerRecommendationResult(id(), "served",
            refs.mapIndexed { i, ref ->
                val recording = requireNotNull(db.libraryDao().trackRef(ref)?.serverRecordingId)
                ServerRecommendationItem(recording, i + 1, 0.6, "AUDIO_SIMILARITY", "for_you")
            })
        val queue = PersonalWaveQueue(db)
        val wave = requireNotNull(queue.start(owner, guard, true, { true }, unfamiliarOnly = true) { _, session ->
            assertTrue(session.unfamiliarOnly)
            page(liked, rated, heard, fresh)
        })
        val entry = db.queueDao().entries(wave.value, 200).single()
        assertEquals(fresh, entry.localUserTrackRefId)
        val persistence = PlaybackPersistenceRepository(db)
        val restored = requireNotNull(persistence.restoreActive())
        val refill = requireNotNull(persistence.prepareWaveContinuation(restored, owner))
        assertTrue(refill.session.unfamiliarOnly)
        assertEquals(listOf(db.libraryDao().trackRef(fresh)?.serverRecordingId), refill.excludedRecordingIds)
        for (result in listOf(null, page(), page(liked, heard))) {
            assertTrue(persistence.extendWave(wave.value, entry.queueEntryId, 1, owner, true, result,
                playingEntryId = entry.queueEntryId).isEmpty())
        }
        val added = persistence.extendWave(wave.value, entry.queueEntryId, 1, owner, true, page(extra))
        assertEquals(extra, added.single().localUserTrackRefId)
        val replace = guard.copy(snapshotId = wave.value, queueType = "USER")
        assertNull(queue.start(owner, replace, true, { true }, unfamiliarOnly = true) { _, _ -> page() })
        assertTrue(runCatching {
            queue.start(owner, replace, false, { true }, unfamiliarOnly = true) { _, _ -> error("Offline request") }
        }.isFailure)
        assertEquals(wave.value, db.queueDao().activeSnapshotOnce()?.queueSnapshotId)
    }

    @Test fun aFreshPackWithOnlyOneDownloadDoesNotHideVaultOrClaimItsImpressions(): Unit = runBlocking {
        val local = add("Local", local = true)
        val streams = List(25) { add("Stream $it") }
        val recording = requireNotNull(db.libraryDao().trackRef(local)).serverRecordingId
        val now = System.currentTimeMillis()
        val pack = id()
        val payload = """{
            "payload_version":1,"offline_pack_id":"$pack","recommendation_request_id":"${id()}",
            "user_id":"${owner.userId.value}","device_id":"${owner.deviceId.value}",
            "pipeline":{"key":"cpu_baseline","version":"cpu-v1","manifest_sha256":"${"a".repeat(64)}"},
            "input_snapshot_sha256":"${"b".repeat(64)}","catalog_snapshot":7,"availability_snapshot":"availability-7",
            "created_at_ms":$now,"expires_at_ms":${now + 60000},
            "request":{"schema_version":1,"canonicalization_version":1,"surface":"home","context":"GENERAL",
                "limit":1,"exploration":0.1,"seed":42,"shadow":false},
            "items":[{"offline_pack_id":"$pack","recording_id":"$recording","source_rank":1,"pack_position":1,
                "section":"for_you","score":1.0,"reason_code":"AFFINITY","reason_codes":["AFFINITY"],
                "contributions":[{"source_key":"library_affinity","source_version":"1","source_rank":1,
                    "raw_score":1.0,"provenance":{"kind":"explicit"}}]}]
        }"""
        val bytes = JsonCanonicalizer(payload).encodedString.toByteArray()
        OfflineRecommendationRepository(db).storeVerifiedPack(RecommendationPackEntity(
            pack, profile, owner.userId.value, 7, "cpu-v1", 1, "RAW_JSON", bytes,
            MessageDigest.getInstance("SHA-256").digest(bytes), now, now + 60000,
        ), owner, now)
        val wave = requireNotNull(PersonalWaveQueue(db).start(owner, guard, true, { true }) { _, _ -> throw IOException() })
        val queue = db.queueDao().entries(wave.value, 200)
        assertEquals(20, queue.size)
        val fromPack = queue.single { it.sourceOrigin == "RECOMMENDED" }
        assertEquals(local, fromPack.localUserTrackRefId)
        assertTrue(requireNotNull(fromPack.recommendationAttributionJson).contains(pack))
        assertEquals(19, queue.count { it.localUserTrackRefId in streams &&
            it.sourceOrigin == "WAVE" && it.recommendationAttributionJson == null })
    }
}
