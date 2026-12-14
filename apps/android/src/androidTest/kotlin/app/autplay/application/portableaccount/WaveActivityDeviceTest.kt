package app.autplay.application.portableaccount

import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.recommendation.ActivityListening
import app.autplay.application.recommendation.rankActivityTracks
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in pair of QA installations, using only the disposable loopback account fixture. */
class WaveActivityDeviceTest {
    @Test fun transferAcrossInstallations(): Unit = runBlocking {
        val role = InstrumentationRegistry.getArguments().getString("waveActivityRole")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" && role in setOf("sender", "receiver"))
        val url = "http://127.0.0.1:18537"
        val client = OkHttpClient.Builder().followRedirects(false).build()
        val account = client.newCall(Request.Builder().url("$url/fixture").build()).execute().use {
            check(it.isSuccessful)
            Json.parseToJsonElement(it.body.string()).jsonObject.getValue("account_id").jsonPrimitive.content
        }
        val profile = ServerProfileId(LocalId.random().value)
        val binding = ClientEventBinding(UserId(account), DeviceId(LocalId.random().value), profile)
        val credentials = object : CredentialStore {
            override suspend fun read(profileId: ServerProfileId): ByteArray? = if (profileId == profile)
                SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("qa-$role", null, 0)) else null
            override suspend fun write(profileId: ServerProfileId, material: ByteArray) = error("Unexpected rotation")
            override suspend fun clear(profileId: ServerProfileId) = Unit
        }
        val name = "wave-activity-${System.nanoTime()}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            val repository = PortableAccountDataRepository(db)
            repository.persistOwnership(account, profile.value)
            val track = LocalId.random()
            val recording = "40000000-0000-4000-8000-000000000022"
            db.libraryDao().upsertTrackRef(UserTrackRefEntity(track.value, null, null, recording, "RESOLVED",
                "QA recording", "QA artist", null, 180_000, null, "CLEAN", null, 0, 1, 1, null, profile.value))
            val now = System.currentTimeMillis()
            if (role == "sender") {
                val writer = LibraryVerticalSliceRepository(db)
                suspend fun play(number: Int, activity: String, reason: String, played: Long, excluded: Boolean = false) {
                    writer.recordListening(binding, LocalId.random(), track, played, 180_000, excluded, "WAVE",
                        now = now - (6 - number) * 180_000L, startedAtMs = now - (7 - number) * 180_000L,
                        waveActivityId = activity, waveSessionId = LocalId.random().value,
                        waveMetadataRevision = 42, waveEndReason = reason)
                }
                play(1, "sleep", "MANUAL_NEXT", 0)
                play(2, "sleep", "MANUAL_NEXT", 4_000)
                play(3, "sleep", "SLEEP_TIMER", 2_000)
                play(4, "calm", "AUTO", 175_000)
                play(5, "sleep", "MANUAL_NEXT", 2_000, excluded = true)
            } else {
                assertTrue(db.historyDao().activityListens(profile.value, 0, now, null).isEmpty())
            }
            val transport = OkHttpPortableAccountDataTransport(url, profile, credentials, client = client)
            repeat(2) {
                val sync = PortableAccountDataSync(repository, transport, maxPages = 32)
                assertEquals(PortableAccountDataSyncOutcome.COMPLETE, sync.run(account, profile.value))
                assertEquals(true, transport.waveActivitySupported)
                val records = repository.listeningPage(account)
                assertEquals(5, records.size)
                assertEquals(4, records.count { it.document["wave_activity"]?.jsonObject
                    ?.get("metadata_revision")?.jsonPrimitive?.content == "42" })
                // Force the same page through the receiver again, independently of its cursor.
                val first = PortableDataCursor("1970-01-01T00:00:00Z", PortableAccountDataCodec.ZERO_ID)
                repository.mergeRecords(account, transport.download(account, "records", first).records)
                val rows = db.historyDao().activityListens(profile.value, now - ActivityListening.WINDOW_MS, now, null)
                assertEquals(4, rows.size)
                assertTrue(rows.all { it.refId == track.value })
                assertEquals(2, rows.count { it.reason == "MANUAL_NEXT" })
                assertEquals(1, rows.count { it.reason == "SLEEP_TIMER" })
                val preferences = ActivityListening.preferences(rows, now)
                assertTrue(preferences.getValue("calm") > preferences.getValue("sleep"))
                assertEquals(2.0, ActivityListening.penalties(rows, "sleep", now).getValue(track.value), 0.02)
                val candidates = listOf(track.value, LocalId.random().value, LocalId.random().value)
                assertEquals(track.value, db.rankActivityTracks(profile.value, "sleep", candidates, now).last())
                assertEquals(candidates, db.rankActivityTracks(profile.value, "calm", candidates, now))
                assertEquals(candidates, db.rankActivityTracks(LocalId.random().value, "sleep", candidates, now))
            }
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
