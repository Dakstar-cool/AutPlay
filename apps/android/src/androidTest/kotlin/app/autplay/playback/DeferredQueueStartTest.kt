package app.autplay.playback

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

@UnstableApi
class DeferredQueueStartTest {
    @org.junit.Before fun silenceTestPlayer() { AutPlayPlaybackService.qaSilentOutput = true }
    @org.junit.After fun restoreTestPlayer() { AutPlayPlaybackService.qaSilentOutput = false }

    @Test fun missingServiceRejectsStartAndPrepareAndClearsPendingMarker() = runBlocking {
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getApplicationContext(): Context = this
            override fun startService(service: Intent): ComponentName? = null
        }
        val owner = ServicePlaybackSessionOwner(context)
        val id = LocalId.random()
        for (command in listOf(PlaybackCommand.StartQueue(id), PlaybackCommand.PrepareQueue(id))) {
            val failure = runCatching { owner.dispatch(command) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertNull(PlaybackQueueLaunch.pending.get())
        }
    }

    private enum class Interruption { SERVICE, CONTROLLER, SIGN_OUT }

    @Test fun servicePauseDuringRestoreKeepsShortQueue() = exercise(2, Interruption.SERVICE)
    @Test fun controllerPauseDuringRestoreKeepsLargeQueue() = exercise(7_009, Interruption.CONTROLLER)
    @Test fun signOutDuringLocalRestoreRevokesStart() = exercise(2, Interruption.SIGN_OUT)

    private fun exercise(size: Int, interruption: Interruption) = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val release = CompletableDeferred<Unit>()
        try {
            fixture.start(listOf("readable", "readable"))
            fixture.await("initial queue playing") { fixture.main { fixture.controller!!.isPlaying } }
            val snapshot = LocalId.random()
            val entries = List(size) { index ->
                NewPlaybackQueueEntry(LocalId.random(), LocalId(fixture.tracks[index % 2]), "LIBRARY", "LOCAL_THEN_VAULT")
            }
            val selected = entries[size / 2].queueEntryId
            fixture.rememberSnapshot(snapshot)
            PlaybackPersistenceRepository(fixture.database).activateQueue(
                snapshot, entries, "LIBRARY", null, null, "GENERAL", System.currentTimeMillis(),
                startEntryId = selected, startsFromFavorites = true,
            )
            // Hold the real service at its shutdown checkpoint without blocking the main looper.
            PlaybackShutdownPersistence.enqueue(Job().apply { complete() }) { release.await() }
            fixture.owner.dispatch(PlaybackCommand.StartQueue(snapshot))
            fixture.await("start delivered") { PlaybackQueueLaunch.pending.get() == null }
            val initial = queueAutoplay.lastPause
            when (interruption) {
                Interruption.CONTROLLER -> fixture.main { fixture.controller!!.pause() }
                Interruption.SERVICE -> fixture.owner.dispatch(PlaybackCommand.Pause)
                Interruption.SIGN_OUT -> {
                    val context = InstrumentationRegistry.getInstrumentation().targetContext
                    applicationNonSecretSettingsStore(context).mutate { it.copy(accountSignedOut = true) }
                }
            }
            fixture.await("pause accepted") {
                queueAutoplay.lastPause != initial && fixture.main { !fixture.controller!!.playWhenReady }
            }
            val starts = AtomicInteger()
            fixture.main {
                fixture.controller!!.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying) starts.incrementAndGet()
                    }
                })
            }
            release.complete(Unit)
            fixture.await("selected item restored", timeoutMs = 30_000) {
                fixture.main {
                    val player = fixture.controller!!
                    player.currentMediaItem?.mediaId == selected.value && player.mediaItemCount == size &&
                        player.playbackState == Player.STATE_READY
                }
            }
            assertFalse(fixture.main { fixture.controller!!.playWhenReady })
            assertEquals(0, starts.get())
            if (interruption == Interruption.SIGN_OUT) return@runBlocking
            fixture.main { fixture.controller!!.play() }
            fixture.await("one explicit resume") {
                fixture.main { fixture.controller!!.isPlaying && fixture.controller!!.currentPosition >= 500 }
            }
            assertEquals(selected.value, fixture.main { fixture.controller!!.currentMediaItem?.mediaId })
            assertEquals(1, starts.get())
        } finally {
            release.complete(Unit)
            fixture.close()
        }
    }
}
