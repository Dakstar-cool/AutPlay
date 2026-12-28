package app.autplay.playback

import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.voice.VoiceIntent
import app.autplay.application.voice.VoiceParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Final text exercises the service boundary independently of AAudio, model loading and permission UI. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class VoicePlaybackServiceTest {
    @Test fun oneShotControlsReachOrdinaryMedia3AndRejectStaleEntry() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture(3)
        try {
            fixture.start(listOf("readable", "readable", "readable"))
            fixture.await("first entry playing") { PlaybackRuntimeState.state.value.isPlaying }
            val state = PlaybackRuntimeState.state.value
            val target = VoiceTarget(null,
                ActiveQueueContext.Loaded(requireNotNull(state.queueSnapshotId), state.queueEntryId, "USER"),
                state.localUserTrackRefId, PlaybackRuntimeState.selection.get())
            suspend fun send(text: String, valid: Boolean = true) = withContext(Dispatchers.Main) {
                val command = (VoiceParser.parse(text) as VoiceIntent.Transport).playbackCommand()
                PendingPlayback.send(fixture.owner, PendingPlayback(target, command) { valid })
            }
            assertTrue(send("Пауза"))
            assertTrue(send("Пауза"))
            fixture.await("controller paused") { fixture.main { fixture.controller?.playWhenReady == false } }
            assertFalse(send("Продолжи", valid = false))
            assertTrue(send("Повтори один раз"))
            assertEquals("ONCE", PlaybackRuntimeState.state.value.repeatMode)
            assertTrue(send("Выключи повтор"))
            assertTrue(send("Продолжить"))
            fixture.await("resumed") { PlaybackRuntimeState.state.value.isPlaying }
            assertTrue(send("Следующий"))
            assertEquals(fixture.entries[1].value, PlaybackRuntimeState.state.value.queueEntryId)
            assertFalse(send("Следующий"))
            assertEquals(fixture.entries[1].value, PlaybackRuntimeState.state.value.queueEntryId)
        } finally {
            fixture.close()
        }
    }
}
