package app.autplay.ui.playlist

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.room3.useWriterConnection
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.ui.AutPlayTheme
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class MomentScreenDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    private fun awaitText(value: String) {
        compose.waitUntil(12_000) {
            compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun button(id: Int) = compose.onNodeWithText(text(id)).assertIsEnabled()

    @Test fun recentSelectionSurvivesReopeningAndEditsKeepTheSameEntry() {
        // This surface uses the application singleton. Never seed the normal QA or owner database.
        assumeTrue(context.packageName == "app.autplay.qa.moments119")
        val db = AutPlayRuntime.database(context)
        val dao = db.momentDao()
        val profile = "legacy-unscoped"
        val ref = UUID.randomUUID().toString()
        val name = "F01-" + ref.take(8)
        val title = "Silent WAV"
        val uri = "content://${instrumentation.context.packageName}.readable/audio/1"
        val track = UserTrackRefEntity(ref, null, null, null, "UNRESOLVED", title, "Fixture", null, 40_000,
            null, "LOCAL_ONLY", null, 0, 1, 1, null)
        val originalRange = text(R.string.moments_range, "00:05", "00:35", "00:30")
        val editedRange = text(R.string.moments_range, "00:06", "00:35", "00:29")
        val plusSecond = text(R.string.moments_fine, text(R.string.moments_start, "00:05"), "+1")
        try {
            runBlocking {
                db.libraryDao().upsertTrackRef(track)
                db.localAudioDao().upsertState(LocalAudioStateEntity(UUID.randomUUID().toString(), ref, null,
                    null, uri, false, null, null, null, null, "pcm_s16le", "wav", 128_000, 8_000, 1,
                    40_000, "AVAILABLE", "USER_IMPORT", 640_044, null, null, 1, 1))
            }
            val player = PlaybackPresentationState(localTrackRefId = ref, positionMs = 35_000, durationMs = 40_000)
            compose.setContent {
                AutPlayTheme {
                    Column {
                        MomentButton(player)
                        MomentButton()
                    }
                }
            }
            compose.onNodeWithTag("save-moment").performClick()
            awaitText(originalRange)
            compose.onNodeWithContentDescription(text(R.string.moments_cut)).assertExists()
            compose.waitUntil(30_000) {
                compose.onAllNodesWithText(text(R.string.moments_analyzing)).fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText(text(R.string.moments_wave_error)).assertDoesNotExist()
            compose.onNodeWithContentDescription(plusSecond).performScrollTo().performClick()
            awaitText(editedRange)
            button(R.string.moments_last).performScrollTo().performClick()
            awaitText(originalRange)
            button(R.string.moments_choose).performScrollTo().performClick()
            button(R.string.moments_new_list).performClick()
            compose.onNode(hasSetTextAction()).performTextInput(name)
            button(R.string.moments_sets).performScrollTo().performClick()
            button(R.string.moments_done).performScrollTo().performClick()
            awaitText(text(R.string.moments_saved))
            awaitText(originalRange)
            val list = runBlocking { dao.lists(profile).first().single { it.name == name } }
            assertEquals("SETS", list.mode)
            val first = runBlocking { dao.snapshot(profile, list.id).single().entry }
            assertEquals(5_000L, first.startMs)
            assertEquals(35_000L, first.endMs)
            assertTrue(first.version.startsWith("sha256:"))

            button(R.string.moments_back).performClick()
            button(R.string.moments_finish).performClick()
            compose.onNodeWithTag("moments").performClick()
            awaitText(name)
            compose.onNodeWithText(name).performClick()
            awaitText(originalRange)
            button(R.string.moments_edit).performClick()
            awaitText(text(R.string.moments_start, "00:05"))
            compose.onNodeWithContentDescription(plusSecond).performScrollTo().performClick()
            button(R.string.moments_done).performScrollTo().performClick()
            awaitText(text(R.string.moments_saved))
            awaitText(editedRange)
            val edited = runBlocking { dao.snapshot(profile, list.id).single().entry }
            assertEquals(first.id, edited.id)
            assertEquals(first.version, edited.version)
            assertEquals(6_000L, edited.startMs)
            assertEquals(35_000L, edited.endMs)

            button(R.string.moments_delete).performClick()
            awaitText(text(R.string.moments_remove, title))
            button(R.string.moments_delete).performClick()
            awaitText(text(R.string.moments_empty))
            runBlocking {
                assertTrue(dao.snapshot(profile, list.id).isEmpty())
                assertTrue(checkNotNull(dao.entry(profile, first.id)).deleted)
                assertEquals(track, db.libraryDao().trackRef(ref))
            }
        } finally {
            runBlocking {
                db.useWriterConnection { connection ->
                    for ((sql, key) in listOf(
                        "DELETE FROM moment_entry WHERE trackKey = ?" to ref,
                        "DELETE FROM moment_playlist WHERE name = ?" to name,
                        "DELETE FROM local_audio_state WHERE local_user_track_ref_id = ?" to ref,
                        "DELETE FROM user_track_ref WHERE local_user_track_ref_id = ?" to ref,
                    )) {
                        connection.usePrepared(sql) {
                            it.bindText(1, key)
                            it.step()
                        }
                    }
                }
            }
        }
    }
}
