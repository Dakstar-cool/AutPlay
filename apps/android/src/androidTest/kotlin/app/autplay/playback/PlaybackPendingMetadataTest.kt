package app.autplay.playback

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.util.UnstableApi
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import androidx.work.await
import app.autplay.AutPlayRuntime
import app.autplay.application.library.TrackMetadataRepository
import app.autplay.application.playback.ActiveQueueContextRepository
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.playback.presentation.PlaybackPresentationAdapter
import app.autplay.work.DeferredWorkKind
import app.autplay.work.DeferredWorkRequest
import app.autplay.work.DeferredWorkSubject
import app.autplay.work.uniqueName
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class PlaybackPendingMetadataTest {
    @Test fun delayedMetadataSuccessAndFailureAcrossAutomaticAndManualTransitions(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = PlaybackServiceLifecycleTest.Fixture(6)
        val probe = PendingPlaybackProbe(fixture)
        val profile = fixture.binding().serverProfileId.value
        val repository = TrackMetadataRepository(context)
        val responses = listOf(200, 503, 200, 503, 200)
        val paths = responses.indices.map { "/api/v1/music/user-tracks/" + probe.refs[it] + "/metadata" }
        val cover = listOf(6, 6, 7, 7, 8)
        val bytes = cover.map(::testJpeg)
        val hashes = bytes.map { data ->
            MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        }
        val images = paths.mapIndexed { i, path -> path.removeSuffix("metadata") + "artwork/" + hashes[i] }
        val arrived = List(4) { CountDownLatch(1) }
        val release = List(4) { CountDownLatch(1) }
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath ?: return MockResponse().setResponseCode(400)
                    if (request.method != "GET") return MockResponse().setResponseCode(405)
                    val image = images.indexOf(path)
                    if (image >= 0) return MockResponse().setHeader("Content-Type", "image/jpeg")
                        .setBody(Buffer().write(bytes[image]))
                    val index = paths.indexOf(path)
                    if (index < 0) return MockResponse().setResponseCode(404)
                    if (index in release.indices) {
                        arrived[index].countDown()
                        if (!release[index].await(15, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                    }
                    if (responses[index] == 503) return MockResponse().setResponseCode(503)
                    return MockResponse().setHeader("Content-Type", "application/json")
                        .setBody(description("Updated track $index", 2, hashes[index]).toString())
                }
            }, (paths + images).toSet())
            fixture.start(List(fixture.tracks.size) { "readable" }) { probe.seed() }
            probe.attach()
            val api = AutPlayRuntime.serverFeatures(context, fixture.binding())
            // A library refresh outlives the playing item, unlike the service's cancellable Vault preload.
            suspend fun refresh(index: Int): Int {
                val track = fixture.tracks[index]
                val document = try {
                    api.trackMetadata(probe.refs[index])
                } catch (failure: ServerFeatureHttpException) {
                    return failure.status
                }
                repository.project(profile, track, document)
                repository.loadForPlayback(profile, track, api::trackMetadata, api::metadataArtwork)
                return 200
            }
            probe.verify(0)
            for (index in release.indices) {
                val automatic = index == 0 || index == 3
                val request = async(Dispatchers.IO) { refresh(index) }
                try {
                    assertTrue("No metadata request for track $index", arrived[index].await(6, TimeUnit.SECONDS))
                    probe.verify(index)
                    probe.advance(automatic)
                    probe.verify(index + 1)
                    assertTrue("Request finished before the transition from $index", request.isActive)
                } finally {
                    release[index].countDown()
                }
                val status = withTimeout(10_000) { request.await() }
                assertEquals("Metadata response for track $index", responses[index], status)
                val updated = status == 200
                val row = fixture.database.trackMetadataDao().get(profile, fixture.tracks[index])
                assertEquals(if (updated) 2L else 1L, requireNotNull(row).revision)
                probe.verifyCover(index, if (updated) cover[index] else index)
                probe.verify(index + 1)
                android.util.Log.i("AutPlayMetadata", "from=$index automatic=$automatic http=$status next verified")
            }
            // Refresh the live entry after the error, then leave the updated item in the same session.
            assertEquals(200, withTimeout(10_000) { refresh(4) })
            probe.verify(4, "Updated track 4", cover[4])
            probe.advance(automatic = false)
            probe.verify(5)
        } finally {
            release.forEach { it.countDown() }
            probe.close()
        }
    }
}

