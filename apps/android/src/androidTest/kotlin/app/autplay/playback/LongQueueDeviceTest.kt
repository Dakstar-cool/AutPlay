package app.autplay.playback

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.core.content.FileProvider
import androidx.core.os.BundleCompat
import androidx.lifecycle.Lifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.room3.withWriteTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.MainActivity
import app.autplay.application.library.TrackMetadataRepository
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.ui.AppLanguage
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real activity, service, controller and notification. Only synthetic identifiers enter the report. */
@UnstableApi
@SdkSuppress(minSdkVersion = 29)
@RunWith(AndroidJUnit4::class)
class LongQueueDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val lockRequested get() = args.getString("manualLock") == "true"
    private val galaxyShade get() = args.getString("verifyGalaxyShade") == "true"
    private val keyguard get() = context.getSystemService(KeyguardManager::class.java)
    private val power get() = context.getSystemService(PowerManager::class.java)
    private val fixture by lazy { PlaybackServiceLifecycleTest.Fixture(COUNT) }
    private val profile get() = fixture.binding().serverProfileId.value
    private val db get() = fixture.database
    private val controller get() = requireNotNull(fixture.controller)
    private val dir get() = File(context.cacheDir, "autoplay-update")
    private val started = SystemClock.elapsedRealtime()
    private fun now(): Long = SystemClock.elapsedRealtime() - started
    private val rows = JSONArray()
    private val events = JSONArray()
    private val report = JSONObject().put("rows", rows).put("events", events)
    private lateinit var platform: MediaController
    private lateinit var stream: LongQueueStream
    private var service: Player? = null // Only accessed on the player looper.
    private val covers = mutableListOf<String>()
    private fun title(i: Int) = "Probe " + (i + 1).toString().padStart(2, '0')
    private fun artist(i: Int) = "QA " + (i + 1).toString().padStart(2, '0')
    private fun clip(i: Int) = File(dir, "note-" + i + ".wav")
    private fun hz(i: Int) = if (i % 2 == 0) 180 + i else 315 + (i / 2) * 17
    private fun seconds(i: Int) = when {
        i == STREAM -> 40
        lockRequested && i in LOCK..LOCK + 1 -> 145
        else -> 24
    }
    private fun color(i: Int): Int = Color.rgb(45 + i % 4 * 60, 45 + (i / 4) % 4 * 60, 45 + (i / 16) * 60)

    private val observer = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) { service = player }

        private fun record(kind: String, reason: Int): JSONObject {
            val p = service
            val row = JSONObject().put("ms", now()).put("kind", kind).put("reason", reason)
                .put("index", p?.currentMediaItemIndex).put("position", p?.currentPosition)
                .put("buffered", p?.bufferedPosition).put("state", p?.playbackState)
            if (events.length() < 1500) events.put(row)
            return row
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            record("position", reason).put("old", oldPosition.mediaItemIndex).put("new", newPosition.mediaItemIndex)
                .put("oldMs", oldPosition.positionMs).put("newMs", newPosition.positionMs)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            record("transition", reason).put("target", fixture.entries.indexOfFirst { it.value == mediaItem?.mediaId })
        }

        override fun onPlaybackStateChanged(playbackState: Int) { record("state", playbackState) }
        override fun onPlayerError(error: PlaybackException) { record("error", error.errorCode) }
    }

    private suspend fun publish(phase: String, i: Int) {
        val content = fixture.main {
            report.put("phase", phase).put("index", i).put("timeMs", now())
                .put("stream", stream.report()).toString()
        }
        val tmp = File(context.cacheDir, "long-queue.tmp")
        tmp.writeText(content)
        check(tmp.renameTo(File(context.cacheDir, "long-queue.json")))
    }

    private suspend fun project(i: Int, label: String, revision: Long) {
        TrackMetadataRepository(context).project(profile, fixture.tracks[i], buildJsonObject {
            put("state", "READY")
            put("revision", revision)
            put("artwork_sha256", covers[i])
            putJsonObject("fields") { put("title", label) }
        })
    }

    private suspend fun seed() {
        db.withWriteTransaction {
            val queue = db.queueDao()
            val active = requireNotNull(queue.activeSnapshotOnce())
            queue.upsertSnapshot(active.copy(serverProfileId = profile))
            for ((i, track) in fixture.tracks.withIndex()) {
                val ref = requireNotNull(db.libraryDao().trackRef(track))
                db.libraryDao().upsertTrackRef(ref.copy(serverProfileId = profile,
                    rawTitle = title(i), rawArtist = artist(i), rawDurationMs = seconds(i) * 1000L))
                if (i != STREAM) {
                    val audio = db.localAudioDao()
                    val state = audio.statesForPlayback(track, 1).single()
                    val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", clip(i))
                    audio.upsertState(state.copy(contentUri = uri.toString(), durationMs = seconds(i) * 1000L,
                        byteSize = clip(i).length()))
                }
            }
        }
        val metadata = TrackMetadataRepository(context)
        for (i in fixture.tracks.indices) {
            val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            val bytes = try {
                bitmap.eraseColor(color(i))
                ByteArrayOutputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it))
                    it.toByteArray()
                }
            } finally { bitmap.recycle() }
            covers += metadata.storeArtwork(profile, bytes)
            project(i, title(i), 1)
        }
    }

    private fun coverMatches(metadata: MediaMetadata?, i: Int): Boolean {
        val bitmap = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON) ?: return false
        val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
        val expected = color(i)
        return abs(Color.red(pixel) - Color.red(expected)) < 24 &&
            abs(Color.green(pixel) - Color.green(expected)) < 24 && abs(Color.blue(pixel) - Color.blue(expected)) < 24
    }

    private suspend fun sample(i: Int): JSONObject = fixture.main {
        val p = service
        val runtime = PlaybackRuntimeState.state.value
        val id = fixture.entries[i].value
        val state = platform.playbackState
        val meta = platform.metadata
        val system = state?.takeIf { it.position >= 0L }?.let {
            val age = if (it.lastPositionUpdateTime > 0 && it.state == PlaybackState.STATE_PLAYING)
                (SystemClock.elapsedRealtime() - it.lastPositionUpdateTime).coerceAtLeast(0) else 0L
            it.position + (it.playbackSpeed * age).toLong()
        } ?: -1L
        val local = p?.currentPosition ?: -1L
        val remote = controller.currentPosition
        val matches = p?.currentMediaItem?.mediaId == id && controller.currentMediaItem?.mediaId == id &&
            runtime.queueEntryId == id && runtime.localUserTrackRefId == fixture.tracks[i] &&
            meta?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) == id
        val titles = p?.mediaMetadata?.title?.toString() == title(i) &&
            controller.mediaMetadata.title?.toString() == title(i) && runtime.title == title(i) &&
            meta?.getString(MediaMetadata.METADATA_KEY_TITLE) == title(i)
        val active = p?.isPlaying == true && controller.isPlaying && runtime.isPlaying &&
            state?.state == PlaybackState.STATE_PLAYING
        val cover = coverMatches(meta, i)
        val synced = matches && titles && active && cover && system >= 0 &&
            abs(local - remote) <= 1_000 && abs(local - system) <= 1_000
        JSONObject().put("ms", now()).put("service", local).put("controller", remote).put("system", system)
            .put("id", matches).put("titles", titles).put("cover", cover).put("playing", active)
            .put("state", p?.playbackState).put("index", p?.currentMediaItemIndex)
            .put("buffered", p?.bufferedPosition).put("matched", synced)
    }

    // Inspect only this QA app's posted notification. System UI may render the session directly.
    private suspend fun verifyNotification(i: Int, row: JSONObject, field: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val start = now()
        fixture.await("posted notification at index $i", 4_000) {
            val card = manager.activeNotifications.singleOrNull { posted ->
                posted.packageName == context.packageName &&
                    BundleCompat.getParcelable(posted.notification.extras, Notification.EXTRA_MEDIA_SESSION,
                        MediaSession.Token::class.java) == platform.sessionToken
            }?.notification
            val titleMatches = card?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title(i)
            val artistMatches = card?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == artist(i)
            val observation = JSONObject().put("ms", now()).put("waitMs", now() - start)
                .put("present", card != null).put("title", titleMatches).put("artist", artistMatches)
            row.put(field + "Notification", observation)
            if (titleMatches && artistMatches) true else {
                if (!row.has("firstNotificationMismatch")) {
                    row.put("firstNotificationMismatch", observation).put("notificationDuring", field)
                }
                delay(100)
                false
            }
        }
    }

    private suspend fun progress(i: Int, row: JSONObject, field: String) {
        var baseline: JSONObject? = null
        fixture.await("three playback positions at index $i", 9_000) {
            val next = sample(i)
            row.put(field, next)
            if (!next.getBoolean("matched")) {
                if (!row.has("firstMismatch")) {
                    row.put("firstMismatch", next).put("during", field)
                }
                baseline = null
                return@await false
            }
            val start = baseline
            if (start == null) {
                baseline = next
                row.put(field + "Start", next)
                if (row.has("firstMismatch") && !row.has("firstRecoveryMs")) {
                    row.put("firstRecoveryMs", next.getLong("ms") - row.getJSONObject("firstMismatch").getLong("ms"))
                }
                false
            } else listOf("service", "controller", "system").all {
                next.getLong(it) >= start.getLong(it) + 250
            }
        }
        verifyNotification(i, row, field)
    }

    private suspend fun verifyPcm(i: Int, row: JSONObject) {
        val frame = withTimeout(4_000) {
            HomePlaybackRhythm.liveFrames.first {
                it.level > .005f && (if (hz(i) < 250) it.bass > 3 * it.mid else it.mid > 3 * it.bass)
            }
        }
        check(fixture.main { controller.currentMediaItem?.mediaId == fixture.entries[i].value })
        row.put("sourceHz", hz(i)).put("level", frame.level.toDouble()).put("bass", frame.bass.toDouble())
            .put("mid", frame.mid.toDouble())
    }

    private suspend fun advance(i: Int) {
        fixture.main {
            check(controller.currentMediaItemIndex == i && controller.isPlaying)
            if (i % 2 == 0) controller.seekToNextMediaItem()
            else {
                check(controller.duration > 500)
                controller.seekTo(controller.duration - 450)
            }
        }
    }

    private suspend fun transition(i: Int, row: JSONObject) {
        val expected = if (i % 2 == 0) Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
            else Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
        val event = fixture.main {
            (events.length() - 1 downTo 0).map { events.getJSONObject(it) }
                .firstOrNull { it.optString("kind") == "transition" && it.optInt("target", -1) == i }
        }
        checkNotNull(event) { "Missing service transition to $i" }
        row.put("reason", event.getInt("reason"))
        check(i == 0 || event.getInt("reason") == expected) { "Unexpected transition to $i, reason $event" }
    }

    private suspend fun verifyPaused(i: Int, row: JSONObject) {
        val online = args.getString("verifyOnlineResume") == "true"
        if (online) {
            // Pause just after a successful heartbeat, away from the next lease release.
            val start = stream.report().getInt("qaCheckpoints")
            fixture.await("online checkpoint before pause", 5_000) {
                stream.report().getInt("qaCheckpoints") > start
            }
            row.put("leaseBeforePause", stream.report())
        }
        fixture.main { controller.pause() }
        fixture.await("pause reaches service and session") {
            fixture.main { service?.isPlaying == false && !controller.playWhenReady &&
                platform.playbackState?.state == PlaybackState.STATE_PAUSED }
        }
        val first = sample(i)
        delay(1_300)
        val second = sample(i)
        row.put("pauseStart", first).put("pauseEnd", second)
        check(listOf(first, second).all { it.getBoolean("id") && !it.getBoolean("playing") &&
            it.getLong("system") >= 0 && abs(it.getLong("service") - it.getLong("system")) <= 1000 &&
            abs(it.getLong("service") - it.getLong("controller")) <= 1000 } &&
            listOf("service", "controller", "system").all { abs(second.getLong(it) - first.getLong(it)) <= 150 })
        fixture.main { controller.play() }
        progress(i, row, "resumed")
        if (online) {
            val after = stream.report()
            row.put("leaseAfterResume", after)
            val before = row.getJSONObject("leaseBeforePause")
            check(after.getInt("qaGrants") == before.getInt("qaGrants") && before.getInt("qaGrants") > 0)
            check(after.getInt("qaReleases") == before.getInt("qaReleases"))
        }
    }

    private suspend fun verifyDelayedGrant(i: Int, row: JSONObject) {
        val before = stream.report()
        fixture.main { controller.pause() }
        fixture.await("release on a longer pause", 6_000) {
            stream.report().getInt("qaReleases") > before.getInt("qaReleases") &&
                platform.playbackState?.state == PlaybackState.STATE_PAUSED
        }
        val paused = sample(i)
        fixture.main {
            controller.pause()
            controller.playWhenReady = false
        }
        delay(400)
        val repeated = stream.report()
        check(repeated.getInt("qaGrants") == before.getInt("qaGrants"))
        check(fixture.main { service?.playWhenReady == false && !controller.playWhenReady })
        stream.holdNextGrant()
        try {
            fixture.main { controller.play() }
            fixture.await("blocked acquire", 3_000) { stream.holdEntered.count == 0L }
            fixture.main { controller.pause() }
            delay(350)
        } finally {
            stream.allowGrant()
        }
        fixture.await("delayed reply sent", 3_000) {
            stream.report().getInt("qaGrants") > before.getInt("qaGrants")
        }
        delay(600)
        val cancelled = sample(i)
        check(fixture.main { service?.playWhenReady == false && !controller.playWhenReady })
        check(platform.playbackState?.state == PlaybackState.STATE_PAUSED)
        check(abs(cancelled.getLong("service") - paused.getLong("service")) <= 150)
        check(stream.report().getInt("qaGrants") == before.getInt("qaGrants") + 1)
        row.put("repeatedPause", repeated).put("cancelledGrant", cancelled)
        fixture.main { controller.playWhenReady = true }
        progress(i, row, "reacquired")
        check(stream.report().getInt("qaGrants") == before.getInt("qaGrants") + 2)
        row.put("afterReacquire", stream.report())
    }

    private suspend fun background(scenario: ActivityScenario<MainActivity>, i: Int, row: JSONObject) {
        row.put("targetIndex", i + 1)
        scenario.moveToState(Lifecycle.State.CREATED)
        check(scenario.state == Lifecycle.State.CREATED)
        advance(i)
        progress(i + 1, row, "background")
        check(scenario.state == Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        check(scenario.state == Lifecycle.State.RESUMED)
    }

    // Only query synthetic labels in SystemUI. Never dump a real notification panel.
    private suspend fun shadeTransition(scenario: ActivityScenario<MainActivity>, i: Int, row: JSONObject) {
        check(!lockRequested && !keyguard.isKeyguardLocked && power.isInteractive)
        if (galaxyShade) {
            check(
                (android.os.Build.MODEL == "SM-A556E" && android.os.Build.VERSION.SDK_INT == 37) ||
                    (android.os.Build.MODEL == "SM-M526B" && android.os.Build.VERSION.SDK_INT == 33)
            )
        } else {
            check(android.os.Build.VERSION.SDK_INT == 30 && android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun panel(command: String) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(
                automation.executeShellCommand("cmd statusbar $command")
            ).use { it.readBytes() }
        }
        var quickPanel = galaxyShade && android.os.Build.VERSION.SDK_INT >= 35
        val windowFlag = android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        val originalFlags = automation.serviceInfo.flags
        fun openPanel() {
            check(power.isInteractive && !keyguard.isKeyguardLocked)
            panel(if (quickPanel) "expand-settings" else "expand-notifications")
        }
        suspend fun checkCard(index: Int, key: String) {
            val start = now()
            val probes = JSONObject()
            row.put(key + "Probes", probes)
            var switched = false
            fixture.await("visible SystemUI card at index $index", 8_000) {
                check(power.isInteractive && !keyguard.isKeyguardLocked)
                if (galaxyShade && index == i && !switched && now() - start > 3_500) {
                    switched = true
                    panel("collapse")
                    delay(450)
                    quickPanel = !quickPanel
                    openPanel()
                }
                // A cached notification root can outlive a transition to Quick Settings.
                if (galaxyShade && android.os.Build.VERSION.SDK_INT >= 34) automation.clearCache()
                val roots = buildList {
                    automation.rootInActiveWindow?.let { add(it) }
                    if (galaxyShade) automation.windows.mapNotNullTo(this) { it.root }
                }.filter { it.packageName == "com.android.systemui" }.distinctBy { it.windowId }
                val probe = JSONObject().put("systemUiRoots", roots.size)
                probes.put(if (quickPanel) "quick" else "notifications", probe)
                fun shown(label: String): Boolean {
                    // Some panels expose one combined description for the artist and title.
                    val match = Regex("""(?<![\p{L}\p{N}])${Regex.escape(label)}(?![\p{L}\p{N}])""")
                    return roots.any { root ->
                        val candidates = root.findAccessibilityNodeInfosByText(label)
                        if (candidates.isNotEmpty()) probe.put(label, true)
                        candidates.any { node ->
                            node.isVisibleToUser && node.packageName == "com.android.systemui" &&
                                (match.containsMatchIn(node.text ?: "") ||
                                    match.containsMatchIn(node.contentDescription ?: "")) &&
                                !android.graphics.Rect().also(node::getBoundsInScreen).isEmpty
                        }
                    }
                }
                val correctTitle = shown(title(index))
                val correctArtist = shown(artist(index))
                val previous = index != i && (shown(title(i)) || shown(artist(i)))
                row.put(key, JSONObject().put("target", index).put("ms", now()).put("waitMs", now() - start)
                    .put("quickPanel", quickPanel).put("systemUiVisible", roots.isNotEmpty())
                    .put("title", correctTitle).put("artist", correctArtist).put("stale", previous))
                if (correctTitle && correctArtist && !previous) true else {
                    delay(100)
                    false
                }
            }
            check(sample(index).getBoolean("matched"))
        }
        try {
            if (galaxyShade) automation.serviceInfo = automation.serviceInfo.apply {
                flags = originalFlags or windowFlag or
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
            openPanel()
            checkCard(i, "shadeBefore")
            advance(i)
            progress(i + 1, row, "shade")
            val nextAudio = JSONObject()
            verifyPcm(i + 1, nextAudio)
            row.put("shadeAudio", nextAudio)
            checkCard(i + 1, "shadeAfter")
        } finally {
            try {
                panel("collapse")
            } finally {
                if (galaxyShade) automation.serviceInfo = automation.serviceInfo.apply { flags = originalFlags }
            }
        }
        // The last accessibility root can remain SystemUI even after the Activity regains focus.
        fixture.await("player regains focus", 8_000) {
            var focused = false
            if (scenario.state == Lifecycle.State.RESUMED) {
                scenario.onActivity { focused = it.hasWindowFocus() && it.packageName == context.packageName }
            }
            focused
        }
        row.put("shadeReturnedAt", now())
    }

    private suspend fun locked(scenario: ActivityScenario<MainActivity>, i: Int, row: JSONObject) {
        row.put("targetIndex", i + 1)
        publish("lock", i)
        fixture.await("owner locks the QA phone", 90_000) {
            !power.isInteractive && keyguard.isKeyguardLocked && scenario.state != Lifecycle.State.RESUMED
        }
        row.put("lockedAt", now())
        advance(i)
        progress(i + 1, row, "locked")
        check(keyguard.isKeyguardLocked && !power.isInteractive)
        row.put("advancedLockedAt", now())
        publish("unlock", i + 1)
        fixture.await("owner returns to QA", 95_000) {
            power.isInteractive && !keyguard.isKeyguardLocked && scenario.state == Lifecycle.State.RESUMED
        }
        row.put("resumedAt", now())
    }

    @Test fun liveSurfacesThroughInterruptedQueue(): Unit = runBlocking {
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" && args.getString("longQueue") == "true")
        val settings = applicationNonSecretSettingsStore(context)
        check(settings.settings.first().activeServerProfileId == null && db.queueDao().activeSnapshotOnce() == null)
        check(!File(context.cacheDir, "long-queue.json").exists())
        dir.mkdirs()
        for (i in 0 until COUNT) writeSoftWaveClip(clip(i), hz(i), seconds(i))
        stream = LongQueueStream(fixture, STREAM, clip(STREAM).readBytes())
        // Observe before decoding starts, including when Home itself is stopped.
        val meter = launch(start = CoroutineStart.UNDISPATCHED) { HomePlaybackRhythm.liveFrames.collect {} }
        var index = 0
        var stage = "start"
        try {
            val silent = args.getString("silentOutput") == "true"
            fixture.main {
                AutPlayPlaybackService.qaSilentOutput = silent
                AutPlayPlaybackService.qaPlayerObserver = observer
            }
            report.put("silentOutput", silent)
            report.put("staticUi", args.getString("staticUi") == "true")
            report.put("lockRequested", lockRequested)
            publish("starting", index)
            stream.install(online = args.getString("verifyOnlineResume") == "true")
            settings.mutate { it.copy(onboardingRevision = CURRENT_ONBOARDING_REVISION,
                pendingPublicId = "queue_fixture", appLanguage = AppLanguage.English.storedValue,
                interfaceAnimationsEnabled = args.getString("staticUi") != "true") }
            fixture.start(List(COUNT) { if (it == STREAM) "vault" else "readable" }) { seed() }
            platform = fixture.platformController()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                stage = "library"
                val screens = LongQueueScreens(compose, controller)
                val navigation = JSONObject()
                report.put("navigation", navigation)
                screens.openLibrary(navigation)
                for (i in 0 until COUNT) {
                    index = i
                    val row = JSONObject().put("index", i).put("title", title(i))
                    rows.put(row)
                    stage = "progress"
                    if (i == STREAM) {
                        stage = "network"
                        stream.recover()
                    }
                    if (i == 4 || i == 34) project(i - 1, "Late previous song", 2)
                    progress(i, row, "before")
                    stage = "transition"
                    transition(i, row)
                    if (silent) {
                        val muted = fixture.main { controller.volume == 0f && service?.volume == 0f }
                        row.put("muted", muted)
                        check(muted) { "Expected muted media output" }
                    }
                    stage = "pcm"
                    verifyPcm(i, row)
                    stage = "screen"
                    // First check the surface left open through the transition. Reopening it can hide a stuck ticker.
                    val fullFirst = i % 2 == 1
                    for (full in listOf(fullFirst, !fullFirst)) {
                        val key = if (full) "full" else "mini"
                        stage = key
                        val observation = JSONObject()
                        row.put(key, observation)
                        screens.verify(title(i), fixture.entries[i].value, full, observation,
                            measureMiniPixels = !galaxyShade)
                        verifyNotification(i, row, key)
                        val after = sample(i)
                        row.put(key + "Position", after)
                        check(after.getBoolean("matched")) { "Stale $key after rendering index $i" }
                    }
                    if (i == 5) {
                        stage = "pause"
                        verifyPaused(i, row)
                    }
                    if (i == 19 && args.getString("verifyOnlineResume") == "true") {
                        stage = "delayedGrant"
                        verifyDelayedGrant(i, row)
                    }
                    publish("playing", i)
                    stage = "advance"
                    when {
                        i == COUNT - 1 -> Unit
                        (galaxyShade || args.getString("verifyShade") == "true") && (i == 11 || i == 30) -> {
                            stage = "shade"
                            shadeTransition(scenario, i, row)
                        }
                        i == LOCK && lockRequested -> {
                            stage = "lock"
                            locked(scenario, i, row)
                        }
                        i == 10 || i == 35 -> {
                            stage = "background"
                            background(scenario, i, row)
                        }
                        else -> advance(i)
                    }
                }
                publish("finished", index)
            }
            publish("done", index)
        } catch (failure: Throwable) {
            report.put("firstFailure", JSONObject().put("stage", stage).put("index", index)
                .put("type", failure.javaClass.simpleName).put("at", now()))
            if (::platform.isInitialized && fixture.controller != null) report.put("last", sample(index))
            publish("failed", index)
            throw failure
        } finally {
            stream.release()
            meter.cancel()
            fixture.main {
                AutPlayPlaybackService.qaPlayerObserver = null
                service?.removeListener(observer)
                service = null
            }
            try { fixture.close() } finally {
                AutPlayPlaybackService.qaSilentOutput = false
                for (i in 0 until COUNT) clip(i).delete()
            }
        }
    }

    private companion object {
        const val COUNT = 50
        const val STREAM = 7
        const val LOCK = 16
    }
}
