package app.autplay.playback

import android.content.ComponentName
import android.os.Process
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.MainActivity
import app.autplay.R
import app.autplay.application.importing.ContentUriInspector
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import app.autplay.localizedAppContext
import app.autplay.ui.AppLanguage
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Only on a fresh side-by-side QA install. The host stops the process while stage one is running. */
@UnstableApi
@SdkSuppress(minSdkVersion = 29)
@RunWith(AndroidJUnit4::class)
class WaveSwipeRecoveryDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val stage get() = InstrumentationRegistry.getArguments().getString("waveRecovery")
    private val marker get() = File(context.cacheDir, "wave-recovery.json")
    private val database get() = AutPlayRuntime.database(context)
    private val owner get() = ServicePlaybackSessionOwner(context)

    private fun connect(): MediaController = MediaController.Builder(
        context, SessionToken(context, ComponentName(context, AutPlayPlaybackService::class.java)),
    ).buildAsync().get(8, TimeUnit.SECONDS)

    private suspend fun awaitState(label: String, timeout: Long = 12_000, matches: suspend () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeout
        while (!matches()) {
            check(android.os.SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            delay(40)
        }
    }

    private fun save(result: JSONObject) {
        val tmp = File(context.cacheDir, "wave-recovery.tmp")
        tmp.writeText(result.toString())
        check(tmp.renameTo(marker))
    }

    @Test fun swipeAndHoldUnfinishedListen(): Unit = runBlocking {
        assumeTrue(stage == "seed" && context.packageName == "app.autplay.qa.musicshare")
        check(!marker.exists() && database.queueDao().activeSnapshotOnce() == null)
        applicationNonSecretSettingsStore(context).update(NonSecretSettings(
            onboardingRevision = CURRENT_ONBOARDING_REVISION, pendingPublicId = "wave_fixture",
            appLanguage = AppLanguage.English.storedValue,
        ))
        val library = LibraryVerticalSliceRepository(database)
        val titles = listOf("Copper", "Rain", "Cloud", "Leaves", "Harbor", "North")
        val entries = titles.mapIndexed { index, title ->
            val id = LocalId.random()
            val clip = if (index % 2 == 0) "tone" else "pulsed-tone"
            val uri = "content://${instrumentation.context.packageName}.readable/audio/$index/$clip"
            library.importUri(null, id, LocalId.random(), LocalId.random(), LocalId.random(), title,
                "QA ensemble", ContentUriInspector(context.contentResolver).inspect(uri),
                persistedPermission = true, now = System.currentTimeMillis())
            NewPlaybackQueueEntry(LocalId.random(), id, "WAVE", "LOCAL_THEN_VAULT")
        }
        val snapshot = LocalId.random()
        val wave = PersonalWaveSession.start("GENERAL", genre = "calm")
        PlaybackPersistenceRepository(database).activateQueue(
            snapshot, entries, "USER", wave.queueContext(null), null, "GENERAL", System.currentTimeMillis(),
        )
        ActivityScenario.launch(MainActivity::class.java).use {
            val label = localizedAppContext(context, AppLanguage.English).getString(R.string.nav_library)
            compose.waitUntil("Library navigation", 15_000) {
                compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNodeWithContentDescription(label).performClick()
            owner.dispatch(PlaybackCommand.StartQueue(snapshot))
            val controller = connect()
            try {
                suspend fun playing(index: Int): String {
                    val entry = entries[index].queueEntryId.value
                    val text = hasText(titles[index]) and hasAnyAncestor(hasTestTag("persistent-mini-player"))
                    compose.waitUntil("Mini player on track $index", 12_000) {
                        val state = PlaybackRuntimeState.state.value
                        state.isPlaying && state.queueEntryId == entry && compose.runOnUiThread {
                            controller.currentMediaItem?.mediaId == entry && controller.isPlaying && controller.currentPosition > 300
                        } && compose.onAllNodes(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                    }
                    awaitState("wave occurrence $index") {
                        database.queueDao().activeSnapshotOnce()?.let { row ->
                            row.queueSnapshotId == snapshot.value && row.currentEntryId == entry && row.activeListeningEventId != null
                        } == true
                    }
                    return requireNotNull(database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
                }
                val first = playing(0)
                val mini = compose.onNodeWithTag("persistent-mini-player")
                check(mini.isDisplayed())
                mini.performTouchInput { swipeLeft(startX = width * .8f, endX = width * .2f) }
                val second = playing(1)
                awaitState("swipe in history") { database.historyDao().event(first) != null }
                val event = requireNotNull(database.historyDao().event(first))
                assertEquals(entries[0].trackRefId.value, event.localUserTrackRefId)
                assertEquals("MANUAL_NEXT", event.waveEndReason)
                assertEquals("calm", event.waveActivityId)
                assertEquals(snapshot.value, event.waveSessionId)
                check(first != second)
                awaitState("periodic Room checkpoint", 24_000) {
                    val row = requireNotNull(database.queueDao().activeSnapshotOnce())
                    row.activeListeningEventId == second && row.currentPositionMs >= 2_000 &&
                        (row.activeSessionObservedPlayedMs ?: 0L) >= 1_000
                }
                val row = requireNotNull(database.queueDao().activeSnapshotOnce())
                check(database.historyDao().event(second) == null)
                check(compose.runOnUiThread { controller.isPlaying && controller.currentMediaItem?.mediaId == row.currentEntryId })
                save(JSONObject().put("pid", Process.myPid()).put("first", first).put("second", second)
                    .put("snapshot", snapshot.value).put("entry", row.currentEntryId).put("track", entries[1].trackRefId.value)
                    .put("position", row.currentPositionMs).put("observed", row.activeSessionObservedPlayedMs)
                    .put("swipe", event.waveEndReason).put("pending", true))
                delay(14_000)
                error("The external QA process-stop step was not received")
            } finally {
                compose.runOnUiThread { controller.release() }
                owner.dispatch(PlaybackCommand.Stop)
            }
        }
    }

    @Test fun recoverOnceAndFinish(): Unit = runBlocking {
        assumeTrue(stage == "restore" && context.packageName == "app.autplay.qa.musicshare")
        val saved = JSONObject(marker.readText())
        check(saved.getBoolean("pending") && saved.getInt("pid") != Process.myPid())
        val first = saved.getString("first")
        val second = saved.getString("second")
        val entry = saved.getString("entry")
        val snapshot = saved.getString("snapshot")
        val previous = requireNotNull(database.queueDao().activeSnapshotOnce())
        assertEquals(snapshot, previous.queueSnapshotId)
        assertEquals(entry, previous.currentEntryId)
        assertEquals(second, previous.activeListeningEventId)
        check(previous.currentPositionMs >= saved.getLong("position") && database.historyDao().event(second) == null)
        val controller = connect()
        try {
            awaitState("same paused occurrence") {
                compose.runOnUiThread { controller.currentMediaItem?.mediaId == entry &&
                    !controller.playWhenReady && controller.currentPosition >= previous.currentPositionMs - 100 }
            }
            owner.dispatch(PlaybackCommand.Resume)
            awaitState("playback after process loss") {
                compose.runOnUiThread { controller.isPlaying && controller.currentMediaItem?.mediaId == entry &&
                    controller.currentPosition >= previous.currentPositionMs + 1_200 }
            }
            assertEquals(second, database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
            owner.dispatch(PlaybackCommand.Stop)
            awaitState("one final event") { database.historyDao().event(second) != null }
            val finished = requireNotNull(database.historyDao().event(second))
            assertEquals(saved.getString("track"), finished.localUserTrackRefId)
            assertEquals("EXIT", finished.waveEndReason)
            assertEquals(snapshot, finished.waveSessionId)
            check(finished.playedMs >= saved.getLong("observed"))
            val rows = database.historyDao().activityListens("legacy-unscoped", 0L, System.currentTimeMillis(), "calm")
                .filter { it.sessionId == snapshot }
            assertEquals(2, rows.size)
            assertEquals(mapOf(first to "MANUAL_NEXT", second to "EXIT"), rows.associate { it.eventId to it.reason })
            save(saved.put("pending", false).put("final", finished.waveEndReason).put("rows", rows.size)
                .put("restored", previous.currentPositionMs).put("played", finished.playedMs).put("newProcess", true))
        } finally {
            compose.runOnUiThread { controller.release() }
        }
    }
}