private fun description(title: String, revision: Long, sha: String) = buildJsonObject {
    put("state", "READY")
    put("revision", revision)
    put("artwork_sha256", sha)
    putJsonObject("fields") { put("title", title) }
}

// The solid centre survives both session thumbnail compression and Android's notification scaling.
private val markers = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.CYAN, Color.YELLOW,
    Color.MAGENTA, Color.WHITE, Color.GRAY, Color.rgb(255, 128, 0))

private fun testJpeg(index: Int): ByteArray {
    val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
    try {
        bitmap.eraseColor(markers[index])
        return ByteArrayOutputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, output))
            output.toByteArray()
        }
    } finally {
        bitmap.recycle()
    }
}

private fun Bitmap?.matchesCover(index: Int): Boolean {
    if (this == null) return false
    val actual = getPixel(width / 2, height / 2)
    val expected = markers[index]
    return abs(Color.red(actual) - Color.red(expected)) < 24 &&
        abs(Color.green(actual) - Color.green(expected)) < 24 &&
        abs(Color.blue(actual) - Color.blue(expected)) < 24
}

/** Common observation points for independent network tests of the same playing queue. */
@UnstableApi
internal class PendingPlaybackProbe(private val fixture: PlaybackServiceLifecycleTest.Fixture) {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = fixture.database
    private val owner = fixture.binding()
    private val profile = owner.serverProfileId.value
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val screen = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
    private var presentation: PlaybackPresentationAdapter? = null
    private lateinit var platform: MediaController
    private lateinit var snapshotId: String
    val refs: List<String> = fixture.tracks.map { UUID.randomUUID().toString() }

    suspend fun seed() {
        val repository = TrackMetadataRepository(context)
        val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
        // Fixture.start creates an unscoped queue. Bind both the queue and its tracks to this test profile.
        database.withWriteTransaction {
            val queue = database.queueDao()
            val snapshot = requireNotNull(queue.activeSnapshotOnce())
            check(snapshot.currentEntryId == fixture.entries.first().value)
            snapshotId = snapshot.queueSnapshotId
            queue.upsertSnapshot(snapshot.copy(serverProfileId = profile))
            fixture.tracks.forEachIndexed { index, id ->
                val ref = requireNotNull(database.libraryDao().trackRef(id))
                database.libraryDao().upsertTrackRef(ref.copy(serverUserTrackRefId = refs[index], serverProfileId = profile))
                val audio = database.localAudioDao().statesForPlayback(id, 1).single()
                val sample = if (index % 2 == 0) "tone" else "pulsed-tone"
                database.localAudioDao().upsertState(audio.copy(contentUri = "content://$testPackage.readable/audio/$id/$sample"))
            }
        }
        fixture.tracks.forEachIndexed { index, id ->
            val hash = repository.storeArtwork(profile, testJpeg(index))
            repository.project(profile, id, description("Queue track $index", 1, hash))
        }
    }

    suspend fun attach() {
        fixture.main {
            screen.lifecycle.currentState = Lifecycle.State.STARTED
            presentation = PlaybackPresentationAdapter(context, screen.lifecycle,
                ActiveQueueContextRepository.fromDatabase(database, scope)).also {
                it.setSurfaceObserving("full", true)
            }
        }
        platform = fixture.platformController()
    }

    suspend fun advance(automatic: Boolean) {
        if (automatic) fixture.main {
            val controller = requireNotNull(fixture.controller)
            check(controller.duration > 500)
            controller.seekTo(controller.duration - 500)
        } else fixture.owner.dispatch(PlaybackCommand.Next)
    }

    suspend fun verifyCover(index: Int, cover: Int) {
        val photo = database.trackMetadataDao().coverSource(profile, fixture.tracks[index]).first()
        val path = requireNotNull(photo?.path) { "No UI artwork source for entry $index" }
        val bitmap = BitmapFactory.decodeFile(path)
        try {
            assertTrue("Wrong UI artwork for entry $index", bitmap.matchesCover(cover))
        } finally {
            bitmap?.recycle()
        }
    }

