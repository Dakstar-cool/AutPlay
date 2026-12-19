package app.autplay.ui.playlist

import android.graphics.Rect
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import androidx.room3.withWriteTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.MainActivity
import app.autplay.R
import app.autplay.application.importing.ContentUriInspector
import app.autplay.application.importing.ContentUriStatus
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.domain.LocalId
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.PlaylistEntity
import app.autplay.data.local.entity.PlaylistEntryEntity
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.localizedAppContext
import app.autplay.ui.AppLanguage
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 26)
class PlaylistScrollProbe {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Suppress("DEPRECATION")
    @Test fun openAndFlingSyntheticPlaylists() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(context.packageName in setOf("app.autplay.qa", "app.autplay.qa.releasecheck") &&
            arguments.getString("playlistScrollProbe") == "true")
        val openingOnly = arguments.getString("playlistOpeningOnly") == "true"
        val settings = applicationNonSecretSettingsStore(context)
        val original = runBlocking { settings.settings.first() }
        assumeTrue(original.activeServerProfileId == null)
        val counts = listOf(20, 5_200)
        try {
            runBlocking {
                settings.update(original.copy(appLanguage = "EN", onboardingRevision = CURRENT_ONBOARDING_REVISION,
                    pendingPublicId = "playlist_probe"))
                counts.forEach { seed(AutPlayRuntime.database(context), it) }
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val probe = FrameProbe()
                val metrics = context.resources.displayMetrics
                val window = Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
                try {
                    scenario.onActivity { activity ->
                        probe.attach(activity.window)
                        val visible = Rect()
                        if (activity.window.decorView.getGlobalVisibleRect(visible)) window.set(visible)
                    }
                    val strings = localizedAppContext(context, AppLanguage.English)
                    click(strings.getString(R.string.nav_library))
                    click(strings.getString(R.string.library_section_playlists), findTab = true)
                    for (count in counts) {
                        val withImport = count >= 5_000 && arguments.getString("playlistImport") == "true"
                        val visits = if (openingOnly) 1 else if (withImport) 4 else 3
                        repeat(visits) { visit ->
                            val playlist = name(count)
                            val openButton = awaitNode(playlist, clickable = true)
                            val start = SystemClock.elapsedRealtimeNanos()
                            press(openButton)
                            awaitNode(title(count, 0), clickable = true).recycle()
                            val elapsedMs = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
                            Log.i(TAG, "open rows=$count visit=$visit interactiveMs=$elapsedMs")
                            if (visit == 3) {
                                scrollDuringImport(probe, window, count)
                            } else if (visit > 0) {
                                scroll(probe, window, count, "browse")
                                back()
                                click(playlist)
                                click(strings.getString(R.string.playlist_actions))
                                click(strings.getString(R.string.action_edit))
                                awaitNode(strings.getString(R.string.detail_finish_edit)).recycle()
                                scroll(probe, window, count, "edit")
                                back()
                                SystemClock.sleep(120)
                            }
                            back()
                            awaitNode(playlist, clickable = true).recycle()
                        }
                    }
                } finally {
                    scenario.onActivity { probe.close(it.window) }
                }
            }
        } finally {
            runBlocking { settings.update(original) }
        }
    }

    private fun scrollDuringImport(probe: FrameProbe, bounds: Rect, count: Int) = runBlocking {
        val library = LibraryVerticalSliceRepository(AutPlayRuntime.database(context))
        val inspector = ContentUriInspector(context.contentResolver)
        val authority = instrumentation.context.packageName + ".readable"
        val committed = AtomicInteger()
        val importer = launch(Dispatchers.IO) {
            while (true) {
                val index = committed.get()
                val audio = inspector.inspect("content://$authority/audio/$index/tone")
                check(audio.status == ContentUriStatus.AVAILABLE)
                library.importUri(null, LocalId.random(), LocalId.random(), LocalId.random(), LocalId.random(),
                    "Background import $index", "Synthetic artist", audio, true, System.currentTimeMillis())
                committed.incrementAndGet()
                delay(100)
            }
        }
        try {
            scroll(probe, bounds, count, "browse-import", committed)
        } finally {
            importer.cancelAndJoin()
        }
    }

    private fun scroll(probe: FrameProbe, bounds: Rect, count: Int, mode: String, imports: AtomicInteger? = null) {
        val x = bounds.centerX()
        val from = (bounds.top + bounds.height() * 0.83f).toInt()
        val to = (bounds.top + bounds.height() * 0.45f).toInt()
        val firstVisible = visibleTrack(count)
        val startCount = imports?.get() ?: 0
        probe.reset()
        var peakPssKb = 0
        repeat(5) {
            shell("input swipe $x $from $x $to 130")
            SystemClock.sleep(350)
            val memory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
            peakPssKb = maxOf(peakPssKb, memory.totalPss)
        }
        val metrics = probe.result()
        if (imports != null) {
            val completed = imports.get() - startCount
            Log.i(TAG, "rows=$count mode=$mode importedDuringSwipes=$completed")
            check(completed > 0) { "No imports committed during the measured swipes" }
        }
        val lastVisible = visibleTrack(count)
        Log.i(TAG, "scroll rows=$count mode=$mode $metrics samplePeakPssKb=$peakPssKb " +
            "visibleSampleBefore=$firstVisible visibleSampleAfter=$lastVisible")
        if (count >= 5_000) {
            check(firstVisible != null && lastVisible != null && firstVisible != lastVisible) {
                "The $mode swipe segment did not move between visible synthetic rows."
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun visibleTrack(count: Int): Int? {
        val pattern = Regex("Synthetic $count track (\\d+)")
        val until = SystemClock.elapsedRealtime() + 3_000
        do {
            var index: Int? = null
            findNode { node ->
                index = node.text?.let { pattern.find(it) }?.groupValues?.get(1)?.toInt()
                index != null
            }?.recycle()
            if (index != null) return index
            SystemClock.sleep(75)
        } while (SystemClock.elapsedRealtime() < until)
        return null
    }

    private fun back() = shell("input keyevent 4")

    private fun click(label: String, findTab: Boolean = false) =
        press(awaitNode(label, clickable = true, findTab = findTab))

    @Suppress("DEPRECATION")
    private fun press(node: AccessibilityNodeInfo) {
        try {
            check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        } finally {
            node.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun awaitNode(label: String, clickable: Boolean = false, findTab: Boolean = false): AccessibilityNodeInfo {
        val until = SystemClock.elapsedRealtime() + 20_000
        val scrollRight = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
        val scrollDown = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
        while (SystemClock.elapsedRealtime() < until) {
            findNode { node ->
                node.text?.contains(label, ignoreCase = true) == true ||
                    node.contentDescription?.contains(label, ignoreCase = true) == true
            }?.let { node -> (if (clickable) clickableAncestor(node) else node)?.let { return it } }
            if (findTab) {
                for (direction in listOf(scrollRight, scrollDown)) {
                    val node = findNode { direction in it.actionList } ?: continue
                    val moved = node.performAction(direction.id)
                    node.recycle()
                    if (moved) break
                }
            }
            SystemClock.sleep(75)
        }
        val sample = mutableListOf<String>()
        findNode { node ->
            if (node.packageName == context.packageName && sample.size < 30) {
                val description = node.text ?: node.contentDescription
                if (!description.isNullOrBlank()) sample += description.toString()
            }
            false
        }
        error("UI element was not visible: $label. Visible app labels: $sample")
    }

    @Suppress("DEPRECATION")
    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current = node
        while (!current.isClickable) {
            val parent = current.parent
            current.recycle()
            current = parent ?: return null
        }
        return current
    }

    @Suppress("DEPRECATION")
    private fun findNode(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(root)
        try {
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                if (node.isVisibleToUser && matches(node)) return node
                repeat(node.childCount) { index -> node.getChild(index)?.let(pending::addLast) }
                node.recycle()
            }
            return null
        } finally {
            pending.forEach { it.recycle() }
        }
    }

    private fun shell(command: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
    }

    private suspend fun seed(db: AutPlayDatabase, count: Int) = db.withWriteTransaction {
        val playlistId = id("playlist-$count")
        if (db.playlistDao().playlist(playlistId) != null) return@withWriteTransaction
        db.playlistDao().insertPlaylist(PlaylistEntity(playlistId, null, name(count), null, "PRIVATE", "MANUAL",
            null, null, "LOCAL_ONLY", null, 0, 1, 1, null))
        for (page in (0 until count).chunked(250)) {
            val tracks = page.filter { it == 0 || it % 8 != 7 }
            db.libraryDao().upsertTrackRefs(tracks.map { index ->
                UserTrackRefEntity(id("track-$count-$index"), null, null, null,
                    if (index % 11 == 10) "CATALOG_ONLY" else "UNRESOLVED",
                    title(count, index), "Synthetic artist ${index % 200}", "Synthetic album", 180_000,
                    null, "LOCAL_ONLY", null, 0, 1, 1, null)
            })
            for (index in tracks) {
                val json = """{"revision":1,"state":"LOCAL","fields":{"title":"${title(count, index)}","artist":"Synthetic artist ${index % 200}"},"provenance":{}}"""
                db.trackMetadataDao().upsert(TrackMetadataEntity("legacy-unscoped", id("track-$count-$index"), 1, json, null, 1))
            }
            db.playlistDao().upsertEntries(page.map { index ->
                val track = if (index % 8 == 7) index - 1 else index
                val key = index.toString().padStart(6, '0')
                PlaylistEntryEntity(id("entry-$count-$index"), null, playlistId, id("track-$count-$track"),
                    key, key, index.toLong(), 1, "LOCAL_ONLY", null, 0, null)
            })
        }
    }

    private class FrameProbe {
        private val thread = HandlerThread("playlist-frame-metrics").apply { start() }
        private val frames = mutableListOf<Long>()
        private var dropped = 0
        private var sinceNanos = Long.MAX_VALUE
        private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
            synchronized(frames) {
                if (metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) >= sinceNanos) {
                    val deadline = if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.DEADLINE) else 0
                    val budget = if (deadline > 0) deadline else 16_666_667L
                    val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
                    if (duration >= 0) frames += duration - budget
                    dropped += lost
                }
            }
        }

        fun attach(window: Window) = window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
        fun close(window: Window) { window.removeOnFrameMetricsAvailableListener(listener); thread.quitSafely() }
        fun reset() = synchronized(frames) { frames.clear(); dropped = 0; sinceNanos = System.nanoTime() }
        fun result(): String = synchronized(frames) {
            sinceNanos = Long.MAX_VALUE
            check(frames.isNotEmpty()) { "No frames were captured during swipes" }
            val sorted = frames.sorted()
            val p95 = sorted.getOrNull(ceil(sorted.size * 0.95).toInt() - 1)?.div(1_000_000.0)
            val missed = 100.0 * frames.count { it > 0 } / frames.size
            val hwm = File("/proc/self/status").useLines { lines -> lines.firstOrNull { it.startsWith("VmHWM:") } }
                ?.substringAfter(':')?.trim()?.substringBefore(' ')
            "frames=${frames.size} dropped=$dropped missedPct=$missed p95OverrunMs=$p95 processPeakRssKb=$hwm"
        }
    }

    private companion object {
        const val TAG = "AutPlayPlaylistProbe"
        fun name(count: Int): String = "QA Playlist $count"
        fun title(count: Int, index: Int): String = "Synthetic $count track $index"
        fun id(label: String): String = UUID.nameUUIDFromBytes("autplay-playlist-probe-$label".encodeToByteArray()).toString()
    }
}
