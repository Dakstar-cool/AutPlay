package app.autplay.voice

import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.projectMetadata
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.local.entity.RecommendationPackEntity
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.erdtman.jcs.JsonCanonicalizer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceSimilarPolicyRoomTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "voice-similar-" + id() + ".db"
    private val profile = id()
    private val user = id()
    private val device = id()
    private val owner = ClientEventBinding(UserId(user), DeviceId(device), ServerProfileId(profile))
    private lateinit var db: AutPlayDatabase

    private fun id() = LocalId.random().value

    @Before fun setup() {
        db = AutPlayDatabase.open(context, name)
    }

    @After fun close() {
        db.close()
        context.deleteDatabase(name)
    }

    private suspend fun song(title: String, recording: String = id(), personal: Boolean = true): String {
        val ref = id()
        db.libraryDao().upsertTrackRef(UserTrackRefEntity(ref, id(), null, recording, "RESOLVED",
            title, "Группа", null, 180000, 1.0, "CLEAN", 1, 0, 1, 1, null, profile))
        db.libraryDao().upsertEntry(LibraryEntryEntity(id(), null, ref, 1, "LOCAL", "LOCAL",
            "CLEAN", null, 0, null, 1, profile, personalSave = personal))
        db.localAudioDao().upsertState(LocalAudioStateEntity(
            id(), ref, null, null, "content://media/audio/$ref", true, null,
            null, null, null, null, null, null, null, null, 180000, "AVAILABLE", "USER_IMPORT",
            null, null, null, 1, 1,
        ))
        db.withWriteTransaction {
            val metadata = """{"revision":1,"state":"READY","fields":{"genres":["rock"],"moods":["energy"]}}"""
            assertTrue(db.projectMetadata(profile, ref, Json.parseToJsonElement(metadata).jsonObject))
        }
        return ref
    }

    private suspend fun queue(source: String): String {
        val snapshot = LocalId.random()
        val entry = NewPlaybackQueueEntry(LocalId.random(), LocalId(source), "LIBRARY", "LOCAL_THEN_VAULT")
        PlaybackPersistenceRepository(db).activateQueue(snapshot, listOf(entry), "LIBRARY", null, profile, "GENERAL", 1)
        return snapshot.value
    }

    @Test fun serviceRowsNeedMembershipAndRemovingTheLastLikeRevokesIt() = runBlocking {
        val source = song("Источник")
        val snapshot = queue(source)
        val ref = song("Служебная запись", personal = false)
        val search = SimilarTrackSearch(db, owner, null, false)
        assertNull(search.choose(snapshot, source) { true })
        val like = UserTrackPreferenceEntity(ref, "LIKED", null, false, "CLEAN", 0, 2, profile, likedAtMs = 2)
        db.libraryDao().upsertPreference(like)
        assertEquals(ref, search.choose(snapshot, source) { true }?.entry?.trackRefId?.value)
        assertNull(search.choose(snapshot, source) {
            db.libraryDao().upsertPreference(like.copy(preference = "NEUTRAL", likedAtMs = null))
            true
        })
    }

    @Test fun relinkDuringAudioProbeFallsBackAndRelinkBeforeInsertCancelsEdit(): Unit = runBlocking {
        val original = id()
        val source = song("Источник", original)
        val snapshot = queue(source)
        val refs = listOf(song("Север"), song("Восток")).sorted()
        val search = SimilarTrackSearch(db, owner, null, false)
        val attempts = mutableListOf<String>()
        suspend fun relink(ref: String) {
            val row = requireNotNull(db.libraryDao().trackRef(ref))
            db.libraryDao().upsertTrackRef(row.copy(serverRecordingId = original))
        }
        val pick = requireNotNull(search.choose(snapshot, source) { ref ->
            attempts += ref
            if (ref == refs.first()) relink(ref)
            true
        })
        assertEquals(refs, attempts)
        assertEquals(refs.last(), pick.entry.trackRefId.value)
        val before = db.queueDao().entries(snapshot, 10)
        val guard = app.autplay.application.playback.QueueEditGuard(before.single().queueEntryId,
            before.map { it.queueEntryId }) { true }
        val editor = app.autplay.application.playback.QueueEditorRepository(db, object : app.autplay.playback.PlaybackSessionOwner {
            override suspend fun dispatch(command: app.autplay.playback.PlaybackCommand) = error("Stale edit")
        })
        relink(refs.last())
        val result = runCatching { editor.addNext(pick.entry, profile, LocalId(snapshot), guard, pick.stillEligible) }
        assertEquals("QUEUE_TRACK_CHANGED", (result.exceptionOrNull() as? app.autplay.application.playback.QueueEditFailure)?.code)
        assertEquals(before, db.queueDao().entries(snapshot, 10))
        assertNull(search.choose(snapshot, source) { true })
    }

    @Test fun guestBanDuringAudioProbeAndExistingVetoesCannotEnterSimilarQueue(): Unit = runBlocking {
        val source = song("Текущая")
        val snapshot = queue(source)
        val disliked = song("Дизлайк")
        val veto = song("Вне вкусов")
        db.libraryDao().upsertPreference(UserTrackPreferenceEntity(disliked, "DISLIKED", null, false, "CLEAN", 0, 1, profile))
        db.libraryDao().upsertPreference(UserTrackPreferenceEntity(veto, "NEUTRAL", null, true, "CLEAN", 0, 1, profile))
        val denied = song("Уже исключён")
        db.excludeGuest(profile, denied)
        val remaining = listOf(song("Солист"), song("Дуэт")).sorted()
        val attempts = mutableListOf<String>()
        val search = SimilarTrackSearch(db, owner, null, false)
        val selected = requireNotNull(search.choose(snapshot, source) { ref ->
            attempts += ref
            if (ref == remaining.first()) db.excludeGuest(profile, ref)
            true
        })
        assertEquals(remaining, attempts)
        assertEquals(remaining.last(), selected.entry.trackRefId.value)
        db.excludeGuest(profile, remaining.last())
        assertNull(search.choose(snapshot, source) { true })
        assertEquals(listOf(source), db.queueDao().entries(snapshot, 10).map { it.localUserTrackRefId })
    }

    @Test fun freshPackDoesNotPromoteAnUnprojectedVariationToOriginal() = runBlocking {
        val source = song("Источник")
        val snapshot = queue(source)
        val recording = id()
        song("Присланная версия", recording)
        val allowed = song("Другой трек")
        val pack = id()
        val now = System.currentTimeMillis()
        val expires = now + 60_000
        val raw = """
            {"payload_version":1,"offline_pack_id":"$pack","recommendation_request_id":"${id()}",
             "user_id":"$user","device_id":"$device","pipeline":{"key":"cpu_baseline","version":"cpu-v1",
             "manifest_sha256":"${"a".repeat(64)}"},"input_snapshot_sha256":"${"b".repeat(64)}",
             "catalog_snapshot":7,"availability_snapshot":"availability-7","created_at_ms":$now,"expires_at_ms":$expires,
             "request":{"schema_version":1,"canonicalization_version":1,"surface":"home","context":"GENERAL",
             "limit":1,"exploration":0.1,"seed":42,"shadow":false},"items":[{"offline_pack_id":"$pack",
             "recording_id":"$recording","source_rank":1,"pack_position":1,"section":"for_you","score":1.0,
             "reason_code":"LIKED_ORIGINAL_VERSION","reason_codes":["LIKED_ORIGINAL_VERSION","FREQUENT_WAVE_SKIPS"],
             "contributions":[{"source_key":"library_affinity","source_version":"1","source_rank":1,
             "raw_score":1.0,"provenance":{"kind":"explicit"}}]}]}
        """.trimIndent()
        val bytes = JsonCanonicalizer(raw).encodedString.toByteArray()
        db.recommendationPackDao().upsert(RecommendationPackEntity(pack, profile, user, 7, "cpu-v1", 1,
            "RAW_JSON", bytes, MessageDigest.getInstance("SHA-256").digest(bytes), now, expires))
        val hints = requireNotNull(PersonalWaveQueue(db).cachedHints(owner, now + 1))
        assertEquals(mapOf(recording to 1), hints.ranks)
        assertEquals(setOf(recording), hints.confirmedVariations)
        assertEquals(setOf(recording), hints.lessFrequent)
        val selected = SimilarTrackSearch(db, owner, null, false).choose(snapshot, source) { true }
        assertEquals(allowed, selected?.entry?.trackRefId?.value)
    }
}
