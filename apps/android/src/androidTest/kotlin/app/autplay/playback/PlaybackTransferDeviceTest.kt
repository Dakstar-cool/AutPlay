package app.autplay.playback

import android.content.ComponentName
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncBindingInitializer
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.myWaveNetworkAvailable
import app.autplay.stopPlaybackService
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run both roles concurrently on fresh, disposable QA installations with the loopback fixture. */
@UnstableApi
class PlaybackTransferDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val role = InstrumentationRegistry.getArguments().getString("playbackRole")
    private val origin = "http://127.0.0.1:18539"
    private val client = OkHttpClient.Builder().followRedirects(false).callTimeout(5, TimeUnit.SECONDS).build()
    private val owner = ServicePlaybackSessionOwner(context)
    private val tracks = List(4) { LocalId.random() }
    private val order = listOf(0, 1, 2, 1, 3).map { tracks[it] }
    private lateinit var db: AutPlayDatabase
    private lateinit var binding: ClientEventBinding
    private lateinit var controller: MediaController

    @Test fun transferBothWays(): Unit = runBlocking {
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" && role in setOf("sender", "receiver"))
        check(myWaveNetworkAvailable(context)) { "The emulator needs an active network for account playback" }
        val settings = applicationNonSecretSettingsStore(context)
        val original = settings.settings.first()
        val name = AutPlayDatabase.DATABASE_NAME
        check(!context.getDatabasePath(name).exists() && original.activeUserId == null &&
            original.activeServerProfileId == null && original.portableAccountId == null) { "A fresh QA install is required" }
        val setup = fixture()
        val profile = ServerProfileId(LocalId.random().value)
        binding = ClientEventBinding(UserId(setup.getValue("account_id").jsonPrimitive.content),
            DeviceId(setup.getValue("device_id").jsonPrimitive.content), profile)
        val credentials = AndroidKeystoreCredentialStore(context)
        try {
            credentials.write(profile, SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("qa-$role", null, 0)))
            settings.update(NonSecretSettings(activeServerProfileId = profile, activeUserId = binding.userId,
                deviceId = binding.deviceId, serverBaseUrl = origin, streamBaseUrl = origin))
            db = AutPlayRuntime.database(context)
            SyncBindingInitializer(db).ensure(binding)
            seed(setup.getValue("recordings").jsonArray.map { it.jsonPrimitive.content })
            val token = SessionToken(context, ComponentName(context, AutPlayPlaybackService::class.java))
            controller = MediaController.Builder(context, token).buildAsync().get(10, TimeUnit.SECONDS)
            if (role == "sender") sendAndRecover() else receiveAndReturn()
        } finally {
            try {
                if (::controller.isInitialized) withContext(Dispatchers.Main) {
                    if (controller.isPlaying) controller.pause()
                    controller.release()
                }
                stopPlaybackService()
            } finally {
                AutPlayRuntime.closeDatabaseForTests()
                context.deleteDatabase(name)
                settings.update(original)
                credentials.clear(profile)
                assertFalse(context.getDatabasePath(name).exists())
                assertNull(credentials.read(profile))
                assertNull(settings.settings.first().activeUserId)
            }
        }
    }

    private suspend fun seed(recordings: List<String>) {
        assertEquals(tracks.size, recordings.size)
        val provider = instrumentation.context.packageName + ".readable"
        tracks.forEachIndexed { index, track ->
            val recording = recordings[index]
            // Exercise both the stable server ref and the recording-only fallback on return.
            val remote = if (index == 2) null else UUID.nameUUIDFromBytes(recording.toByteArray()).toString()
            db.libraryDao().upsertTrackRef(UserTrackRefEntity(track.value, remote, null, recording, "RESOLVED",
                "QA song $index", "QA artist $index", null, 40_000, null, "CLEAN", 1, 0, 1, 1, null,
                binding.serverProfileId.value))
            val sample = if (index == 2) "pulsed-tone" else "tone"
            db.localAudioDao().upsertState(LocalAudioStateEntity(LocalId.random().value, track.value, null, null,
                "content://$provider/audio/$index/$sample", false, null, null, null, null, "pcm_s16le", "wav",
                128_000, 8_000, 1, 40_000, "AVAILABLE", "USER_IMPORT", 640_044, null, null, 1, 1))
        }
    }

    private suspend fun sendAndRecover() {
        awaitStage(1)
        val wave = PersonalWaveSession.start("GENERAL", genre = "calm")
        val entries = order.map { NewPlaybackQueueEntry(LocalId.random(), it, "WAVE", "LOCAL_THEN_VAULT") }
        PlaybackPersistenceRepository(db).activateQueue(wave.id, entries, "USER", wave.queueContext(binding),
            binding.serverProfileId.value, wave.mode, System.currentTimeMillis(), startEntryId = entries[1].queueEntryId,
            startPositionMs = 7_000, startRepeatMode = "ALL")
        owner.dispatch(PlaybackCommand.StartQueue(wave.id))
        checkPlaying(1, 7_000)
        advance(2)
        awaitPaused()
        awaitStage(3)
        takeOver(2)
        assertTrue(db.queueDao().activeSnapshotOnce()?.queueSnapshotId != wave.id.value)
        advance(4)
        awaitStage(5)
        owner.dispatch(PlaybackCommand.Pause)
        awaitPaused()
        val server = AutPlayRuntime.serverFeatures(context, binding)
        await("release of the last lease", interval = 250) { server.onlinePlayback().state == "idle" }
        advance(6)
    }

    private suspend fun receiveAndReturn() {
        advance(1)
        awaitStage(2)
        takeOver(1)
        owner.dispatch(PlaybackCommand.Next)
        checkPlaying(2, 0)
        owner.dispatch(PlaybackCommand.SeekTo(14_000))
        checkPlaying(2, 14_000)
        advance(3)
        awaitPaused()
        awaitStage(4)
        advance(5)
    }

    private suspend fun takeOver(index: Int) {
        await("other device playing") { PlaybackRuntimeState.online.value.otherDevice != null }
        owner.dispatch(PlaybackCommand.TransferOnline)
        await("transferred entry $index") {
            val state = PlaybackRuntimeState.state.value
            state.isPlaying && state.localUserTrackRefId == order[index].value
        }
        val positions = fixture().getValue("positions").jsonArray
        assertEquals(index, positions.size)
        val position = positions.last().jsonPrimitive.long
        assertTrue(position >= index * 7_000L)
        checkPlaying(index, position)
    }

    private suspend fun checkPlaying(index: Int, position: Long) {
        await("playing entry $index") {
            val state = PlaybackRuntimeState.state.value
            state.isPlaying && state.localUserTrackRefId == order[index].value && withContext(Dispatchers.Main) {
                controller.isPlaying && controller.currentMediaItemIndex == index &&
                    controller.currentMediaItem?.mediaId == state.queueEntryId &&
                    controller.currentPosition >= position + 150 && controller.repeatMode == Player.REPEAT_MODE_ALL
            }
        }
        val actual = withContext(Dispatchers.Main) { controller.currentPosition }
        assertTrue("Unexpected position from $position to $actual", actual <= position + 5_000)
        val queueId = requireNotNull(db.queueDao().activeSnapshotOnce()).queueSnapshotId
        val entries = db.queueDao().entries(queueId, 20)
        assertEquals(order.map { it.value }, entries.map { it.localUserTrackRefId })
        val expected = entries[index].queueEntryId
        assertEquals(expected, PlaybackRuntimeState.state.value.queueEntryId)
        // Media3 can publish Next before the service commits its Room checkpoint.
        // A different queue or a second track change must fail even during the wait.
        val snapshot = withTimeoutOrNull(5_000) {
            db.queueDao().activeSnapshot().first { current ->
                assertEquals(queueId, current?.queueSnapshotId)
                assertEquals(expected, PlaybackRuntimeState.state.value.queueEntryId)
                current?.currentEntryId == expected
            }
        } ?: throw AssertionError("$role did not persist entry $index in 5 s")
        assertEquals(expected, snapshot.currentEntryId)
        assertEquals(expected, withContext(Dispatchers.Main) { controller.currentMediaItem?.mediaId })
        assertEquals("calm", requireNotNull(PersonalWaveSession.restore(snapshot.sourceContextId, binding)).genre)
        assertEquals("ALL", snapshot.repeatMode)
        assertEquals(binding.serverProfileId.value, snapshot.serverProfileId)
    }

    private suspend fun awaitPaused() = await("pause") {
        val state = PlaybackRuntimeState.state.value
        !state.isPlaying && !state.playWhenReady && withContext(Dispatchers.Main) { !controller.playWhenReady }
    }

    private suspend fun awaitStage(stage: Int) = await("stage $stage", 60_000, 250) {
        fixture().getValue("stage").jsonPrimitive.int == stage
    }

    private suspend fun await(label: String, timeout: Long = 20_000, interval: Long = 30, ready: suspend () -> Boolean) {
        val success = withTimeoutOrNull(timeout) {
            while (!ready()) delay(interval)
            true
        }
        if (success == null) {
            val state = PlaybackRuntimeState.state.value
            throw AssertionError("$role waiting for $label, playing=${state.isPlaying}, reason=${state.unavailableReason}, " +
                "transfer=${PlaybackRuntimeState.online.value.error}")
        }
    }

    private fun advance(step: Int) = assertEquals(step, fixture(step).getValue("stage").jsonPrimitive.int)

    private fun fixture(step: Int? = null): JsonObject {
        val request = Request.Builder().header("Authorization", "Bearer qa-$role")
        if (step == null) request.url("$origin/fixture")
        else request.url("$origin/advance/$step").post(ByteArray(0).toRequestBody(null))
        return client.newCall(request.build()).execute().use {
            check(it.isSuccessful) { "Playback fixture returned ${it.code}" }
            Json.parseToJsonElement(it.body.string()).jsonObject
        }
    }
}
