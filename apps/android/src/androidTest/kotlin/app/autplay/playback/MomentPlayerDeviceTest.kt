package app.autplay.playback

import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.room3.useWriterConnection
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.MomentRepository
import app.autplay.application.voice.PlayerVolume
import app.autplay.domain.LocalId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only a disposable application may replace the active queue and profile. Audio output is silence. */
@UnstableApi
class MomentPlayerDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun previewInheritsMuteBeforePrepareAndFollowsAppliedVolume() = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            // No media, service, queue or device volume changes. Exercise real Media3 callbacks.
            val player = ExoPlayer.Builder(context).build()
            try {
                val level = PlayerVolume(percent = 40)
                player.volume = level.copy(muted = true).gain(ducked = false)
                player.withMomentPreview(ExoPlayer.Builder(context).build()) { preview ->
                    assertEquals(0f, preview.volume, 0f)
                    player.volume = level.gain(ducked = false)
                    assertEquals(0.4f, preview.volume, 0f)
                    player.volume = level.gain(ducked = true)
                    assertEquals(0.1f, preview.volume, 0f)
                    player.volume = 0f
                    assertEquals(0f, preview.volume, 0f)
                }
                player.volume = 0.35f
                player.withMomentPreview(ExoPlayer.Builder(context).build()) { preview ->
                    assertEquals(0.35f, preview.volume, 0f)
                }
            } finally {
                player.release()
            }
        }
    }

    private class Session(
        val fixture: PlaybackServiceLifecycleTest.Fixture,
        val repo: MomentRepository,
        val id: String,
        val source: MomentSource,
    ) {
        val first = MomentClip(source.version, 5_000, 6_800)
        val second = MomentClip(source.version, 16_000, 20_000)
        lateinit var next: String

        suspend fun start(clip: MomentClip = first, pair: Boolean = true) {
            repo.save(id, source.ref, clip)
            if (pair) repo.save(id, source.ref, second)
            repo.play(repo.dao.snapshot(repo.profile, id).first(), fixture.owner)
            // restoreActive() also finalizes orphaned sessions. Only the service knows
            // the live departing event, so observe the new snapshot through read-only queries.
            val dao = fixture.database.queueDao()
            val snapshot = checkNotNull(dao.activeSnapshotOnce())
            fixture.rememberSnapshot(LocalId(snapshot.queueSnapshotId))
            val entries = dao.entries(snapshot.queueSnapshotId, 2)
            assertEquals(if (pair) 2 else 1, entries.size)
            next = entries.last().queueEntryId
            if (clip.version != source.version) return
            fixture.await("first clipped item") {
                fixture.main {
                    val current = checkNotNull(fixture.controller)
                    current.currentMediaItem?.mediaId == entries.first().queueEntryId &&
                        current.isPlaying && current.duration == clip.endMs - clip.startMs
                }
            }
        }

        suspend fun awaitRest() {
            fixture.await("prepared second item at rest") {
                MomentStatus.waiting.value?.entry == next && fixture.main {
                    checkNotNull(fixture.controller).run {
                        currentMediaItem?.mediaId == next && !playWhenReady && currentPosition == 0L &&
                            duration == second.endMs - second.startMs && playbackState == Player.STATE_READY
                    }
                }
            }
        }

        suspend fun awaitNext() {
            fixture.await("second clipped item playing") {
                MomentStatus.waiting.value == null && fixture.main {
                    checkNotNull(fixture.controller).run {
                        currentMediaItem?.mediaId == next && isPlaying && currentPosition > 0 &&
                            duration == second.endMs - second.startMs
                    }
                }
            }
        }
    }

    private fun session(mode: MomentMode, vault: Boolean = false, test: suspend Session.() -> Unit) = runBlocking {
        assumeTrue(context.packageName == "app.autplay.qa.moments119")
        val fixture = PlaybackServiceLifecycleTest.Fixture(entryCount = 1)
        val profile = if (vault) fixture.binding().serverProfileId.value else "legacy-unscoped"
        val repo = MomentRepository(fixture.database, profile)
        val ref = fixture.tracks.single()
        val id = repo.configure(null, "Device F01", mode, 2)
        try {
            if (vault) {
                val silence = fixtureBytes("1")
                fixture.vaultServer(object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = audioResponse(request, silence)
                })
            }
            fixture.start(listOf(if (vault) "vault" else "readable")) {
                if (vault) {
                    // The shared lifecycle fixture normally uses an unscoped queue even for
                    // network playback. Bind both records before the service starts listening.
                    val db = fixture.database
                    val original = checkNotNull(db.queueDao().activeSnapshotOnce())
                    check(original.currentEntryId == fixture.entries.single().value)
                    db.libraryDao().apply {
                        upsertTrackRef(checkNotNull(trackRef(ref)).copy(serverProfileId = profile))
                    }
                    db.useWriterConnection { connection ->
                        connection.usePrepared("UPDATE queue_snapshot SET server_profile_id=? WHERE queue_snapshot_id=?") {
                            it.bindText(1, profile)
                            it.bindText(2, original.queueSnapshotId)
                            it.step()
                        }
                    }
                }
            }
            fixture.await("original duration") {
                fixture.main { fixture.controller?.run { isPlaying && duration == 40_000L } == true }
            }
            val source = loadMomentSource(context, profile, ref, fixture.entries.single().value, 35_000, 40_000)
            assertEquals(40_000L, source.bounds.durationMs)
            Session(fixture, repo, id, source).test()
        } finally {
            try {
                fixture.close()
            } finally {
                fixture.database.useWriterConnection { connection ->
                    connection.usePrepared("DELETE FROM moment_entry WHERE playlistId=?") { it.bindText(1, id); it.step() }
                    connection.usePrepared("DELETE FROM moment_playlist WHERE id=?") { it.bindText(1, id); it.step() }
                }
            }
        }
    }

    @Test fun setsWaitUntilSessionMediaPlayAndKeepOriginalIntact() = session(MomentMode.SETS) {
        start()
        var eventId: String? = null
        fixture.await("first history checkpoint") {
            eventId = fixture.database.queueDao().activeSnapshotOnce()?.activeListeningEventId
            eventId != null
        }
        awaitRest()
        assertNull(MomentStatus.waiting.value?.deadline)
        delay(2_250)
        assertFalse(fixture.main { fixture.controller!!.playWhenReady })
        val event = checkNotNull(fixture.database.historyDao().event(checkNotNull(eventId)))
        assertEquals(first.encode(), event.momentRange)
        assertEquals("AUTO", event.momentEnd)
        assertTrue("playedMs=${event.playedMs}", event.playedMs in 1_000..2_200)
        assertNull(fixture.database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
        val platform = fixture.platformController()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            assertTrue(platform.dispatchMediaButtonEvent(KeyEvent(action, KeyEvent.KEYCODE_MEDIA_PLAY)))
        }
        awaitNext()
        assertEquals(40_000L, fixture.database.libraryDao().trackRef(source.ref)?.rawDurationMs)
    }

    @Test fun continuousAdvancesWithoutRestAndStopsAfterLast() = session(MomentMode.CONTINUOUS) {
        start()
        awaitNext()
        fixture.await("end of playlist") { fixture.main { fixture.controller?.playbackState == Player.STATE_ENDED } }
        assertNull(MomentStatus.waiting.value)
    }

    @Test fun intervalWaitsForItsDeadlineThenPlays() = session(MomentMode.INTERVAL) {
        start()
        awaitRest()
        val deadline = checkNotNull(MomentStatus.waiting.value?.deadline)
        assertTrue(deadline > SystemClock.elapsedRealtime())
        awaitNext()
        assertTrue(SystemClock.elapsedRealtime() >= deadline)
    }

    @Test fun changingModeDuringRestRevokesDelayedStart() = session(MomentMode.INTERVAL) {
        start()
        awaitRest()
        val old = checkNotNull(repo.dao.playlist(repo.profile, id))
        repo.configure(old, old.name, MomentMode.SETS, 2)
        fixture.await("cancel rest") { MomentStatus.waiting.value == null }
        delay(2_250)
        fixture.main {
            assertFalse(fixture.controller!!.playWhenReady)
            assertEquals(0L, fixture.controller!!.currentPosition)
        }
    }

    @Test fun cancelRestAndPauseWithinSecondItemPreservePosition() = session(MomentMode.INTERVAL) {
        start()
        awaitRest()
        fixture.owner.dispatch(PlaybackCommand.Pause)
        fixture.await("cancel via app") { MomentStatus.waiting.value == null }
        delay(2_250)
        assertFalse(fixture.main { fixture.controller!!.playWhenReady })
        fixture.owner.dispatch(PlaybackCommand.Resume)
        awaitNext()
        fixture.await("middle of second") { fixture.main { fixture.controller!!.currentPosition >= 500 } }
        fixture.owner.dispatch(PlaybackCommand.Pause)
        fixture.await("paused inside clip") { fixture.main { !fixture.controller!!.playWhenReady } }
        val position = fixture.main { fixture.controller!!.currentPosition }
        delay(250)
        assertEquals(position, fixture.main { fixture.controller!!.currentPosition })
        assertNull(MomentStatus.waiting.value)
        fixture.owner.dispatch(PlaybackCommand.Resume)
        fixture.await("continue at saved position") {
            fixture.main { fixture.controller!!.run { currentMediaItem?.mediaId == next && isPlaying && currentPosition > position } }
        }
    }

    @Test fun replacingRestWithAnOrdinaryQueueNeverStartsIt() = session(MomentMode.INTERVAL) {
        start()
        awaitRest()
        val normal = fixture.activate(listOf(0))
        fixture.owner.dispatch(PlaybackCommand.PrepareQueue(normal))
        fixture.await("regular item without clipping") {
            fixture.main { fixture.controller!!.run {
                currentMediaItem?.mediaId == fixture.entries.single().value && duration == 40_000L
            } }
        }
        delay(2_250)
        assertFalse(fixture.main { fixture.controller!!.playWhenReady })
        assertNull(MomentStatus.waiting.value)
    }

    @Test fun serviceRestartDoesNotRestoreCountdown() = session(MomentMode.INTERVAL) {
        start()
        awaitRest()
        val snapshot = checkNotNull(fixture.database.queueDao().activeSnapshotOnce())
        fixture.stop()
        PlaybackShutdownPersistence.awaitPending()
        delay(2_250)
        fixture.owner.dispatch(PlaybackCommand.PrepareQueue(LocalId(snapshot.queueSnapshotId)))
        fixture.connect()
        fixture.await("next moment restored paused") {
            fixture.main { fixture.controller!!.run {
                currentMediaItem?.mediaId == next && duration == second.endMs - second.startMs
            } }
        }
        delay(400)
        assertNull(MomentStatus.waiting.value)
        assertFalse(fixture.main { fixture.controller!!.playWhenReady })
    }

    @Test fun changingProfileDuringRestRevokesDelayedStart() = session(MomentMode.INTERVAL) {
        start()
        awaitRest()
        fixture.switchProfile()
        fixture.await("profile invalidated rest") { MomentStatus.waiting.value == null }
        delay(2_250)
        assertFalse(fixture.main { fixture.controller!!.playWhenReady })
    }

    @Test fun mismatchedVersionNeverPlaysWholeSource() = session(MomentMode.SETS) {
        start(first.copy(version = "sha256:" + "0".repeat(64)), pair = false)
        fixture.await("unavailable moment") { PlaybackRuntimeState.state.value.unavailableReason == "MOMENT_UNAVAILABLE" }
        delay(400)
        assertFalse(fixture.main { fixture.controller!!.isPlaying })
    }

    @Test fun controllerCanStartEarlyOnLoopbackVault() = session(MomentMode.INTERVAL, vault = true) {
        assertEquals("vault:" + fixture.audioIds.single(), source.version)
        start()
        awaitRest()
        val deadline = checkNotNull(MomentStatus.waiting.value?.deadline)
        val controls = fixture.platformController().transportControls
        controls.play()
        awaitNext()
        assertTrue(SystemClock.elapsedRealtime() < deadline)
        controls.pause()
        fixture.await("manual pause") { fixture.main { !fixture.controller!!.playWhenReady } }
        delay(2_250)
        assertFalse(fixture.main { fixture.controller!!.playWhenReady })
    }

    @Test fun decodeWaveformAndPreviewOnlySelectedWindow() = session(MomentMode.SETS) {
        val uri = Uri.parse("content://${instrumentation.context.packageName}.readable/audio/pulsed-tone")
        // The pulsed fixture is only read by MediaExtractor, never routed to the player.
        val bins = checkNotNull(momentWaveform(context, source.copy(source = source.source.copy(runtimeUri = uri))))
        assertTrue(bins.max() > bins.min())
        val request = MomentStatus.Preview(repo.profile, source.ref, first)
        MomentStatus.failed.value = null
        val started = SystemClock.elapsedRealtime()
        MomentStatus.preview.value = request
        fixture.await("preview paused queue") { fixture.main { !fixture.controller!!.playWhenReady } }
        fixture.await("preview cursor inside selected window") {
            request.position.value?.let { it > first.startMs && it < first.endMs } == true
        }
        fixture.await("preview ended") { MomentStatus.preview.value == null }
        assertNull(MomentStatus.failed.value)
        assertTrue(SystemClock.elapsedRealtime() - started >= 1_500)
        assertEquals(40_000L, fixture.main { fixture.controller!!.duration })
        assertTrue(repo.dao.snapshot(repo.profile, id).isEmpty())
    }
}
