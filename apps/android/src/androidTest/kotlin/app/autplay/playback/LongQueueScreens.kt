package app.autplay.playback

import android.app.KeyguardManager
import android.view.WindowManager
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.media3.session.MediaController
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.autplay.MainActivity
import app.autplay.R
import app.autplay.localizedAppContext
import app.autplay.ui.AppLanguage
import app.autplay.ui.formatDuration
import kotlin.math.roundToLong
import org.json.JSONObject

/** Inspect the actual Compose surfaces independently of the presentation adapter. */
internal class LongQueueScreens(
    private val compose: ComposeTestRule,
    private val controller: MediaController,
) {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val strings = localizedAppContext(context, AppLanguage.English)
    private val mini = "persistent-mini-player"
    private val panel = "now-playing-panel"

    private fun active(probe: JSONObject? = null): Boolean = compose.runOnUiThread {
        val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<MainActivity>()
        probe?.put("resumedCount", resumed.size)
        val activity = resumed.singleOrNull() ?: return@runOnUiThread false
        val qa = activity.packageName == "app.autplay.qa.musicshare"
        val focused = activity.hasWindowFocus()
        val locked = activity.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val secure = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        probe?.put("qa", qa)?.put("focused", focused)?.put("locked", locked)?.put("secure", secure)
        qa && focused && !locked && !secure
    }

    private fun shown(tag: String): Boolean = compose.onNodeWithTag(tag, useUnmergedTree = true).isDisplayed()

    fun openLibrary(navigation: JSONObject) {
        val library = compose.onNodeWithContentDescription(strings.getString(R.string.nav_library))
        compose.waitUntil("QA library navigation", 15_000) {
            // Record only QA state. Never dump a hierarchy when a different window has focus.
            val probe = JSONObject()
            navigation.put("last", probe)
            if (!active(probe)) return@waitUntil false
            navigation.put("everActive", true)
            library.isDisplayed().also { probe.put("libraryVisible", it) }
        }
        check(active()) { "QA lost focus before library navigation" }
        library.performClick()
        compose.waitUntil("Library list", 12_000) { shown("library-overview-list") || shown("library-product-list") }
    }

    private fun show(full: Boolean) {
        compose.waitUntil("QA playback surface", 10_000) { active() && (shown(panel) || shown(mini)) }
        if (full && !shown(panel)) {
            compose.onNodeWithTag("mini-player-track", useUnmergedTree = true).performTouchInput { click() }
        } else if (!full && shown(panel)) {
            compose.onNodeWithContentDescription(strings.getString(R.string.player_collapse)).performClick()
        }
        compose.waitUntil("Player expanded=$full", 8_000) {
            if (full) shown(panel) && shown("player-seek-track") else !shown(panel) && shown(mini)
        }
    }

    /** The mini player draws its bar on a 2dp Canvas with no progress semantics. */
    private fun miniMs(duration: Long): Long? {
        check(active()) { "Mini player lost focus before measurement" }
        val pixels = compose.onNodeWithTag(mini).captureToImage().toPixelMap()
        // The played segment starts at the left in English. Avoid both rounded caps.
        val inset = (pixels.width / 140).coerceAtLeast(4)
        val ends = (1..5).mapNotNull { offset ->
            val y = pixels.height - offset
            val played = pixels[inset, y]
            (inset + 1 until pixels.width - inset).firstOrNull { pixels[it, y] != played }
        }.sorted()
        if (ends.size < 2) return null
        return (ends[ends.size / 2].toDouble() * duration / pixels.width).roundToLong()
    }

    /** Use the laid-out thumb and the visible elapsed-time label, not a second media adapter. */
    private fun fullMs(duration: Long): Long? {
        val track = compose.onNodeWithTag("player-seek-track", true).fetchSemanticsNode().boundsInRoot
        val thumb = compose.onNodeWithTag("player-seek-thumb", true).fetchSemanticsNode().boundsInRoot
        if (track.width <= 0f || thumb.width <= 0f) return null
        val ms = ((thumb.center.x - track.left) / track.width * duration).roundToLong()
        val inPanel = hasAnyAncestor(hasTestTag(panel))
        val label = hasText(formatDuration(ms)) or hasText(formatDuration(ms + 100)) or hasText(formatDuration(ms - 100))
        return ms.takeIf { compose.onNode(inPanel and label, useUnmergedTree = true).isDisplayed() }
    }

    fun verify(title: String, entry: String, full: Boolean, out: JSONObject, measureMiniPixels: Boolean = true) {
        show(full)
        val scope = hasAnyAncestor(hasTestTag(if (full) panel else mini))
        val text = compose.onNode(scope and hasText(title), useUnmergedTree = true)
        val cover = compose.onNode(scope and hasContentDescription(title), useUnmergedTree = true)
        val surface = if (full) "full" else "mini"
        if (!full && !measureMiniPixels) {
            compose.waitUntil("mini title and artwork without pixel capture", 8_000) {
                active() && text.isDisplayed() && cover.isDisplayed() && compose.runOnUiThread {
                    controller.currentMediaItem?.mediaId == entry && controller.isPlaying
                }
            }
            out.put("surface", surface).put("title", title).put("coverLabel", true)
                .put("titleSeen", true).put("timelineMeasured", false)
            return
        }
        var initial = -1L
        var last = -1L
        var playerMs = -1L
        var lastPlayerMs = -1L
        var titleSeen = false
        var coverSeen = false
        try {
            compose.waitUntil("$surface title, artwork and progressing position", 8_000) {
                val duration = compose.runOnUiThread {
                    if (controller.currentMediaItem?.mediaId != entry || !controller.isPlaying) return@runOnUiThread -1L
                    playerMs = controller.currentPosition
                    controller.duration
                }
                if (duration <= 0 || playerMs < 800L) return@waitUntil false
                titleSeen = text.isDisplayed()
                coverSeen = cover.isDisplayed()
                out.put("titleSeen", titleSeen).put("coverLabel", coverSeen).put("controllerMs", playerMs)
                if (!titleSeen || !coverSeen) return@waitUntil false
                val displayed = (if (full) fullMs(duration) else miniMs(duration)) ?: return@waitUntil false
                last = displayed
                out.put("lastMs", displayed)
                lastPlayerMs = compose.runOnUiThread {
                    if (controller.currentMediaItem?.mediaId != entry || !controller.isPlaying) -1L
                    else controller.currentPosition
                }
                if (lastPlayerMs < playerMs || displayed !in playerMs - 1_000..lastPlayerMs + 300) return@waitUntil false
                if (initial < 0) {
                    initial = displayed
                    out.put("firstMs", initial)
                }
                displayed >= initial + 250 && text.isDisplayed() && cover.isDisplayed()
            }
        } catch (failure: AssertionError) {
            throw AssertionError("$surface title=$title seen=$titleSeen cover=$coverSeen " +
                "displayed=$initial..$last controller=$playerMs..$lastPlayerMs", failure)
        }
        out.put("surface", surface).put("title", title).put("coverLabel", coverSeen)
            .put("firstMs", initial).put("lastMs", last).put("controllerMs", lastPlayerMs)
    }
}