    private data class Positions(val ui: Long, val media3: Long, val system: Long)

    private suspend fun positions(index: Int, title: String, cover: Int): Positions? {
        val expected = fixture.entries[index].value
        val track = fixture.tracks[index]
        val ui = requireNotNull(presentation).state.value
        val service = PlaybackRuntimeState.state.value
        if (!ui.isPlaying || ui.mediaId != expected || ui.localTrackRefId != track || ui.title != title ||
            !service.isPlaying || service.queueSnapshotId != snapshotId || service.queueEntryId != expected ||
            service.localUserTrackRefId != track || service.title != title) return null
        val metadata = platform.metadata ?: return null
        val state = platform.playbackState ?: return null
        if (state.state != PlaybackState.STATE_PLAYING || state.position < 0 ||
            metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) != expected ||
            metadata.getString(MediaMetadata.METADATA_KEY_TITLE) != title) return null
        val icon = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (!icon.matchesCover(cover)) return null
        // Android can report an anchor instead of publishing a new position every frame.
        val elapsed = if (state.lastPositionUpdateTime == 0L) 0L
            else (SystemClock.elapsedRealtime() - state.lastPositionUpdateTime).coerceAtLeast(0)
        val system = state.position + (elapsed * state.playbackSpeed).toLong()
        val (position, bytes) = fixture.main {
            val current = requireNotNull(fixture.controller)
            val item = current.currentMediaItem ?: return@main null
            if (!current.isPlaying || item.mediaId != expected || current.mediaMetadata.title?.toString() != title) {
                return@main null
            }
            current.currentPosition to (item.mediaMetadata.artworkData ?: return@main null)
        } ?: return null
        if (abs(position - ui.positionMs) > 1_000 || abs(position - system) > 1_000) return null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        try {
            if (!bitmap.matchesCover(cover)) return null
        } finally {
            bitmap?.recycle()
        }
        return Positions(ui.positionMs, position, system)
    }

    suspend fun verify(index: Int, title: String = "Queue track $index", cover: Int = index) {
        var baseline: Positions? = null
        fixture.await("current ID, title, cover and advancing positions for $title") {
            val now = positions(index, title, cover) ?: return@await false
            val start = baseline
            if (start == null) {
                baseline = now
                false
            } else now.ui >= start.ui + 250 && now.media3 >= start.media3 + 250 && now.system >= start.system + 250
        }
        verifyCover(index, cover)
    }

    suspend fun close() {
        fixture.main { presentation?.close() }
        scope.cancel()
        try {
            fixture.close()
        } finally {
            // Clean up only the journal, work and images belonging to the generated fixture profile.
            val sync = DeferredWorkRequest(DeferredWorkKind.SYNC, DeferredWorkSubject.Device(owner.deviceId), owner.serverProfileId)
            WorkManager.getInstance(context).cancelUniqueWork(sync.uniqueName()).await()
            database.useWriterConnection { connection ->
                val paths = mutableListOf<String>()
                connection.usePrepared("SELECT file_path FROM metadata_artwork_cache WHERE server_profile_id=?") {
                    it.bindText(1, profile)
                    while (it.step()) paths += it.getText(0)
                }
                val root = File(context.filesDir, "metadata-art").canonicalFile.toPath()
                for (path in paths) {
                    val file = File(path).canonicalFile
                    check(file.toPath().startsWith(root) && (!file.exists() || file.delete()))
                }
                for (table in listOf("metadata_artwork_cache", "offline_journal_event", "sync_runtime_status",
                    "sync_bootstrap_state", "sync_cursor")) {
                    connection.usePrepared("DELETE FROM $table WHERE server_profile_id=?") {
                        it.bindText(1, profile)
                        it.step()
                    }
                }
                connection.usePrepared("DELETE FROM journal_lineage WHERE device_id=? AND user_id=?") {
                    it.bindText(1, owner.deviceId.value)
                    it.bindText(2, owner.userId.value)
                    it.step()
                }
            }
        }
    }
}
