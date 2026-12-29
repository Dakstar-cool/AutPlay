package app.autplay.ui.playlist

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.room3.useWriterConnection
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.domain.LocalId
import app.autplay.playback.MomentClip
import app.autplay.playback.MomentMode
import app.autplay.playback.MomentStatus
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.PlaybackRuntimeState
import app.autplay.playback.PlaybackServiceLifecycleTest
import app.autplay.playback.loadMomentSource
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.ui.AutPlayTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** I24. Use one silent WAV in the disposable QA profile, including the final library play. */
@UnstableApi
class JointEditorCompletionTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)
    private fun waitFor(label: String) = compose.waitUntil(15_000) {
        compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
    }

    private fun click(id: Int) {
        val label = text(id)
        waitFor(label)
        val node = compose.onAllNodesWithText(label)[0]
        if (id == R.string.moments_sets) node.performScrollTo()
        node.assertIsEnabled().performClick()
    }

    private fun waitForDescription(label: String) = compose.waitUntil(15_000) {
        compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
    }

    private fun range(start: String, end: String, duration: String) =
        text(R.string.moments_range, start, end, duration)

    private fun bounds(start: String, end: String) = text(R.string.moments_bounds, start, end)

    private fun menu(id: String) = compose.onNodeWithTag("moment-menu-$id").performClick()

    private fun plusSecond(label: Int, value: String) {
        val control = text(label, value)
        waitForDescription(control)
        val description = text(R.string.moments_fine, control, "+1")
        compose.onNodeWithContentDescription(description).performScrollTo().assertIsEnabled().performClick()
    }

    private fun awaitClosed() = compose.waitUntil(15_000) {
        compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
    }

    @Test fun previewEditPlayRemoveAndRestoreOriginal(): Unit = runBlocking {
        assumeTrue(context.packageName == "app.autplay.qa.cold119")
        val fixture = PlaybackServiceLifecycleTest.Fixture(1)
        val db = fixture.database
        val dao = db.momentDao()
        val queue = db.queueDao()
        val ref = fixture.tracks.single()
        val profile = "legacy-unscoped"
        val name = "Editor-" + ref.take(8)
        val selection = mutableStateOf(PlaybackPresentationState(localTrackRefId = ref))
        suspend fun history() = db.historyDao().recent(50).first().filter { it.localUserTrackRefId == ref }
        try {
            fixture.start(listOf("readable"), queueType = "LIBRARY", sourceOrigin = "LIBRARY") {
                db.libraryDao().upsertEntry(LibraryEntryEntity(LocalId.random().value, null, ref, 1, "IMPORT",
                    "LOCAL", "LOCAL_ONLY", null, 0, null, 1, profile))
            }
            val controller = checkNotNull(fixture.controller)
            val initial = fixture.entries.single().value
            fixture.await("whole original") {
                fixture.main { controller.isPlaying && controller.duration == 40_000L &&
                    controller.currentMediaItem?.mediaId == initial }
            }
            val before = loadMomentSource(context, profile, ref, initial, 0, 40_000)
            val title = checkNotNull(before.title)
            assertTrue(before.version.startsWith("sha256:"))
            suspend fun editAt(ms: Long) {
                fixture.main { controller.pause(); controller.seekTo(ms) }
                fixture.await("paused at editor origin") {
                    fixture.main { !controller.playWhenReady && controller.currentPosition == ms &&
                        controller.playbackState == Player.STATE_READY }
                }
                fixture.main {
                    selection.value = PlaybackPresentationState(mediaId = initial, localTrackRefId = ref,
                        positionMs = controller.currentPosition, durationMs = controller.duration)
                }
                compose.onNodeWithTag("save-moment").performClick()
            }
            compose.setContent { AutPlayTheme { Column { MomentButton(selection.value); MomentButton() } } }
            editAt(4_000)
            waitForDescription(range("00:00", "00:04", "00:04"))
            compose.onNodeWithContentDescription(text(R.string.moments_cut)).assertExists()
            compose.waitUntil(30_000) {
                compose.onAllNodesWithText(text(R.string.moments_analyzing)).fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText(text(R.string.moments_wave_error)).assertDoesNotExist()
            fixture.await("paused position persisted") { queue.activeSnapshotOnce()?.currentPositionMs == 4_000L }
            val activeBefore = queue.activeSnapshotOnce()?.activeSessionObservedPlayedMs
            val historyBefore = history()
            val preview = SystemClock.elapsedRealtime()
            compose.onNodeWithTag("moment-preview").performScrollTo().performClick()
            waitForDescription(text(R.string.moments_stop))
            compose.waitUntil(12_000) {
                compose.onAllNodesWithTag("moment-preview-position").fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitUntil(15_000) { MomentStatus.preview.value == null }
            assertTrue(SystemClock.elapsedRealtime() - preview >= 3_500)
            assertNull(MomentStatus.failed.value)
            assertEquals(historyBefore, history())
            assertEquals(activeBefore, queue.activeSnapshotOnce()?.activeSessionObservedPlayedMs)

            click(R.string.moments_choose_action)
            click(R.string.moments_new_list)
            compose.onNode(hasSetTextAction()).performTextInput(name)
            click(R.string.moments_sets)
            compose.onNodeWithText(text(R.string.moments_done)).performScrollTo().performClick()
            waitFor(text(R.string.moments_saved))
            waitFor(bounds("00:00", "00:04"))
            val list = dao.lists(profile).first().single { it.name == name }
            assertEquals(MomentMode.SETS.name, list.mode)
            suspend fun rows() = dao.snapshot(profile, list.id).map { it.entry }
            val one = rows().single()
            assertEquals(before.version, one.version)
            click(R.string.moments_back)
            click(R.string.moments_finish)
            awaitClosed()

            editAt(34_000)
            waitForDescription(range("00:04", "00:34", "00:30"))
            for (s in 34..37) plusSecond(R.string.moments_end, "00:$s")
            waitForDescription(range("00:04", "00:38", "00:34"))
            click(R.string.moments_choose_action)
            waitFor(name)
            compose.onNodeWithText(name).performClick()
            waitFor(text(R.string.moments_saved))
            fixture.await("two saved clips") { rows().size == 2 }
            val two = rows().last()
            assertEquals(before.version, two.version)
            menu(one.id)
            click(R.string.moments_edit)
            plusSecond(R.string.moments_start, "00:00")
            click(R.string.moments_done)
            val shortLabel = bounds("00:01", "00:04")
            waitFor(shortLabel)
            assertEquals(one.id, rows().first().id)
            assertEquals(1_000L, rows().first().startMs)
            assertEquals(two, rows().last())
            compose.onNodeWithTag("moment-actions").performClick()
            click(R.string.moments_reorder)
            val grip = compose.onNodeWithTag("moment-drag-${one.id}")
            val nextGrip = compose.onNodeWithTag("moment-drag-${two.id}")
            val dy = nextGrip.fetchSemanticsNode().boundsInRoot.center.y - grip.fetchSemanticsNode().boundsInRoot.center.y
            grip.performTouchInput {
                down(center)
                moveBy(Offset(0f, dy + 12f))
                up()
            }
            compose.waitUntil(12_000) {
                val moved = compose.onAllNodesWithText(bounds("00:04", "00:38"))
                    .fetchSemanticsNodes().firstOrNull()
                val other = compose.onAllNodesWithText(shortLabel).fetchSemanticsNodes().firstOrNull()
                moved != null && (other == null || moved.boundsInRoot.top < other.boundsInRoot.top)
            }
            assertEquals(listOf(two.id, one.id), rows().map { it.id })
            compose.onNodeWithTag("moment-toggle-order").assertIsEnabled().performClick()
            val unchanged = rows().last()
            menu(two.id)
            click(R.string.moments_edit)
            plusSecond(R.string.moments_end, "00:38")
            click(R.string.moments_done)
            val longLabel = bounds("00:04", "00:39")
            waitFor(longLabel)
            assertEquals(unchanged, rows().last())
            assertEquals(two.id, rows().first().id)
            assertEquals(39_000L, rows().first().endMs)

            compose.onNodeWithTag("moment-play-${two.id}").assertIsEnabled().performClick()
            // Advance Compose until the coroutine has both committed Room and dispatched StartQueue.
            awaitClosed()
            val active = checkNotNull(queue.activeSnapshotOnce())
            assertEquals("moments:${list.id}", active.sourceContextId)
            fixture.rememberSnapshot(LocalId(active.queueSnapshotId))
            val entries = queue.entries(active.queueSnapshotId, 3)
            val long = MomentClip(before.version, 4_000, 39_000).encode()
            val short = MomentClip(before.version, 1_000, 4_000).encode()
            assertEquals(listOf(long, short), entries.map { it.moment })
            val (playing, next) = entries.map { it.queueEntryId }
            assertNotEquals(playing, next)
            fixture.await("reordered 35 s clip") {
                val state = PlaybackRuntimeState.state.value
                state.queueSnapshotId == active.queueSnapshotId && state.queueEntryId == playing &&
                    state.isPlaying && fixture.main {
                        controller.currentMediaItem?.mediaId == playing && controller.isPlaying &&
                            controller.currentPosition > 0 && controller.duration == 35_000L
                    }
            }
            fixture.await("manual wait before second clip", 46_000) {
                val wait = MomentStatus.waiting.value
                wait?.entry == next && wait.deadline == null && fixture.main {
                    controller.currentMediaItem?.mediaId == next && controller.duration == 3_000L &&
                        !controller.playWhenReady && controller.currentPosition == 0L
                }
            }
            fixture.await("first clip finalized") { history().any { it.momentRange == long } }
            val heard = history().single { it.momentRange != null }
            assertEquals("AUTO", heard.momentEnd)
            assertTrue("35 s clip counted ${heard.playedMs} ms", heard.playedMs in 34_000L..35_000L)
            delay(1_000)
            assertEquals(listOf(heard), history().filter { it.momentRange != null })
            assertNull(queue.activeSnapshotOnce()?.activeListeningEventId)
            fixture.main { controller.play() }
            fixture.await("manual Play starts short clip") {
                MomentStatus.waiting.value == null && fixture.main {
                    controller.currentMediaItem?.mediaId == next && controller.isPlaying &&
                        controller.currentPosition > 0 && controller.duration == 3_000L
                }
            }
            fixture.main { controller.pause() }
            compose.onNodeWithTag("moments").performClick()
            waitFor(name)
            compose.onNodeWithText(name).performClick()
            waitFor(longLabel)
            repeat(2) { index ->
                menu(if (index == 0) two.id else one.id)
                click(R.string.moments_delete)
                waitFor(text(R.string.moments_remove, title))
                click(R.string.moments_delete)
                compose.waitUntil(12_000) {
                    val removed = if (index == 0) longLabel else shortLabel
                    compose.onAllNodesWithText(removed).fetchSemanticsNodes().isEmpty()
                }
                waitFor(if (index == 0) shortLabel else text(R.string.moments_empty))
                assertEquals(1 - index, rows().size)
            }
            assertTrue(dao.entry(profile, one.id)?.deleted == true)
            assertTrue(dao.entry(profile, two.id)?.deleted == true)
            click(R.string.moments_back)
            click(R.string.moments_finish)
            awaitClosed()
            val after = loadMomentSource(context, profile, ref, null, 0, null)
            assertEquals(before.version, after.version)
            assertEquals(before.bounds, after.bounds)
            assertEquals(40_000L, db.libraryDao().trackRef(ref)?.rawDurationMs)
            val original = fixture.activate(listOf(0), queueType = "LIBRARY", sourceOrigin = "LIBRARY")
            fixture.owner.dispatch(PlaybackCommand.StartQueue(original))
            fixture.await("restored whole original") {
                fixture.main {
                    controller.currentMediaItem?.mediaId == fixture.entries.single().value &&
                        controller.isPlaying && controller.duration == 40_000L && controller.currentPosition in 50L..3_000L
                }
            }
            assertNull(queue.entries(original.value, 2).single().moment)
            fixture.main { controller.seekTo(39_100) }
            fixture.await("tail outside both ranges") {
                fixture.main { controller.isPlaying && controller.currentPosition > 39_100L }
            }
        } finally {
            try {
                fixture.close()
            } finally {
                dao.lists(profile).first().singleOrNull { it.name == name }?.let { list ->
                    db.useWriterConnection { connection ->
                        connection.usePrepared("DELETE FROM moment_entry WHERE profile=? AND playlistId=?") {
                            it.bindText(1, profile); it.bindText(2, list.id); it.step()
                        }
                        connection.usePrepared("DELETE FROM moment_playlist WHERE profile=? AND id=?") {
                            it.bindText(1, profile); it.bindText(2, list.id); it.step()
                        }
                    }
                }
            }
        }
    }
}
