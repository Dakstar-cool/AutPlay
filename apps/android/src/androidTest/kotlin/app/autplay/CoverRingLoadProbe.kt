package app.autplay

import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.playback.HomePlaybackRhythm
import app.autplay.playback.PlaybackRuntimeState
import app.autplay.playback.PlaybackServiceLifecycleTest
import java.util.Locale
import kotlin.math.ceil
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in device benchmark. MainActivity runs on Android's real frame clock during playback. */
@SdkSuppress(minSdkVersion = 31)
class CoverRingLoadProbe {
    @Test fun measure(): Unit = runBlocking {
        val mode = InstrumentationRegistry.getArguments().getString("ringPerf")
        assumeTrue(mode in listOf("on", "off", "away", "sweep"))
        val animated = mode != "off"
        val observedDuringSample = mode == "on" || mode == "sweep"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val settings = applicationNonSecretSettingsStore(context)
        val previous = settings.settings.first()
        val fixture = PlaybackServiceLifecycleTest.Fixture(1)
        val thread = HandlerThread("ring-frame-metrics").apply { start() }
        val totals = mutableListOf<Long>()
        val gpu = mutableListOf<Long>()
        val budgets = mutableListOf<Long>()
        var missed = 0
        var lost = 0
        var startNs = Long.MAX_VALUE
        var endNs = Long.MIN_VALUE
        val listener = Window.OnFrameMetricsAvailableListener { _, frame, dropped ->
            val total = frame.getMetric(FrameMetrics.TOTAL_DURATION)
            val budget = frame.getMetric(FrameMetrics.DEADLINE)
            if (total > 0 && budget > 0) synchronized(totals) {
                if (frame.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) !in startNs..<endNs) {
                    return@OnFrameMetricsAvailableListener
                }
                totals.add(total)
                budgets.add(budget)
                frame.getMetric(FrameMetrics.GPU_DURATION).takeIf { it > 0 }?.let(gpu::add)
                if (total > budget) missed++
                lost += dropped
            }
        }
        suspend fun prepareSettings() = settings.mutate { it.copy(
            appLanguage = "EN", onboardingRevision = CURRENT_ONBOARDING_REVISION, pendingPublicId = "ring_probe",
            activeServerProfileId = null, activeUserId = null, deviceId = null, interfaceAnimationsEnabled = animated,
        ) }
        prepareSettings()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { screen ->
                var launchIntent: android.content.Intent? = null
                fixture.start(listOf("readable")) {
                    prepareSettings()
                    val dao = fixture.database.localAudioDao()
                    val source = dao.statesForPlayback(fixture.tracks.single(), 1).single()
                    val clip = if (mode == "sweep") "ring-sweep" else "ring-load"
                    dao.upsertState(source.copy(contentUri = "content://${instrumentation.context.packageName}.readable/audio/$clip"))
                    seedSunsetArtwork(context, fixture.database, "legacy-unscoped", fixture.tracks.single(), warm = true)
                }
                fixture.await("home playing at benchmark level", timeoutMs = 20_000) {
                    PlaybackRuntimeState.state.value.isPlaying && HomePlaybackRhythm.isObserved == animated &&
                        (!animated || HomePlaybackRhythm.state.value.level > .72f)
                }
                if (mode == "away") {
                    screen.onActivity {
                        launchIntent = android.content.Intent(it.intent)
                        it.startActivity(app.autplay.playback.PlaybackNotification.activityIntent(it))
                    }
                    fixture.await("Home visualizer should stop in the full player") {
                        PlaybackRuntimeState.state.value.isPlaying && !HomePlaybackRhythm.isObserved
                    }
                }
                delay(5_000)
                val power = context.getSystemService(PowerManager::class.java)
                var hz = 0f
                screen.onActivity {
                    hz = it.display!!.refreshRate
                    it.window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
                }
                val position = PlaybackRuntimeState.state.value.positionMs
                val cpu = Process.getElapsedCpuTime()
                val start = SystemClock.elapsedRealtime()
                synchronized(totals) {
                    startNs = System.nanoTime()
                    endNs = startNs + 15_000_000_000L
                }
                delay(15_000)
                val elapsed = SystemClock.elapsedRealtime() - start
                val cpuPct = (Process.getElapsedCpuTime() - cpu) * 100.0 / elapsed
                val player = PlaybackRuntimeState.state.value
                val memory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
                screen.onActivity { activity ->
                    activity.window.removeOnFrameMetricsAvailableListener(listener)
                    // ActivityScenario matches teardown callbacks against the original launch intent.
                    launchIntent?.let(activity::setIntent)
                }
                check(player.isPlaying && player.positionMs - position in (elapsed - 2000)..(elapsed + 2000)) {
                    "Playback did not advance throughout the sample"
                }
                check(HomePlaybackRhythm.isObserved == observedDuringSample)
                fun p95(ns: List<Long>): Double = if (ns.isEmpty()) -1.0 else
                    ns.sorted()[(ceil(ns.size * .95).toInt() - 1)] / 1e6
                synchronized(totals) {
                    check(totals.size >= if (observedDuringSample) 150 else 1)
                    Log.i("CoverRingLoad", String.format(Locale.ROOT,
                        "mode=%s hz=%.1f elapsedMs=%d frames=%d missed=%d lost=%d p95Ms=%.3f gpu95Ms=%.3f budget95Ms=%.3f cpuPct=%.2f pssMiB=%.1f thermal=%d level=%.3f",
                        mode, hz, elapsed, totals.size, missed, lost, p95(totals), p95(gpu), p95(budgets), cpuPct,
                        memory.totalPss / 1024.0, power.currentThermalStatus, HomePlaybackRhythm.state.value.level))
                }
            }
        } finally {
            thread.quitSafely()
            try { fixture.close() } finally { settings.update(previous) }
        }
    }
}
