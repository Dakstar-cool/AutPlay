package app.autplay.playback

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Rect
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.room3.useWriterConnection
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.MomentRepository
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.LocalId
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only invoked explicitly on the isolated physical probe installation. */
@UnstableApi
class MomentPhysicalDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val title = "F01 M52"
    private val mic = Intent().setClassName(context, "app.autplay.probe.MomentMicrophone")

    private fun report(value: String) {
        inst.sendStatus(2, Bundle().apply { putString("momentProbe", value) })
    }

    private fun key(code: String) {
        require(code == "KEYCODE_SLEEP" || code == "KEYCODE_WAKEUP")
        ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("input keyevent $code"))
            .use { it.readBytes() }
    }

    // One mono file, two unambiguously distinguishable test intervals with silent surroundings.
    private fun fixtureFile(): File {
        val dir = File(context.cacheDir, "autoplay-update").apply { mkdirs() }
        val rate = 48_000
        val size = rate * 12 * 2
        val data = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2)
            .putShort(2).putShort(16).put("data".toByteArray()).putInt(size)
        fun pair(hz1: Int, hz2: Int, second: Int) {
            data.position(44 + second * rate * 2)
            repeat(2 * rate) { frame ->
                val t = 2 * PI * frame / rate
                val gain = minOf(frame, 2 * rate - 1 - frame, 480) / 480.0
                data.putShort((gain * 6200 * (sin(hz1 * t) + sin(hz2 * t))).toInt().toShort())
            }
        }
        pair(900, 1400, 2)
        pair(1100, 1700, 8)
        return File.createTempFile("moment", ".wav", dir).apply { writeBytes(data.array()) }
    }

    private fun nodes(node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        yield(node)
        for (i in 0 until node.childCount) node.getChild(i)?.let { yieldAll(nodes(it)) }
    }

    private fun resource(node: AccessibilityNodeInfo) = node.viewIdResourceName.orEmpty().substringAfterLast('/')

    private fun playButton(node: AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser || !node.isEnabled || !node.isClickable) return false
        val description = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
        return description in setOf("play", "resume", "воспроизвести", "воспроизведение", "продолжить", "играть") ||
            resource(node).lowercase().replace("_", "").endsWith("playpause")
    }

    // Only inspect System UI and activate Play in the widget containing this fixture's title.
    // No screenshots, dumps of notifications, lock credentials or global media events.
    private fun tapClock(node: AccessibilityNodeInfo) {
        check(resource(node) == "common_time_area" && node.packageName == "com.android.systemui")
        check(keyguard.isKeyguardLocked && keyguard.isDeviceLocked)
        val rect = Rect().apply { node.getBoundsInScreen(this) }
        check(!rect.isEmpty)
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, rect.exactCenterX(), rect.exactCenterY(), 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(inst.uiAutomation.injectInputEvent(event, true))
            } finally { event.recycle() }
        }
    }

    private var overlay = false

    private suspend fun clickLockedPlay() {
        val automation = inst.uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        var seenTitle = false
        val ids = mutableSetOf<String>()
        var surface = "keyguard"
        val inspected = mutableSetOf<String>()
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < 12_000) {
            val elapsed = SystemClock.elapsedRealtime() - start
            var clock: AccessibilityNodeInfo? = null
            check(keyguard.isKeyguardLocked && keyguard.isDeviceLocked)
            val roots = listOfNotNull(automation.rootInActiveWindow) + automation.windows.mapNotNull { it.root }
            for (root in roots.distinct()) {
                if (root.packageName !in setOf("com.android.systemui", "com.samsung.android.app.aodservice")) continue
                val visible = nodes(root).filter { it.isVisibleToUser }.toList()
                if (root.packageName == "com.android.systemui") {
                    visible.firstOrNull { resource(it) == "common_time_area" }?.let { clock = it }
                }
                ids += visible.map(::resource).filter { id ->
                    id.matches(Regex("[A-Za-z0-9_]{1,60}")) &&
                        listOf("media", "action", "play", "music", "clock", "widget").any { id.contains(it, true) }
                }
                if (visible.size > 1 && inspected.add(surface)) {
                    report("inspect=$surface nodes=${visible.size} ids=$ids")
                }
                val marker = visible.firstOrNull {
                    it.text?.contains(title) == true || it.contentDescription?.contains(title) == true
                } ?: continue
                seenTitle = true
                var part: AccessibilityNodeInfo? = marker
                for (depth in 0..6) {
                    val group = part ?: break
                    if (group == root) break
                    val button = nodes(group).filter(::playButton).singleOrNull()
                    if (button != null && button.packageName == root.packageName) {
                        check(keyguard.isDeviceLocked && keyguard.isKeyguardLocked && power.isInteractive)
                        val time = SystemClock.elapsedRealtime()
                        if (button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            report("SystemUI Play surface=$surface id=${resource(button)} keyguard=true secure=true clickMs=$time")
                            return
                        }
                    }
                    part = group.parent
                }
            }
            if (surface == "keyguard" && elapsed > 1_500) {
                overlay = automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                report("quickSettings=$overlay")
                surface = "quick"
                delay(700)
            } else if (surface == "quick" && elapsed > 4_000) {
                check(keyguard.isKeyguardLocked && keyguard.isDeviceLocked)
                overlay = automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                report("shade=$overlay")
                surface = "shade"
                delay(700)
            } else if (surface == "shade" && elapsed > 6_000) {
                ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("cmd statusbar collapse"))
                    .use { it.readBytes() }
                surface = "collapsed"
                delay(700)
            } else if (surface == "collapsed" && clock != null && !seenTitle) {
                report("clockMs=${SystemClock.elapsedRealtime()}")
                tapClock(checkNotNull(clock))
                surface = "widgets"
                overlay = true
                delay(500)
            }
            delay(150)
        }
        error("No scoped SystemUI Play. marker=$seenTitle ids=$ids")
    }

    @Test fun acousticSets() = measure(MomentMode.SETS)
    @Test fun acousticContinuous() = measure(MomentMode.CONTINUOUS)
    @Test fun acousticInterval() = measure(MomentMode.INTERVAL)
    @Test fun lockedPlay() = measure(MomentMode.SETS, lock = true)

    @Test fun lockedSessionPlay() = measure(MomentMode.SETS, lock = true, viaSession = true)

    private fun measure(mode: MomentMode, lock: Boolean = false, viaSession: Boolean = false): Unit = runBlocking {
        assumeTrue(context.packageName == "app.autplay.qa.moments119" &&
            InstrumentationRegistry.getArguments().getString("momentPhysical") == "true")
        val audio = context.getSystemService(AudioManager::class.java)
        val level = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        check(level in 1..7 && !audio.isStreamMute(AudioManager.STREAM_MUSIC))
        check(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.type in setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BLE_HEADSET,
        ) })
        if (keyguard.isKeyguardLocked) {
            // Return to the ordinary keyguard from any expanded system panel. Never unlock.
            key("KEYCODE_SLEEP")
            delay(950)
            key("KEYCODE_WAKEUP")
            delay(900)
        }
        val fixture = PlaybackServiceLifecycleTest.Fixture(entryCount = 1)
        val db = fixture.database
        val repo = MomentRepository(db, "legacy-unscoped")
        val ref = fixture.tracks.single()
        val file = fixtureFile()
        val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
        val probe = MomentToneProbe()
        val activity = inst.startActivitySync(Intent(context, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val list = repo.configure(null, title, mode, 2)
        var slept = false
        try {
            fixture.main {
                activity.setContentView(TextView(activity).apply { text = "AutPlay · Проверка динамика M52" })
            }
            fixture.await("foreground") { fixture.main { activity.hasWindowFocus() } }
            db.libraryDao().upsertTrackRef(UserTrackRefEntity(ref, null, null, null, "UNRESOLVED",
                title, "AutPlay", null, 12_000, null, "LOCAL_ONLY", null, 0, 1, 1, null))
            db.localAudioDao().upsertState(LocalAudioStateEntity(fixture.audioIds.single(), ref, null, null,
                uri.toString(), false, null, null, null, null, "pcm_s16le", "wav", 768_000, 48_000, 1,
                12_000, "AVAILABLE", "USER_IMPORT", file.length(), null, null, 1, 1))
            val source = loadMomentSource(context, repo.profile, ref, null, 0, 12_000)
            repo.save(list, ref, MomentClip(source.version, 2_000, 4_000))
            repo.save(list, ref, MomentClip(source.version, 8_000, 10_000))
            val selected = repo.dao.snapshot(repo.profile, list).first()
            context.startForegroundService(mic)
            fixture.await("microphone notice") {
                context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == 11901 }
            }
            probe.start()
            fixture.await("background level", 3_000) { probe.blocks >= 60 }
            check(probe.a == 0 && probe.b == 0)
            report("mode=$mode lock=$lock speakerLevel=$level baselineBlocks=${probe.blocks}")
            if (lock) {
                fixture.main { activity.finish() }
                inst.waitForIdleSync()
                key("KEYCODE_SLEEP")
                slept = true
                fixture.await("secure lock", 12_000) {
                    keyguard.isKeyguardLocked && keyguard.isDeviceLocked && !power.isInteractive
                }
                report("screenOffLockedMs=${SystemClock.elapsedRealtime()}")
            }
            report("startMs=${SystemClock.elapsedRealtime()}")
            repo.play(selected, fixture.owner)
            fixture.connect()
            val snapshot = checkNotNull(db.queueDao().activeSnapshotOnce())
            fixture.rememberSnapshot(LocalId(snapshot.queueSnapshotId))
            val entries = db.queueDao().entries(snapshot.queueSnapshotId, 2)
            val next = entries.last().queueEntryId
            fixture.await("first 2s item") {
                fixture.main { fixture.controller!!.run {
                    isPlaying && currentMediaItem?.mediaId == entries.first().queueEntryId && duration == 2_000L
                } }
            }
            if (lock) {
                key("KEYCODE_WAKEUP")
                slept = false
                fixture.await("lockscreen visible") { power.isInteractive && keyguard.isDeviceLocked }
            }
            if (mode != MomentMode.CONTINUOUS) {
                fixture.await("second moment prepared") {
                    MomentStatus.waiting.value?.entry == next && fixture.main {
                        fixture.controller!!.run { currentMediaItem?.mediaId == next && !playWhenReady && currentPosition == 0L }
                    }
                }
                val wait = checkNotNull(MomentStatus.waiting.value)
                report("waitMs=${SystemClock.elapsedRealtime()} deadline=${wait.deadline}")
                delay(500)
                val heard = probe.a
                delay(650)
                check(probe.a == heard && probe.b == 0)
                check(fixture.main { !fixture.controller!!.playWhenReady })
                if (mode == MomentMode.SETS) {
                    check(wait.deadline == null)
                    if (lock) {
                        check(keyguard.isKeyguardLocked && keyguard.isDeviceLocked)
                        val platform = fixture.platformController()
                        val state = checkNotNull(platform.playbackState)
                        val matchesTitle = platform.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) == title
                        val canPlay = state.actions and android.media.session.PlaybackState.ACTION_PLAY != 0L
                        report("platformTitle=$matchesTitle canPlay=$canPlay state=${state.state}")
                        check(matchesTitle && canPlay && state.state == android.media.session.PlaybackState.STATE_PAUSED)
                        if (viaSession) {
                            report("transportControls keyguard=true resumeMs=${SystemClock.elapsedRealtime()}")
                            platform.transportControls.play()
                        } else clickLockedPlay()
                    } else {
                        report("resumeMs=${SystemClock.elapsedRealtime()}")
                        fixture.owner.dispatch(PlaybackCommand.Resume)
                    }
                }
            }
            fixture.await("second 2s item") {
                fixture.main { fixture.controller!!.run {
                    isPlaying && currentMediaItem?.mediaId == next && duration == 2_000L && currentPosition > 0L
                } }
            }
            if (lock) check(keyguard.isKeyguardLocked && keyguard.isDeviceLocked)
            report("secondMs=${SystemClock.elapsedRealtime()} locked=${keyguard.isDeviceLocked}")
            fixture.await("end of second") { fixture.main { fixture.controller!!.playbackState == Player.STATE_ENDED } }
            delay(420)
            probe.close()
            val result = JSONObject(probe.snapshot())
            check(result.getInt("error") == 0 && result.getLong("stopMs") > 0)
            check(probe.a in 140..225 && probe.b in 140..225) { "Expected both tone pairs for two seconds each" }
            check(result.getJSONArray("runsA").getJSONArray(0).getLong(0) <
                result.getJSONArray("runsB").getJSONArray(0).getLong(0))
            check(audio.getStreamVolume(AudioManager.STREAM_MUSIC) == level)
        } finally {
            probe.close()
            context.stopService(mic)
            report(probe.snapshot())
            if (overlay && keyguard.isKeyguardLocked && power.isInteractive) {
                ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("cmd statusbar collapse"))
                    .use { it.readBytes() }
            }
            if (slept) key("KEYCODE_WAKEUP")
            fixture.main { if (!activity.isFinishing) activity.finish() }
            try { fixture.close() } finally {
                db.useWriterConnection { connection ->
                    connection.usePrepared("DELETE FROM moment_entry WHERE playlistId=?") { it.bindText(1, list); it.step() }
                    connection.usePrepared("DELETE FROM moment_playlist WHERE id=?") { it.bindText(1, list); it.step() }
                }
                file.delete()
            }
        }
    }
}
