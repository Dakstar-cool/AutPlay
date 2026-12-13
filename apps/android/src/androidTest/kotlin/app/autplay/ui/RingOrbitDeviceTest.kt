package app.autplay.ui

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.PixelCopy
import android.view.ViewTreeObserver
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.playback.HomePlaybackRhythm
import app.autplay.playback.PlaybackPulse
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.atan2
import kotlin.math.roundToInt
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Sample only the artwork stage in a dedicated QA window, on Android's real frame clock. */
class RingOrbitDeviceTest {
    private val source = Any()
    private val rhythm = HomePlaybackRhythm
    private val samples = StringBuilder("file,request_ns,copy_done_ns,level\n")
    private val draws = StringBuilder("draw_ns,angle_deg,level\n")
    private val frames = StringBuilder("intended_vsync_ns,total_ns,deadline_ns,lost_reports\n")
    private var axis: LayoutCoordinates? = null
    @Volatile private var stage: Rect? = null

    @Test fun recordOrbit() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" &&
            InstrumentationRegistry.getArguments().getString("ringOrbit") == "true")
        check(ValueAnimator.areAnimatorsEnabled()) { "Enable system animations before sampling" }
        check(!rhythm.isObserved)
        val output = File(context.cacheDir, "ring-orbit.zip")
        val pending = File(context.cacheDir, "ring-orbit.zip.tmp")
        val worker = HandlerThread("ring-orbit-metrics").apply { start() }
        rhythm.start(source)
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { screen ->
                val handler = Handler(worker.looper)
                lateinit var window: Window
                screen.onActivity { activity ->
                    window = activity.window
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    activity.setContent {
                        AutPlayTheme {
                            Box(Modifier.fillMaxSize().background(Color(0xff100f19)).padding(24.dp),
                                contentAlignment = Alignment.Center) {
                                HomeArtworkCarousel(
                                    title = "Orbit", targets = HomeSwipeTargets(),
                                    motion = rememberHomeCarouselMotion("orbit"),
                                    enabled = false, canOpen = false, onOpen = {}, onPrevious = {}, onNext = {},
                                    compactCover = true, artworkPainter = ColorPainter(Color(0xff343056)),
                                    artworkRing = { modifier ->
                                        Box(modifier.onGloballyPositioned { coordinates ->
                                            val pos = coordinates.positionInWindow()
                                            val size = coordinates.size
                                            stage = Rect(pos.x.roundToInt(), pos.y.roundToInt(),
                                                pos.x.roundToInt() + size.width, pos.y.roundToInt() + size.height)
                                        }) {
                                            Box(Modifier.matchParentSize().waveArtworkContour(
                                                Color(0xffa779ff), Color(0xff49dce8), playing = true,
                                            )) {
                                                // A child inside the layer measures its transform without painting.
                                                Box(Modifier.matchParentSize().onGloballyPositioned { axis = it })
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
                val readyBy = System.nanoTime() + 5_000_000_000L
                while ((!rhythm.isObserved || stage == null) && System.nanoTime() < readyBy) Thread.sleep(20)
                check(rhythm.isObserved && stage != null)
                val draw = ViewTreeObserver.OnDrawListener {
                    val line = axis
                    if (line != null && line.isAttached) {
                        val delta = line.localToRoot(Offset(100f, 0f)) - line.localToRoot(Offset.Zero)
                        val degrees = Math.toDegrees(atan2(delta.y.toDouble(), delta.x.toDouble()))
                        draws.append(System.nanoTime()).append(',').append(degrees).append(',')
                            .append(rhythm.state.value.level).append('\n')
                    }
                }
                val metrics = Window.OnFrameMetricsAvailableListener { _, frame, lost ->
                    val deadline = if (Build.VERSION.SDK_INT >= 31) frame.getMetric(FrameMetrics.DEADLINE) else -1L
                    frames.append(frame.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)).append(',')
                        .append(frame.getMetric(FrameMetrics.TOTAL_DURATION)).append(',')
                        .append(deadline).append(',').append(lost).append('\n')
                }
                ZipOutputStream(pending.outputStream().buffered(65536)).use { zip ->
                    zip.setLevel(0)
                    screen.onActivity {
                        window.decorView.viewTreeObserver.addOnDrawListener(draw)
                        window.addOnFrameMetricsAvailableListener(metrics, handler)
                    }
                    try {
                        capture(zip, window, handler, "quiet", PlaybackPulse(.08f, .05f, .08f))
                        capture(zip, window, handler, "loud", PlaybackPulse(.90f, .66f, .55f))
                    } finally {
                        screen.onActivity {
                            window.decorView.viewTreeObserver.removeOnDrawListener(draw)
                            window.removeOnFrameMetricsAvailableListener(metrics)
                        }
                    }
                    val drained = CountDownLatch(1)
                    handler.post { drained.countDown() }
                    check(drained.await(2, TimeUnit.SECONDS))
                    for ((name, data) in listOf("samples" to samples, "draws" to draws, "frames" to frames)) {
                        check(data.count { it == '\n' } > 300) { "Insufficient $name" }
                        zip.putNextEntry(ZipEntry("$name.csv"))
                        zip.write(data.toString().toByteArray())
                        zip.closeEntry()
                    }
                }
            }
            check(pending.renameTo(output))
        } finally {
            rhythm.stop(source)
            worker.quitSafely()
            pending.delete()
        }
    }

    private fun capture(zip: ZipOutputStream, window: Window, handler: Handler, name: String, pulse: PlaybackPulse) {
        rhythm.publish(source, pulse)
        Thread.sleep(1_000) // Wait for the mesh to settle before measuring the steady orbit.
        val rect = checkNotNull(stage)
        check(rect.width() == rect.height() && rect.width() > 0)
        val image = Bitmap.createBitmap(288, 288, Bitmap.Config.ARGB_8888)
        val start = System.nanoTime()
        var saved = 0
        for (tick in 0 until 450) {
            val remaining = start + tick * 1_000_000_000L / 30 - System.nanoTime()
            if (remaining < -33_333_333L) continue
            if (remaining > 0) TimeUnit.NANOSECONDS.sleep(remaining)
            check(stage == rect && rhythm.isObserved && rhythm.state.value == pulse)
            val done = CountDownLatch(1)
            var status = -1
            val request = System.nanoTime()
            PixelCopy.request(window, Rect(rect), image, { status = it; done.countDown() }, handler)
            check(done.await(2, TimeUnit.SECONDS) && status == PixelCopy.SUCCESS) { "PixelCopy status $status" }
            val copied = System.nanoTime()
            val path = "$name/${saved.toString().padStart(4, '0')}.jpg"
            zip.putNextEntry(ZipEntry(path))
            check(image.compress(Bitmap.CompressFormat.JPEG, 88, zip))
            zip.closeEntry()
            samples.append(path).append(',').append(request).append(',').append(copied).append(',')
                .append(pulse.level).append('\n')
            saved++
        }
        check(saved >= 300) { "Insufficient samples for $name: $saved" }
    }
}
