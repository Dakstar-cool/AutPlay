package app.autplay.playback

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.application.download.DownloadIntentRepository
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.recommendation.HomeWheelMix
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.recommendation.wheelSelection
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncBindingInitializer
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.download.DownloadStorageClass
import app.autplay.download.MediaDownloadComponents
import app.autplay.stopPlaybackService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Two published originals, a new QA account and an opt-in loopback Sona. No local tag overrides. */
@UnstableApi
class VaultMoodDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val origin = "http://127.0.0.1:18540"

    @Test fun syncedMoodPlaysBothDownloadedOriginals(): Unit = runBlocking {
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" &&
            InstrumentationRegistry.getArguments().getString("vaultMood") == "true")
        val settings = applicationNonSecretSettingsStore(context)
        val original = settings.settings.first()
        check(!context.getDatabasePath(AutPlayDatabase.DATABASE_NAME).exists() &&
            original.activeUserId == null && original.activeServerProfileId == null &&
            original.portableAccountId == null) { "A fresh QA install is required" }

        val setup = OkHttpClient.Builder().followRedirects(false).callTimeout(10, TimeUnit.SECONDS).build()
            .newCall(Request.Builder().url("$origin/fixture").build()).execute().use {
                check(it.isSuccessful)
                Json.parseToJsonElement(it.body.string()).jsonObject
            }
        val fields = setup.getValue("binding").jsonObject
        val profile = ServerProfileId(fields.text("server_profile_id"))
        val binding = ClientEventBinding(UserId(fields.text("user_id")), DeviceId(fields.text("device_id")),
            profile, LocalId(fields.text("journal_epoch")))
        val tracks = setup.getValue("tracks").jsonArray.map { it.jsonObject }
        assertEquals(2, tracks.size)
        val credentials = AndroidKeystoreCredentialStore(context)
        try {
            credentials.write(profile, SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("qa-mood", null, 0)))
            // Both origins are loopback-only even when Android marks the ADB Wi-Fi link as metered.
            settings.update(NonSecretSettings(activeServerProfileId = profile, activeUserId = binding.userId,
                deviceId = binding.deviceId, serverBaseUrl = origin, streamBaseUrl = origin,
                downloadOnMeteredNetwork = true))
            val db = AutPlayRuntime.database(context)
            SyncBindingInitializer(db).ensure(binding)
            assertTrue("Sona sync", AutPlayRuntime.syncCoordinator(context, binding).run(binding))
            assertEquals("READY", db.syncDao().cursor(profile.value)?.bootstrapState)
            val refs = tracks.map { track ->
                val row = requireNotNull(db.libraryDao().trackRefByServerId(profile.value, track.text("user_track_ref_id")))
                assertEquals(track.text("recording_id"), row.serverRecordingId)
                row.localUserTrackRefId
            }
            assertEquals(2, refs.toSet().size)
            val metadata = db.trackMetadataDao().forTracks(profile.value, refs)
            assertEquals(refs.toSet(), metadata.map { it.localUserTrackRefId }.toSet())
            for (row in metadata) {
                val payload = Json.parseToJsonElement(row.payloadJson).jsonObject
                val inferred = payload.getValue("audio_moods_v1").jsonArray
                assertTrue(inferred.any { it.jsonPrimitive.content == "calm" })
                assertEquals(inferred, payload.getValue("fields").jsonObject["moods"])
            }
            for ((index, track) in tracks.withIndex()) download(db, profile, refs[index], track)
            play(db, binding, refs.toSet())
        } finally {
            try {
                stopPlaybackService()
            } finally {
                settings.update(original)
                credentials.clear(profile)
                AutPlayRuntime.closeDatabaseForTests()
            }
        }
    }

    private suspend fun download(db: AutPlayDatabase, profile: ServerProfileId, ref: String, track: JsonObject) {
        val intent = DownloadIntentRepository(context, db).requestPreferredVaultDownload(
            LocalId(ref), profile, DownloadStorageClass.USER_DOWNLOAD, System.currentTimeMillis())
        assertEquals(track.text("audio_variant_id"), intent.serverAudioVariantId)
        val size = track.getValue("size").jsonPrimitive.long
        withTimeout(90_000) {
            while (true) {
                val state = requireNotNull(db.localAudioDao().downloadIntent(intent.downloadIntentId))
                check(state.state !in setOf("CANCELLED", "FAILED")) { "Download stopped: ${state.failureCode}" }
                if (state.state == "COMPLETED") break
                delay(200)
            }
        }
        val index = MediaDownloadComponents.get(context).downloadManager.downloadIndex
        val result = requireNotNull(index.getDownload(requireNotNull(intent.media3DownloadId)))
        assertEquals(Download.STATE_COMPLETED, result.state)
        assertEquals(size, result.bytesDownloaded)
    }

    private suspend fun play(db: AutPlayDatabase, binding: ClientEventBinding, refs: Set<String>) {
        val profile = binding.serverProfileId.value
        val selection = db.wheelSelection(profile, "calm", refs.toList())
        assertTrue(refs.all(selection::contains))
        // Two short originals can still be played directly, even when hidden from the wheel.
        val mix = HomeWheelMix("calm", null, refs)
        val guard = requireNotNull(CoreProductRepository(db).ordinaryPlaybackReplacementGuard(profile))
        val id = requireNotNull(PersonalWaveQueue(db).start(binding, guard, false, { true }, mix) { _, _ ->
            error("A downloaded mood mix must not request a remote ranking")
        })
        val snapshot = requireNotNull(db.queueDao().activeSnapshotOnce())
        assertEquals("calm", PersonalWaveSession.genreOf(snapshot.sourceContextId))
        val entries = db.queueDao().entries(id.value, 3)
        assertEquals(2, entries.size)
        assertEquals(refs, entries.map { it.localUserTrackRefId }.toSet())
        val player = ServicePlaybackSessionOwner(context)
        for ((index, entry) in entries.withIndex()) {
            player.dispatch(if (index == 0) PlaybackCommand.StartQueue(id) else PlaybackCommand.Next)
            withTimeout(20_000) {
                PlaybackRuntimeState.state.first {
                    it.isPlaying && it.queueSnapshotId == id.value && it.queueEntryId == entry.queueEntryId &&
                        it.localUserTrackRefId == entry.localUserTrackRefId && it.positionMs >= 2_000
                }
            }
        }
        player.dispatch(PlaybackCommand.Pause)
    }

    private fun JsonObject.text(name: String): String = getValue(name).jsonPrimitive.content
}
