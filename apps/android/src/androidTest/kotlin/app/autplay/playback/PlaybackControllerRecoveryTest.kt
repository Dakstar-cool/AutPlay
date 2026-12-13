package app.autplay.playback

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.playback.ActiveQueueContextRepository
import app.autplay.playback.presentation.PlaybackConnectionState
import app.autplay.playback.presentation.PlaybackPresentationAdapter
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.SettableFuture
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class PlaybackControllerRecoveryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private class Screen : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
    }

    @Test fun failedBindRecoversWhileServiceContinuesPlaying() = checkRecovery(failures = 1)

    @Test fun visiblePlayerSurvivesSixBindFailures() = checkRecovery(failures = 6)

    @Test fun pendingBindDoesNotBlockThePlayingQueue() = checkRecovery(failures = 1, stalled = true)

    private fun checkRecovery(failures: Int, stalled: Boolean = false): Unit = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture(2)
        val pending = SettableFuture.create<MediaController>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val screen = fixture.main { Screen() }
        var attempts = 0
        try {
            fixture.start(listOf("readable", "readable"))
            val adapter = fixture.main {
                val ui = PlaybackPresentationAdapter(
                    context, screen.lifecycle, ActiveQueueContextRepository.fromDatabase(fixture.database, scope),
                    controllerConnector = { app, token, listener ->
                        attempts++
                        when {
                            attempts > failures -> MediaController.Builder(app, token).setListener(listener).buildAsync()
                            stalled -> pending
                            else -> Futures.immediateFailedFuture<MediaController>(IOException("Test bind failure"))
                        }
                    },
                )
                ui.setSurfaceObserving("full", true)
                screen.lifecycle.currentState = Lifecycle.State.STARTED
                ui
            }
            for (index in fixture.entries.indices) {
                val expected = fixture.entries[index].value
                val timeout = if (failures > 1) 32_000L else 15_000L
                fixture.await("reconnected to entry $index", timeoutMs = timeout) {
                    val ui = adapter.state.value
                    ui.connection == PlaybackConnectionState.Connected && ui.isPlaying &&
                        ui.mediaId == expected && ui.localTrackRefId == fixture.tracks[index]
                }
                val start = adapter.state.value.positionMs
                fixture.await("timeline advances on entry $index") {
                    val ui = adapter.state.value
                    ui.mediaId == expected && ui.positionMs >= start + 1_200
                }
                fixture.main {
                    val player = checkNotNull(fixture.controller)
                    check(attempts == failures + 1 && player.currentMediaItem?.mediaId == expected && player.isPlaying)
                    if (stalled) check(pending.isCancelled)
                    if (index == 0) player.seekTo(player.duration - 600)
                }
            }
        } finally {
            fixture.main { screen.lifecycle.currentState = Lifecycle.State.DESTROYED }
            scope.cancel()
            fixture.close()
        }
    }

    @Test fun stopAndDestroyCancelPendingRetries(): Unit = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val screen = fixture.main { Screen() }
        var attempts = 0
        try {
            val adapter = fixture.main {
                PlaybackPresentationAdapter(
                    context, screen.lifecycle, ActiveQueueContextRepository.fromDatabase(fixture.database, scope),
                    controllerConnector = { _, _, _ ->
                        attempts++
                        if (attempts == 1) throw IllegalStateException("Test bind failure")
                        Futures.immediateFailedFuture<MediaController>(IOException("Test bind failure"))
                    },
                )
            }
            for ((index, stop) in listOf(Lifecycle.State.CREATED, Lifecycle.State.DESTROYED).withIndex()) {
                fixture.main { screen.lifecycle.currentState = Lifecycle.State.STARTED }
                fixture.await("failed connection $index") {
                    fixture.main {
                        attempts == index + 1 && adapter.state.value.connection == PlaybackConnectionState.Disconnected
                    }
                }
                fixture.main { screen.lifecycle.currentState = stop }
                delay(1_200)
                fixture.main { check(attempts == index + 1) }
            }
        } finally {
            fixture.main { screen.lifecycle.currentState = Lifecycle.State.DESTROYED }
            scope.cancel()
            fixture.close()
        }
    }
}
