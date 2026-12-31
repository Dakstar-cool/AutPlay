@file:Suppress("UnsafeOptInUsageError")

package app.autplay.ui.playlist

import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.library.MomentRepository
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.LocalId
import app.autplay.playback.*
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.ui.AutPlayAppearance
import app.autplay.ui.AutPlayTheme
import app.autplay.ui.AutPlayThemeMode
import app.autplay.ui.LocalSystemAnimationsEnabled
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Only an in-memory Room database, fixture audio, local flows and a recording command sink. */
class MomentScreenDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val db = Room.inMemoryDatabaseBuilder<AutPlayDatabase>(context).setDriver(BundledSQLiteDriver()).build()
    private val repo = MomentRepository(db, "legacy-unscoped")
    private val ref = LocalId.random().value
    private val name = "Morning"
    private val title = "Silent WAV"
    private val track = UserTrackRefEntity(ref, null, null, null, "UNRESOLVED", title, "Fixture", null, 40_000,
        null, "LOCAL_ONLY", null, 0, 1, 1, null)
    private val preview = MutableStateFlow<MomentStatus.Preview?>(null)
    private val playback = MutableStateFlow(PlaybackUiState())
    private val commands = mutableListOf<PlaybackCommand>()
    private val visible = mutableStateOf(true)
    private var loads = 0

    @After fun close() {
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        db.close()
    }

    private fun render(withWave: Boolean = true, large: Boolean = false, sourceTitle: String = title) {
        runBlocking { db.libraryDao().upsertTrackRef(track) }
        val uri = Uri.parse("content://${instrumentation.context.packageName}.readable/audio/1")
        val audio = ResolvedPlaybackSource(LocalId(ref), uri, SelectedAudioSource.LOCAL_URI)
        val session = MomentSession(repo, object : PlaybackSessionOwner {
            override suspend fun dispatch(command: PlaybackCommand) { commands += command }
        }, load = { edit ->
            loads++
            check(edit.ref == ref)
            val version = checkNotNull(audio.momentVersion(context, repo.profile))
            MomentSource(ref, version, PlaybackWindow(0, 40_000, 40_000), edit.position, audio, sourceTitle, "Fixture")
        }, waveform = { if (withWave) momentWaveform(context, it) else null },
            artwork = { null }, playback = playback, preview = preview, failed = MutableStateFlow(null))
        val player = PlaybackPresentationState(localTrackRefId = ref, positionMs = 35_000, durationMs = 40_000)
        compose.setContent {
            if (visible.value) AutPlayTheme(
                appearance = AutPlayAppearance(if (large) AutPlayThemeMode.Light else AutPlayThemeMode.Dark),
                interfaceAnimationsEnabled = !large,
            ) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, if (large) 2f else 1f)) {
                    Column {
                        MomentButton(player, session)
                        MomentButton(session = session)
                    }
                }
            }
        }
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)
    private fun awaitText(value: String) {
        compose.waitUntil(15_000) { compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun button(id: Int) = compose.onNodeWithText(text(id)).assertIsEnabled()
    private fun press(id: Int) {
        awaitText(text(id))
        button(id).performClick()
    }
    private fun awaitRange(value: String) {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithContentDescription(value).fetchSemanticsNodes().isNotEmpty()
        }
    }
    private fun range(start: String, end: String, length: String) = text(R.string.moments_range, start, end, length)
    private fun bounds(start: String, end: String) = text(R.string.moments_bounds, start, end)
    private fun nudge(label: Int, time: String) {
        val edge = text(label, time)
        compose.onNodeWithContentDescription(text(R.string.moments_fine, edge, "+1"))
            .performScrollTo().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
    }
    private fun assertNoStepSelector() {
        compose.onNodeWithTag("moment-step-100").assertDoesNotExist()
        compose.onNodeWithTag("moment-step-1000").assertDoesNotExist()
    }
    private fun menu(id: String) = compose.onNodeWithTag("moment-menu-$id").assertIsEnabled().performClick()

    @Test fun recentSelectionSurvivesReopeningAndEditsKeepTheSameEntry() {
        render()
        compose.onNodeWithTag("save-moment").performClick()
        val original = range("00:05", "00:35", "00:30")
        awaitRange(original)
        compose.onNodeWithContentDescription(original)
            .assertIsDisplayed()
        val preview = compose.onNodeWithTag("moment-preview").assertHeightIsAtLeast(48.dp)
        val wave = compose.onNodeWithTag("moment-wave")
        val submit = compose.onNodeWithTag("moment-submit").assertHeightIsAtLeast(48.dp)
        assertTrue(preview.fetchSemanticsNode().boundsInRoot.bottom <= wave.fetchSemanticsNode().boundsInRoot.top)
        assertTrue(wave.fetchSemanticsNode().boundsInRoot.bottom <= submit.fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithContentDescription(text(R.string.moments_cut)).assertExists()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithText(text(R.string.moments_analyzing)).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText(text(R.string.moments_wave_error)).assertDoesNotExist()
        nudge(R.string.moments_start, "00:05")
        awaitRange(range("00:06", "00:35", "00:29"))
        button(R.string.moments_last).performScrollTo().performClick()
        awaitRange(original)
        nudge(R.string.moments_start, "00:05")
        nudge(R.string.moments_end, "00:35")
        val edited = range("00:06", "00:36", "00:30")
        awaitRange(edited)
        press(R.string.moments_choose_action)
        press(R.string.moments_back)
        awaitRange(edited)
        press(R.string.moments_choose_action)
        press(R.string.moments_new_list)
        compose.onNode(hasSetTextAction()).performTextInput("Discard")
        press(R.string.moments_back)
        press(R.string.moments_back)
        awaitRange(edited)
        assertNoStepSelector()
        assertEquals(1, loads)
        assertTrue(runBlocking { repo.playlists.first().isEmpty() })

        press(R.string.moments_choose_action)
        press(R.string.moments_new_list)
        compose.onNode(hasSetTextAction()).performTextInput(name)
        button(R.string.moments_sets).performScrollTo().performClick()
        awaitText(text(R.string.moments_manual_hint))
        button(R.string.moments_done).performScrollTo().performClick()
        awaitText(text(R.string.moments_saved))
        awaitText(name)
        val list = runBlocking { repo.playlists.first().single() }
        assertEquals("SETS", list.mode)
        fun entries() = runBlocking { repo.dao.snapshot(repo.profile, list.id).map { it.entry } }
        val first = entries().single()
        assertEquals(6_000L, first.startMs)
        assertEquals(36_000L, first.endMs)
        assertTrue(first.version.startsWith("sha256:"))
        press(R.string.moments_back)
        press(R.string.moments_finish)
        compose.onNodeWithTag("save-moment").performClick()
        awaitRange(original)
        press(R.string.moments_choose_action)
        awaitText(name)
        compose.onNodeWithText(name).performClick()
        awaitText(text(R.string.moments_saved))
        val second = entries().last()
        assertNotEquals(first.id, second.id)
        compose.onNodeWithTag("moment-actions").performClick()
        press(R.string.moments_reorder)
        val grip = compose.onNodeWithTag("moment-drag-${second.id}")
        val up = grip.fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        assertEquals(text(R.string.moments_move_up), up.label)
        compose.runOnIdle { assertTrue(up.action()) }
        compose.waitUntil(12_000) { entries().first().id == second.id }
        val unchanged = entries().last()
        compose.onNodeWithTag("moment-toggle-order").assertIsEnabled().performClick()
        press(R.string.moments_back)
        press(R.string.moments_finish)

        compose.onNodeWithTag("moments").performClick()
        awaitText(name)
        awaitText(context.resources.getQuantityString(R.plurals.moments_count, 2, 2) + " · 01:00")
        compose.onNodeWithText(name).performClick()
        awaitText(bounds("00:05", "00:35"))
        menu(second.id)
        press(R.string.moments_edit)
        awaitRange(original)
        nudge(R.string.moments_start, "00:05")
        press(R.string.moments_done)
        awaitText(text(R.string.moments_saved))
        awaitText(bounds("00:06", "00:35"))
        assertEquals(unchanged, entries().last())
        val changed = entries().first()
        assertEquals(second.id, changed.id)
        assertEquals(second.version, changed.version)
        assertEquals(6_000L, changed.startMs)
        assertEquals(35_000L, changed.endMs)
        menu(second.id)
        press(R.string.moments_delete)
        awaitText(text(R.string.moments_remove, title))
        assertEquals(2, entries().size)
        press(R.string.moments_delete)
        compose.waitUntil(12_000) { entries().size == 1 }
        assertEquals(unchanged, entries().single())
        runBlocking {
            assertTrue(checkNotNull(repo.dao.entry(repo.profile, second.id)).deleted)
            assertEquals(track, db.libraryDao().trackRef(ref))
        }
    }

    @Test fun independentEdgesAndOptionalTitleSurviveBackRenameAndClear() {
        render(withWave = false)
        compose.onNodeWithTag("save-moment").performClick()
        awaitRange(range("00:05", "00:35", "00:30"))
        compose.onNodeWithText("Fixture").assertTextEquals("Fixture", title)
        val field = compose.onNodeWithTag("moment-title")
        field.performTextReplacement("First chorus")
        field.performImeAction()
        assertNoStepSelector()
        fun tap(tag: String) = compose.onNodeWithTag(tag).performScrollTo()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        tap("moment-start-minus")
        awaitRange(range("00:04", "00:35", "00:31"))
        tap("moment-end-plus")
        awaitRange(range("00:04", "00:36", "00:32"))
        tap("moment-start-plus")
        awaitRange(range("00:05", "00:36", "00:31"))
        tap("moment-end-minus")
        awaitRange(range("00:05", "00:35", "00:30"))
        tap("moment-start-plus")
        tap("moment-end-minus")
        val edited = range("00:06", "00:34", "00:28")
        awaitRange(edited)
        press(R.string.moments_choose_action)
        press(R.string.moments_back)
        awaitRange(edited)
        field.assertTextContains("First chorus")
        assertNoStepSelector()
        press(R.string.moments_choose_action)
        press(R.string.moments_new_list)
        compose.onNode(hasSetTextAction()).performTextInput(name)
        button(R.string.moments_done).performScrollTo().performClick()
        awaitText(text(R.string.moments_saved))
        val id = runBlocking { repo.playlists.first().single().id }
        fun saved() = runBlocking { repo.dao.snapshot(repo.profile, id).single().entry }
        val original = saved()
        assertEquals("First chorus", original.title)
        for (next in listOf("Reprise", "")) {
            menu(original.id)
            press(R.string.moments_edit)
            awaitRange(edited)
            assertNoStepSelector()
            field.assertTextContains(checkNotNull(saved().title)).performTextReplacement(next)
            field.performImeAction()
            press(R.string.moments_done)
            awaitText(text(R.string.moments_saved))
            val current = saved()
            assertEquals(original.id, current.id)
            assertEquals(next.takeIf { it.isNotBlank() }, current.title)
            assertEquals(6_000L, current.startMs)
            assertEquals(34_000L, current.endMs)
        }
    }

    @Test fun orderModeDragsOnlyFromHandleAndKeepsPlaybackAndRemovalSeparate() {
        render(withWave = false)
        val clip = MomentClip("sha256:" + "1".repeat(64), 1_000, 4_000)
        val clips = runBlocking {
            val id = repo.configure(null, name, MomentMode.CONTINUOUS, 60)
            List(3) { repo.save(id, ref, clip.copy(startMs = 1_000L + it * 1_000L)) }
        }
        fun entries() = runBlocking { repo.dao.snapshot(repo.profile, clips.first().playlistId).map { it.entry } }
        compose.onNodeWithTag("moments").performClick()
        awaitText(name)
        compose.onNodeWithText(name).performClick()
        awaitText(bounds("00:01", "00:04"))
        val first = clips.first().id
        compose.onNodeWithText(text(R.string.moments_loading_list)).assertDoesNotExist()
        compose.onNodeWithTag("moment-entries").assertIsDisplayed()
        compose.onNodeWithTag("moment-play-$first").assertTextContains(bounds("00:01", "00:04"))
        val grip = compose.onNodeWithTag("moment-drag-$first")
        grip.assertDoesNotExist()
        compose.onNodeWithTag("moment-actions").performClick()
        press(R.string.moments_reorder)
        grip.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        val remove = compose.onNodeWithTag("moment-remove-$first")
        remove.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        val handle = grip.fetchSemanticsNode()
        assertTrue(handle.boundsInRoot.right <= remove.fetchSemanticsNode().boundsInRoot.left)
        assertEquals(text(R.string.moments_move_down), handle.config[SemanticsActions.CustomActions].single().label)
        val last = compose.onNodeWithTag("moment-drag-${clips.last().id}").fetchSemanticsNode()
        val dy = last.boundsInRoot.center.y - handle.boundsInRoot.center.y + 12f
        grip.performTouchInput {
            down(center)
            moveBy(Offset(0f, dy))
            moveBy(Offset(0f, -dy))
            up()
        }
        assertEquals(clips, entries())
        grip.performTouchInput {
            down(center)
            moveBy(Offset(0f, dy))
            up()
        }
        compose.waitUntil(12_000) { entries().last().id == first }
        assertEquals(listOf(1, 2, 0).map { clips[it].id }, entries().map { it.id })
        assertTrue(commands.isEmpty())
        compose.onNodeWithText(text(R.string.moments_remove, title)).assertDoesNotExist()
        press(R.string.moments_back)
        grip.assertDoesNotExist()
        compose.onNodeWithTag("moment-menu-$first").assertIsEnabled()
    }

    @Test fun largeTextAndStaticFallbackKeepControlsAndActualPreviewPosition() {
        val filename = "Long_title_without_spaces_".repeat(5) + ".mp3"
        render(withWave = false, large = true, sourceTitle = filename)
        compose.onNodeWithTag("moments").performClick()
        awaitText(text(R.string.moments_first))
        press(R.string.moments_finish)
        compose.onNodeWithTag("save-moment").performClick()
        awaitText(text(R.string.moments_wave_error))
        compose.onNodeWithText("Fixture").assertTextEquals("Fixture", filename)
        compose.onNodeWithText(filename, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action ->
                val layouts = mutableListOf<TextLayoutResult>()
                assertTrue(action(layouts))
                assertEquals(1, layouts.single().lineCount)
                assertTrue(layouts.single().isLineEllipsized(0))
            }
        compose.onNodeWithContentDescription(text(R.string.moments_cut)).assertExists()
        nudge(R.string.moments_end, "00:35")
        button(R.string.moments_last).performScrollTo().assertIsEnabled()
        button(R.string.moments_choose_action).assertIsDisplayed()
        compose.onNodeWithTag("moment-preview").performScrollTo().assertIsDisplayed().performClick()
        awaitText(text(R.string.moments_preview_loading))
        val command = checkNotNull(preview.value)
        command.sample(700)
        awaitText(text(R.string.moments_preview_position, "00:05.7"))
        compose.onNodeWithTag("moment-preview").performScrollTo().performClick()
        assertNull(preview.value)
        compose.onNodeWithTag("moment-preview").performScrollTo().performClick()
        val second = checkNotNull(preview.value)
        command.sample(1_000)
        assertNull(second.position.value)
        press(R.string.moments_choose_action)
        assertNull(preview.value)
        assertEquals(listOf(PlaybackCommand.ObserveOnline, PlaybackCommand.ObserveOnline), commands)
        press(R.string.moments_back)
        awaitRange(range("00:05", "00:36", "00:31"))
    }

    @Test fun confirmingRemovalCannotDeleteAnEditReceivedWhileTheDialogIsOpen() {
        render(withWave = false)
        val clip = MomentClip("sha256:" + "1".repeat(64), 1_000, 4_000)
        val old = runBlocking { repo.createWithEntry(name, MomentMode.CONTINUOUS, 60, ref, clip) }
        compose.onNodeWithTag("moments").performClick()
        awaitText(name)
        compose.onNodeWithText(name).performClick()
        awaitText(bounds("00:01", "00:04"))
        menu(old.id)
        press(R.string.moments_delete)
        awaitText(text(R.string.moments_remove, title))
        val latest = runBlocking { repo.save(old.playlistId, ref, clip.copy(startMs = 2_000), old) }
        awaitText(bounds("00:02", "00:04"))
        press(R.string.moments_delete)
        awaitText(text(R.string.moments_error))
        assertEquals(latest, runBlocking { repo.dao.entry(repo.profile, old.id) })
    }

    @Test fun intervalValidationRowPlaybackAndUnavailableSource() {
        render(withWave = false)
        val version = "sha256:" + "1".repeat(64)
        val clip = MomentClip(version, 1_000, 4_000)
        val first = runBlocking { repo.createWithEntry(name, MomentMode.INTERVAL, 1, ref, clip) }
        val other = runBlocking { repo.save(first.playlistId, ref, clip.copy(startMs = 2_000)) }
        compose.onNodeWithTag("moments").performClick()
        awaitText(name)
        compose.onNodeWithText(name).performClick()
        awaitText(bounds("00:02", "00:04"))
        compose.onNodeWithTag("moment-actions").performClick()
        press(R.string.moments_mode_action)
        awaitText(text(R.string.moments_interval_hint))
        val seconds = compose.onAllNodes(hasSetTextAction())[1]
        for (invalid in listOf("0", "3601")) {
            seconds.performTextReplacement(invalid)
            compose.onNodeWithText(text(R.string.moments_done)).assertIsNotEnabled()
        }
        seconds.performTextReplacement("3600")
        button(R.string.moments_done).performScrollTo().performClick()
        awaitText(bounds("00:02", "00:04"))
        compose.onNodeWithTag("moment-play-${other.id}").performClick()
        compose.waitUntil(12_000) { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        val active = runBlocking { checkNotNull(db.queueDao().activeSnapshotOnce()) }
        assertEquals(PlaybackCommand.StartQueue(LocalId(active.queueSnapshotId)), commands.single())
        playback.value = PlaybackUiState(queueSnapshotId = active.queueSnapshotId,
            queueEntryId = active.currentEntryId, isPlaying = true)
        compose.onNodeWithTag("moments").performClick()
        awaitText(name)
        compose.onNodeWithText(name).performClick()
        awaitText(text(R.string.moments_now_playing))
        compose.onNodeWithTag("moment-play-${other.id}").assertTextContains(text(R.string.moments_now_playing))
        playback.value = playback.value.copy(isPlaying = false, unavailableReason = "MOMENT_UNAVAILABLE")
        awaitText(text(R.string.moments_unavailable))
        compose.onNodeWithTag("moment-play-${other.id}").assertTextContains(text(R.string.moments_unavailable))
        compose.onNodeWithText(text(R.string.moments_now_playing)).assertDoesNotExist()
        menu(other.id)
        press(R.string.moments_edit)
        awaitText(text(R.string.moments_replace_range))
        compose.onNodeWithTag("moment-submit").assertIsNotEnabled()
        press(R.string.moments_back)
        awaitText(bounds("00:01", "00:04"))
        runBlocking { db.libraryDao().upsertTrackRef(track.copy(deletedAtMs = 2)) }
        awaitText(text(R.string.moments_missing))
        compose.onNodeWithTag("moment-play-${first.id}").assertIsNotEnabled()
        menu(first.id)
        compose.onNodeWithText(text(R.string.moments_edit)).assertIsNotEnabled()
    }

    @Test fun manualWaitAndCancelableCountdownWithSystemMotionOff() {
        val state = mutableStateOf(MomentTransitions.Wait("next", null))
        var canceled = 0
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides false) {
                    MomentRest(state.value) { canceled++ }
                }
            }
        }
        awaitText(text(R.string.moments_next_ready))
        state.value = MomentTransitions.Wait("next", SystemClock.elapsedRealtime() + 60_000L)
        button(R.string.moments_cancel_rest).assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, canceled)
    }
}
