package app.autplay.playback

import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.util.UnstableApi
import androidx.room3.useWriterConnection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.application.library.TrackMetadataRepository
import app.autplay.application.playback.ActiveQueueContextRepository
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.playback.presentation.PlaybackPresentationAdapter
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class PlaybackQueueArtworkTest {
    @Test fun liveCoverAndQueueTransitionsKeepPresentationAndNotificationCurrent() = exerciseQueue(8)

    @Test fun longQueueSurvivesSearchSuccessFailureAndForegroundChanges() = exerciseQueue(50, true)

    private fun exerciseQueue(count: Int, search: Boolean = false) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val lockAvd = search && InstrumentationRegistry.getArguments().getString("lockPlaybackAvd") == "true"
        if (lockAvd) {
            require(context.packageName == "app.autplay.qa.musicshare" && Build.HARDWARE in setOf("ranchu", "goldfish")) {
                "lockPlaybackAvd requires the dedicated QA package on a disposable emulator"
            }
        }
        val fixture = PlaybackServiceLifecycleTest.Fixture(count)
        val repository = TrackMetadataRepository(context)
        val profile = "legacy-unscoped"
        val covers = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var adapter: PlaybackPresentationAdapter? = null
        suspend fun project(index: Int, title: String, revision: Long) {
            repository.project(profile, fixture.tracks[index], buildJsonObject {
                put("state", "READY")
                put("revision", revision)
                put("artwork_sha256", covers[index])
                putJsonObject("fields") { put("title", title) }
            })
        }
        val requests = AtomicInteger()
        val arrived = List(2) { CountDownLatch(1) }
        val release = List(2) { CountDownLatch(1) }
        val owner = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
        try {
            if (search) fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl?.encodedPath != "/api/v1/music/internet/search") {
                        return MockResponse().setResponseCode(404)
                    }
                    val i = requests.getAndIncrement()
                    if (i < release.size) {
                        arrived[i].countDown()
                        if (!release[i].await(15, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                    }
                    if (i == 1) return MockResponse().setResponseCode(503)
                    return MockResponse().setBody(
                        """{"contract_version":"internet-music-v1","search_id":"${UUID.randomUUID()}","candidates":[]}"""
                    )
                }
            }, setOf("/api/v1/music/internet/search"))
            fixture.start(List(fixture.tracks.size) { "readable" }) {
                for (index in fixture.tracks.indices) {
                    covers += repository.storeArtwork(profile, artwork(fixture.tracks[index].hashCode(), index))
                    if (index > 0) project(index, "Queue track $index", 1)
                }
            }
            val presentation = fixture.main {
                owner.lifecycle.currentState = Lifecycle.State.STARTED
                PlaybackPresentationAdapter(context, owner.lifecycle,
                    ActiveQueueContextRepository.fromDatabase(fixture.database, scope)).also {
                    it.setSurfaceObserving("full", true)
                }
            }.also { adapter = it }
            val platform = fixture.platformController()
            fixture.await("first entry playing before artwork arrives") {
                presentation.state.value.let { it.localTrackRefId == fixture.tracks.first() && it.isPlaying }
            }
            project(0, "Queue track 0", 1)
            suspend fun searchStatus(): Int = try {
                AutPlayRuntime.serverFeatures(context, fixture.binding())
                    .searchInternetMusic("test music", UUID.randomUUID().toString())
                200
            } catch (failure: ServerFeatureHttpException) {
                failure.status
            }
            var pendingSearch: kotlinx.coroutines.Deferred<Int>? = null
            var largestCoverBytes = 0
            var largestCoverEdge = 0
            for (index in fixture.tracks.indices) {
                val title = "Queue track $index"
                if (search && (index == 12 || index == 31)) {
                    fixture.await("background transition to $title") {
                        platform.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == title
                    }
                    fixture.main { owner.lifecycle.currentState = Lifecycle.State.STARTED }
                }
                fixture.await("presentation for $title") {
                    val ui = presentation.state.value
                    ui.mediaId == fixture.entries[index].value && ui.localTrackRefId == fixture.tracks[index] &&
                        ui.title == title && ui.isPlaying
                }
                val position = presentation.state.value.positionMs
                fixture.await("timeline advances on $title") {
                    presentation.state.value.let { it.title == title && it.positionMs > position }
                }
                fixture.await("notification title for $title") {
                    platform.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == title
                }
                fixture.await("notification artwork for $title") {
                    hasSessionCover(platform.metadata, index)
                }
                val artwork = fixture.main { requireNotNull(fixture.controller?.currentMediaItem?.mediaMetadata?.artworkData) }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(artwork, 0, artwork.size, bounds)
                largestCoverBytes = maxOf(largestCoverBytes, artwork.size)
                largestCoverEdge = maxOf(largestCoverEdge, bounds.outWidth, bounds.outHeight)
                if (index == 1) project(0, "Late metadata for previous entry", 2)
                if (search && (index == 4 || index == 25)) {
                    val request = if (index == 4) 0 else 1
                    pendingSearch = async(Dispatchers.IO) { searchStatus() }
                    assertTrue("search must start before transition", arrived[request].await(5, TimeUnit.SECONDS))
                }
                if (search && (index == 5 || index == 26)) {
                    val request = if (index == 5) 0 else 1
                    release[request].countDown()
                    assertEquals(if (request == 0) 200 else 503, requireNotNull(pendingSearch).await())
                    project(index - 1, "Late metadata during search $index", 2)
                }
                if (index < fixture.tracks.lastIndex) {
                    val background = search && (index == 11 || index == 30)
                    if (background) fixture.main {
                        owner.lifecycle.currentState = Lifecycle.State.CREATED
                    }
                    if (background && lockAvd) lockedTransition(fixture, platform, index)
                    else if (index % 2 == 0) fixture.owner.dispatch(PlaybackCommand.Next)
                    else fixture.main {
                        val controller = requireNotNull(fixture.controller)
                        controller.seekTo(controller.duration - 350)
                    }
                }
            }
            assertTrue("largest session cover: $largestCoverBytes bytes", largestCoverBytes <= 32 * 1024)
            assertTrue("largest session cover edge: $largestCoverEdge pixels", largestCoverEdge in 1..192)
            if (search) assertEquals(200, searchStatus())
        } finally {
            release.forEach { it.countDown() }
            fixture.main { adapter?.close() }
            scope.cancel()
            fixture.close()
            val dao = fixture.database.trackMetadataDao()
            for (sha in covers) {
                dao.artwork(profile, sha)?.filePath?.let { File(it).delete() }
            }
            fixture.database.useWriterConnection { connection ->
                for (sha in covers) connection.usePrepared(
                    "DELETE FROM metadata_artwork_cache WHERE server_profile_id=? AND sha256=?"
                ) { it.bindText(1, profile); it.bindText(2, sha); it.step() }
            }
        }
    }

    private fun hasSessionCover(metadata: MediaMetadata?, index: Int): Boolean {
        val art = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            ?: return false
        return marker(art.getPixel(art.width / 2, art.height / 2)) == palette[index % palette.size]
    }

    private suspend fun lockedTransition(
        fixture: PlaybackServiceLifecycleTest.Fixture, platform: MediaController, index: Int,
    ) {
        val next = index + 1
        val manual = index % 2 == 0
        val label = "transition $next ($index -> $next, ${if (manual) "manual" else "automatic"})"
        val expected = fixture.entries[next].value
        val title = "Queue track $next"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val power = instrumentation.targetContext.getSystemService(PowerManager::class.java)
        val keyguard = instrumentation.targetContext.getSystemService(KeyguardManager::class.java)
        fun locked() = !power.isInteractive && keyguard.isKeyguardLocked
        fun shell(command: String) {
            val result = instrumentation.uiAutomation.executeShellCommand(command)
            ParcelFileDescriptor.AutoCloseInputStream(result).use { it.readBytes() }
        }
        check(!keyguard.isDeviceSecure && power.isInteractive && !keyguard.isKeyguardLocked) {
            "$label requires an awake, unlocked emulator without a credential"
        }
        try {
            shell("input keyevent KEYCODE_SLEEP")
            fixture.await("$label screen asleep with keyguard", 20_000) { locked() }
            val duration = fixture.main {
                val current = requireNotNull(fixture.controller)
                assertEquals("$label departing entry", fixture.entries[index].value, current.currentMediaItem?.mediaId)
                current.duration
            }
            if (manual) platform.transportControls.skipToNext() else {
                assertTrue("$label missing duration", duration > 350)
                platform.transportControls.seekTo(duration - 350)
            }
            fixture.await("$label service, controller and locked system session") {
                val service = PlaybackRuntimeState.state.value
                val metadata = platform.metadata
                service.queueEntryId == expected && service.localUserTrackRefId == fixture.tracks[next] &&
                    service.title == title && service.isPlaying && platform.playbackState?.state == PlaybackState.STATE_PLAYING &&
                    metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == title && hasSessionCover(metadata, next) &&
                    fixture.main { fixture.controller!!.let {
                        it.isPlaying && it.currentMediaItem?.mediaId == expected && it.mediaMetadata.title?.toString() == title
                    } }
            }
            val position = fixture.main { fixture.controller!!.currentPosition }
            fixture.await("$label advances under keyguard") { fixture.main {
                fixture.controller!!.let {
                    it.currentMediaItem?.mediaId == expected && it.isPlaying && it.currentPosition >= position + 250
                }
            } }
            assertTrue("$label keyguard released too early", locked())
            Log.i("AutPlayQueueLock", "$label locked, title and cover current, position advanced at least 250 ms")
        } catch (failure: AssertionError) {
            val service = PlaybackRuntimeState.state.value
            val buffered = fixture.main { fixture.controller?.let { it.bufferedPosition - it.currentPosition } }
            throw AssertionError("$label locked=${locked()} bufferedMs=$buffered " +
                "serviceEntryMatches=${service.queueEntryId == expected} serviceTitleMatches=${service.title == title} " +
                "sessionState=${platform.playbackState?.state} ${failure.message}", failure)
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
        }
        fixture.await("$label unlock", 15_000) { power.isInteractive && !keyguard.isKeyguardLocked }
    }

    // The full image carries the same marker even when Android scales the notification icon.
    private val palette = listOf(Color.BLACK, Color.BLUE, Color.GREEN, Color.CYAN,
        Color.RED, Color.MAGENTA, Color.YELLOW, Color.WHITE)

    private fun marker(pixel: Int): Int {
        fun channel(value: Int) = if (value < 128) 0 else 255
        return Color.rgb(channel(Color.red(pixel)), channel(Color.green(pixel)), channel(Color.blue(pixel)))
    }

    private fun artwork(seed: Int, index: Int): ByteArray {
        val random = Random(seed)
        val size = 500
        val color = palette[index % palette.size]
        fun noisy(channel: Int) = (if (channel == 0) 0 else 184) + random.nextInt(72)
        val pixels = IntArray(size * size) {
            Color.rgb(noisy(Color.red(color)), noisy(Color.green(color)), noisy(Color.blue(color)))
        }
        val bitmap = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use { output ->
            try {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 98, output))
                output.toByteArray()
            } finally { bitmap.recycle() }
        }
    }
}
