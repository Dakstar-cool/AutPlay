package app.autplay.playback

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import androidx.work.await
import app.autplay.AutPlayRuntime
import app.autplay.OfflineCoreDetailState
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.artist.artistScope
import app.autplay.application.playback.ActiveQueueContextRepository
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.playback.presentation.PlaybackConnectionState
import app.autplay.playback.presentation.PlaybackControlGate
import app.autplay.playback.presentation.PlaybackPresentationAdapter
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import app.autplay.work.DeferredWorkKind
import app.autplay.work.DeferredWorkRequest
import app.autplay.work.DeferredWorkSubject
import app.autplay.work.uniqueName
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class PlaybackServiceLifecycleTest {
    private val MediaController.feedbackButtons
        get() = mediaButtonPreferences.filter { button ->
            button.sessionCommand?.customAction in setOf(PlaybackNotification.ACTION_LIKE, PlaybackNotification.ACTION_DISLIKE)
        }

    @Test fun backgroundPlaybackKeepsControlsAndPreloadsTheNextCurrentArtist() = runBlocking {
        // The service warms the current artist and three distinct successors.
        val fixture = Fixture(5)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val presentationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val artistPort = RoomArtistCatalogPort(fixture.database)
        var adapter: PlaybackPresentationAdapter? = null
        try {
            fixture.start(List(fixture.tracks.size) { "readable" }) {
                val dao = fixture.database.libraryDao()
                for (trackId in fixture.tracks) {
                    val track = requireNotNull(dao.trackRef(trackId))
                    dao.upsertTrackRef(track.copy(rawArtist = "Fixture artist $trackId"))
                }
            }
            val owner = fixture.main {
                object : LifecycleOwner {
                    override val lifecycle = LifecycleRegistry(this)
                }.also { it.lifecycle.currentState = Lifecycle.State.STARTED }
            }
            val presentation = fixture.main {
                PlaybackPresentationAdapter(
                    context, owner.lifecycle,
                    ActiveQueueContextRepository.fromDatabase(fixture.database, presentationScope),
                )
            }.also { adapter = it }
            val artists = withTimeout(5_000) {
                fixture.tracks.map { trackId ->
                    artistPort.observeTrackArtists(artistScope(null), trackId).first { it.isNotEmpty() }.single()
                }
            }
            assertEquals(5, artists.map { it.key }.toSet().size)
            val secondArtist = artists[1]
            val fifthArtist = artists[4]
            val pages = fixture.main { AutPlayRuntime.artistPages(context) }
            fixture.await("first track ready") {
                presentation.state.value.let {
                    it.localTrackRefId == fixture.tracks[0] && it.isPlaying && it.controls == PlaybackControlGate.Allowed
                }
            }
            fixture.await("current artist and three successors preloaded") {
                fixture.main { artists.take(4).all { pages.page(null, it.key)?.completedRevision != null } }
            }
            fixture.main {
                owner.lifecycle.currentState = Lifecycle.State.CREATED
                assertEquals(PlaybackConnectionState.Connected, presentation.state.value.connection)
                assertEquals(fixture.tracks[0], presentation.state.value.localTrackRefId)
                assertNull(pages.page(null, fifthArtist.key))
            }
            fixture.owner.dispatch(PlaybackCommand.Next)
            fixture.await("second track and newly preloaded fifth artist while stopped") {
                fixture.main {
                    presentation.state.value.let { it.localTrackRefId == fixture.tracks[1] && it.isPlaying } &&
                        pages.page(null, secondArtist.key)?.completedRevision != null &&
                        pages.page(null, fifthArtist.key)?.completedRevision != null
                }
            }
            fixture.await("second track controls ready") { presentation.state.value.controls == PlaybackControlGate.Allowed }
            fixture.main {
                owner.lifecycle.currentState = Lifecycle.State.STARTED
                assertEquals(PlaybackConnectionState.Connected, presentation.state.value.connection)
                assertEquals(PlaybackControlGate.Allowed, presentation.state.value.controls)
                val detail = OfflineCoreDetailState(AutPlayRuntime.artistPages(context))
                detail.restoreArtist(null, "standalone", DetailTarget(DetailKind.Artist, secondArtist.key.artistId.value))
                assertEquals(secondArtist.key, detail.artist?.summary?.key)
                assertFalse(detail.artistContentLoading)
                owner.lifecycle.currentState = Lifecycle.State.CREATED
            }
            fixture.owner.dispatch(PlaybackCommand.Pause)
            fixture.await("UI controller released after background pause") {
                presentation.state.value.connection == PlaybackConnectionState.Disconnected
            }
        } finally {
            fixture.main { adapter?.close() }
            presentationScope.cancel()
            fixture.close()
        }
    }

    @Test fun wavePauseCancelsScheduledStartAndAllowsANewExplicitStart() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable"), queueType = "WAVE")
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.owner.dispatch(PlaybackCommand.Pause)
            fixture.await { fixture.main { fixture.controller?.playWhenReady == false } }
            fixture.owner.dispatch(PlaybackCommand.ScheduledPlay(android.os.SystemClock.elapsedRealtime() + 500))
            fixture.owner.dispatch(PlaybackCommand.Pause)
            delay(800)
            assertFalse(fixture.main { fixture.controller?.playWhenReady == true })
            fixture.owner.dispatch(PlaybackCommand.ScheduledPlay(android.os.SystemClock.elapsedRealtime() + 100))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
        } finally { fixture.close() }
    }

    @Test fun personalWaveKeepsNotificationNextAndReusesTheOnlyPlayableSongAfterExhaustion() = runBlocking {
        val fixture = Fixture(2)
        val wave = app.autplay.application.recommendation.PersonalWaveSession.start("GENERAL")
        try {
            fixture.start(listOf("readable", "readable"), sourceContextId = wave.queueContext(null),
                queueIndices = listOf(0)) {
                val library = fixture.database.libraryDao()
                val successor = requireNotNull(library.trackRef(fixture.tracks[1]))
                library.upsertTrackRef(successor.copy(rawTitle = "Wave successor"))
                library.upsertEntry(app.autplay.data.local.entity.LibraryEntryEntity(
                    LocalId.random().value, null, fixture.tracks[1], 1, "LOCAL", "LOCAL", "CLEAN", null, 0, null, 1,
                ))
                fixture.database.useWriterConnection { connection ->
                    connection.usePrepared("UPDATE local_audio_state SET persisted_uri_permission=1 WHERE local_audio_state_id=?") {
                        it.bindText(1, fixture.audioIds[1]); it.step()
                    }
                }
            }
            val platform = fixture.platformController()
            val nextLabel = InstrumentationRegistry.getInstrumentation().targetContext.getString(app.autplay.R.string.player_next_track)
            fixture.await("wave appends playable successor") {
                fixture.main { fixture.controller?.isPlaying == true && fixture.controller?.hasNextMediaItem() == true }
            }
            fixture.await("notification offers next at the initial wave tail") {
                platform.playbackState?.let { state ->
                    state.actions and android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT != 0L ||
                        state.customActions.any { it.name.toString() == nextLabel }
                } == true
            }
            val snapshot = requireNotNull(fixture.database.queueDao().activeSnapshotOnce()).queueSnapshotId
            fixture.main { fixture.controller?.let { it.seekTo(it.duration - 250L) } }
            fixture.await("automatic transition to appended track") {
                fixture.main { fixture.controller?.currentMediaItemIndex == 1 && fixture.controller?.isPlaying == true }
            }
            fixture.main { fixture.controller?.let { it.seekTo(it.duration - 250L) } }
            fixture.await("wave continues with a new occurrence") {
                fixture.main { fixture.controller?.currentMediaItemIndex == 2 && fixture.controller?.isPlaying == true }
            }
            val entries = fixture.database.queueDao().entries(snapshot, 10)
            assertEquals(fixture.tracks[1], entries[2].localUserTrackRefId)
            assertTrue(entries[1].queueEntryId != entries[2].queueEntryId)
            assertEquals("WAVE", entries[2].sourceOrigin)
            assertEquals(snapshot, fixture.database.queueDao().activeSnapshotOnce()?.queueSnapshotId)
        } finally { fixture.close() }
    }

    @Test fun largeQueuesKeepAppTimelineAndPlatformControlsThenRestoreTheShortList() = runBlocking {
        val fixture = Fixture(2)
        try {
            fixture.start(listOf("readable", "readable"))
            val platform = fixture.platformController()
            fixture.await { platform.queue?.size == 2 }
            val snapshot = LocalId.random()
            val entries = List(PlaybackNotification.MAX_PLATFORM_QUEUE_SIZE + 1) { index ->
                NewPlaybackQueueEntry(LocalId.random(), LocalId(fixture.tracks[index % 2]), "ORGANIC", "LOCAL_THEN_VAULT")
            }
            fixture.rememberSnapshot(snapshot)
            PlaybackPersistenceRepository(fixture.database).activateQueue(
                snapshot, entries, "USER", null, null, "GENERAL", System.currentTimeMillis(),
            )
            fixture.owner.dispatch(PlaybackCommand.StartQueue(snapshot))
            fixture.await("full in-app timeline without a large platform list") {
                platform.queue.isNullOrEmpty() && fixture.main {
                    fixture.controller?.let { it.isPlaying && it.mediaItemCount == entries.size &&
                        it.getMediaItemAt(entries.lastIndex).mediaId == entries.last().queueEntryId.value } == true
                }
            }
            platform.transportControls.skipToNext()
            fixture.await("next from platform") {
                fixture.main { fixture.controller?.currentMediaItem?.mediaId == entries[1].queueEntryId.value }
            }
            fixture.owner.dispatch(PlaybackCommand.StartQueue(fixture.activate(listOf(0, 1))))
            fixture.await("platform list restored") {
                platform.queue?.size == 2 && fixture.main { fixture.controller?.mediaItemCount == 2 }
            }
        } finally { fixture.close() }
    }

    @Test fun notificationExportsNativeFeedbackActionsAndRatesTheCapturedTrack() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "readable"))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            val platform = fixture.platformController()
            val feedback = setOf(PlaybackNotification.ACTION_LIKE, PlaybackNotification.ACTION_DISLIKE)
            fun feedbackActions() = platform.playbackState?.customActions.orEmpty().filter { it.action in feedback }
            fixture.await { feedbackActions().size == 2 }
            val actions = feedbackActions()
            assertEquals(listOf(PlaybackNotification.ACTION_DISLIKE, PlaybackNotification.ACTION_LIKE), actions.map { it.action })
            actions.forEach {
                assertTrue(it.icon != 0)
                assertEquals(fixture.entries[0].value, it.extras?.getString(PlaybackNotification.EXTRA_QUEUE_ENTRY_ID))
            }
            val like = actions.single { it.action == PlaybackNotification.ACTION_LIKE }
            val dislike = actions.single { it.action == PlaybackNotification.ACTION_DISLIKE }
            assertEquals(app.autplay.R.drawable.ic_autplay_favorite, like.icon)
            assertEquals(app.autplay.R.drawable.ic_autplay_heart_off, dislike.icon)
            platform.transportControls.sendCustomAction(like.action, like.extras)
            fixture.await { fixture.database.libraryDao().preference(fixture.tracks[0])?.preference == "LIKED" }
            fixture.await { platform.playbackState?.customActions?.singleOrNull {
                it.action == PlaybackNotification.ACTION_LIKE
            }?.icon == app.autplay.R.drawable.ic_autplay_favorite_filled }
            platform.transportControls.sendCustomAction(dislike.action, dislike.extras)
            fixture.await { fixture.main { fixture.controller?.currentMediaItem?.mediaId == fixture.entries[1].value } }
            fixture.await { fixture.database.libraryDao().preference(fixture.tracks[0])?.preference == "DISLIKED" }
            assertNull(fixture.database.libraryDao().preference(fixture.tracks[1]))
        } finally { fixture.close() }
    }

    @Test fun notificationFeedbackPersistsTheRatedTrackAndRejectsStaleEntryCommands() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "readable"))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.main { fixture.controller?.pause() }
            fixture.database.libraryDao().upsertPreference(app.autplay.data.local.entity.UserTrackPreferenceEntity(
                fixture.tracks[0], "NEUTRAL", null, true, "LOCAL_ONLY", 0, 1,
            ))
            fixture.await { fixture.main { fixture.controller?.feedbackButtons?.count { it.isEnabled } == 2 } }
            assertNotNull(fixture.main { fixture.controller?.sessionActivity })
            val firstEntry = fixture.entries[0].value
            suspend fun rate(action: String, expected: String = firstEntry): Int {
                val future = fixture.main {
                    checkNotNull(fixture.controller).sendCustomCommand(
                        SessionCommand(action, Bundle.EMPTY),
                        Bundle().apply { putString(PlaybackNotification.EXTRA_QUEUE_ENTRY_ID, expected) },
                    )
                }
                return withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS).resultCode }
            }
            assertEquals(SessionResult.RESULT_SUCCESS, rate(PlaybackNotification.ACTION_LIKE))
            assertEquals("LIKED", fixture.database.libraryDao().preference(fixture.tracks[0])?.preference)
            assertEquals(firstEntry, fixture.main { fixture.controller?.currentMediaItem?.mediaId })
            assertFalse(fixture.main { fixture.controller?.isPlaying == true })
            fixture.await { fixture.main {
                fixture.controller?.feedbackButtons?.any { button ->
                    button.sessionCommand?.customAction == PlaybackNotification.ACTION_LIKE &&
                        button.icon == androidx.media3.session.CommandButton.ICON_HEART_FILLED
                } == true
            } }
            assertEquals(SessionResult.RESULT_SUCCESS, rate(PlaybackNotification.ACTION_LIKE))
            assertEquals("NEUTRAL", fixture.database.libraryDao().preference(fixture.tracks[0])?.preference)
            assertEquals(SessionResult.RESULT_SUCCESS, rate(PlaybackNotification.ACTION_DISLIKE))
            fixture.await { fixture.main { fixture.controller?.currentMediaItem?.mediaId == fixture.entries[1].value } }
            assertEquals("DISLIKED", fixture.database.libraryDao().preference(fixture.tracks[0])?.preference)
            assertTrue(fixture.database.libraryDao().preference(fixture.tracks[0])?.excludedFromTaste == true)
            assertNull(fixture.database.libraryDao().preference(fixture.tracks[1]))
            assertEquals(SessionResult.RESULT_ERROR_INVALID_STATE, rate(PlaybackNotification.ACTION_LIKE))
            assertNull(fixture.database.libraryDao().preference(fixture.tracks[1]))
            fixture.database.useWriterConnection { connection ->
                connection.usePrepared("SELECT COUNT(*) FROM local_mutation_outbox WHERE aggregate_local_id = ? AND event_type = 'USER_TRACK_PREFERENCE_SET'") {
                    it.bindText(1, fixture.tracks[0]); it.step(); assertEquals(3L, it.getLong(0))
                }
            }
        } finally { fixture.close() }
    }

    @Test fun consecutiveEntriesOfTheSameTrackRefreshNotificationCommandIdentity() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "readable"))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.main { fixture.controller?.pause() }
            val first = LocalId.random()
            val duplicate = LocalId.random()
            val snapshot = LocalId.random()
            PlaybackPersistenceRepository(fixture.database).activateQueue(snapshot,
                listOf(NewPlaybackQueueEntry(first, LocalId(fixture.tracks[0]), "ORGANIC", "LOCAL_THEN_VAULT"),
                    NewPlaybackQueueEntry(duplicate, LocalId(fixture.tracks[0]), "ORGANIC", "LOCAL_THEN_VAULT")),
                "USER", null, null, "GENERAL", System.currentTimeMillis())
            fixture.rememberSnapshot(snapshot)
            fixture.owner.dispatch(PlaybackCommand.StartQueue(snapshot))
            fixture.await { fixture.main { fixture.controller?.currentMediaItem?.mediaId == first.value &&
                fixture.controller?.getMediaItemAt(1)?.mediaId == duplicate.value } }
            fixture.owner.dispatch(PlaybackCommand.Next)
            fixture.await { fixture.main { fixture.controller?.feedbackButtons?.let { buttons -> buttons.size == 2 && buttons.all {
                it.sessionCommand?.customExtras?.getString(PlaybackNotification.EXTRA_QUEUE_ENTRY_ID) == duplicate.value && it.isEnabled
            } } == true } }
        } finally { fixture.close() }
    }

    @Test fun notificationCannotRateThePriorProfilesTrackAfterAnAccountSwitch() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "readable"))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.main { fixture.controller?.pause() }
            fixture.switchProfile()
            fixture.await { fixture.main {
                fixture.controller?.feedbackButtons?.let { buttons -> buttons.size == 2 && buttons.none { it.isEnabled } } == true
            } }
            val future = fixture.main {
                checkNotNull(fixture.controller).sendCustomCommand(SessionCommand(PlaybackNotification.ACTION_DISLIKE, Bundle.EMPTY),
                    Bundle().apply { putString(PlaybackNotification.EXTRA_QUEUE_ENTRY_ID, fixture.entries[0].value) })
            }
            assertEquals(SessionResult.RESULT_ERROR_PERMISSION_DENIED, withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS).resultCode })
            assertNull(fixture.database.libraryDao().preference(fixture.tracks[0]))
            assertEquals(fixture.entries[0].value, fixture.main { fixture.controller?.currentMediaItem?.mediaId })
        } finally { fixture.close() }
    }

    @Test fun moodWaveRecordsOnlyDeliberateNextCommandsAsSkips() = runBlocking {
        val fixture = Fixture(9)
        val wave = app.autplay.application.recommendation.PersonalWaveSession.start("GENERAL", genre = "calm")
        try {
            fixture.start(List(9) { "readable" }, sourceContextId = wave.queueContext(null), sourceOrigin = "WAVE")
            val platform = fixture.platformController()
            suspend fun leave(index: Int, expected: String, action: suspend () -> Unit) {
                val id = fixture.entries[index].value
                fixture.await("playing occurrence $index") {
                    fixture.main { fixture.controller?.let { it.isPlaying && it.currentMediaItem?.mediaId == id } == true } &&
                        fixture.database.queueDao().activeSnapshotOnce()?.let {
                            it.currentEntryId == id && it.activeListeningEventId != null
                        } == true
                }
                val queue = requireNotNull(fixture.database.queueDao().activeSnapshotOnce())
                val listen = requireNotNull(queue.activeListeningEventId)
                val pending = app.autplay.beginWaveSelection(PlaybackRuntimeState.selection) { true }
                action()
                val history = fixture.database.historyDao()
                fixture.await("finalized occurrence $index") { history.event(listen) != null }
                val event = requireNotNull(history.event(listen))
                assertEquals(fixture.tracks[index], event.localUserTrackRefId)
                assertEquals("calm", event.waveActivityId)
                assertEquals(queue.queueSnapshotId, event.waveSessionId)
                assertEquals("occurrence $index", expected, event.waveEndReason)
                // A manual selection must win even when the queue ID is unchanged.
                if (expected == "MANUAL_NEXT") assertFalse("pending wave at $index", pending())
                if (expected == "AUTO") assertTrue("natural transition at $index", pending())
            }

            // In-app buttons and swipes both dispatch Next. Exercise both system transports too.
            leave(0, "MANUAL_NEXT") { fixture.owner.dispatch(PlaybackCommand.Next) }
            leave(1, "MANUAL_NEXT") { fixture.main { fixture.controller?.seekToNextMediaItem() } }
            leave(2, "MANUAL_NEXT") { platform.transportControls.skipToNext() }
            leave(3, "MANUAL_NEXT") {
                for (action in listOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) {
                    platform.dispatchMediaButtonEvent(android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_MEDIA_NEXT))
                }
            }
            leave(4, "AUTO") { fixture.owner.dispatch(PlaybackCommand.SeekTo(39_550)) }
            leave(5, "EXIT") { fixture.owner.dispatch(PlaybackCommand.NextIfCurrent(fixture.entries[5])) }
            leave(6, "SLEEP_TIMER") {
                fixture.owner.dispatch(PlaybackCommand.StopAfterCurrentItem(fixture.entries[6]))
                fixture.await { PlaybackRuntimeState.state.value.stopAfterQueueEntryId == fixture.entries[6].value }
                fixture.owner.dispatch(PlaybackCommand.SeekTo(39_550))
                fixture.await { fixture.main { fixture.controller?.playWhenReady == false } }
                fixture.owner.dispatch(PlaybackCommand.Next)
            }
            fixture.owner.dispatch(PlaybackCommand.Resume)
            leave(7, "EXIT") {
                fixture.owner.dispatch(PlaybackCommand.Pause)
                fixture.await { fixture.main { fixture.controller?.playWhenReady == false } }
                fixture.owner.dispatch(PlaybackCommand.Next)
            }
        } finally { fixture.close() }
    }

    @Test fun completedTrackAutomaticallyStartsSuccessorAndPersistsNewEntry() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("short", "readable"))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.await {
                fixture.main {
                    fixture.controller?.isPlaying == true && fixture.controller?.currentMediaItem?.mediaId == fixture.entries[1].value
                }
            }
            fixture.await { fixture.database.queueDao().activeSnapshotOnce()?.currentEntryId == fixture.entries[1].value }
            assertEquals(fixture.entries[1].value, PlaybackRuntimeState.state.value.queueEntryId)
        } finally { fixture.close() }
    }

    @Test fun pausedQueueSelectionStartsExactDuplicateAtZeroAndRejectsStaleIds() = runBlocking {
        val fixture = Fixture(2)
        try {
            fixture.start(listOf("readable", "readable"))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.owner.dispatch(PlaybackCommand.Pause)
            fixture.await { fixture.main { fixture.controller?.playWhenReady == false } }
            val dao = fixture.database.queueDao()
            val stale = LocalId(requireNotNull(dao.activeSnapshotOnce()).queueSnapshotId)
            val snapshot = LocalId.random()
            val entries = listOf(0, 1, 0).map { track ->
                NewPlaybackQueueEntry(LocalId.random(), LocalId(fixture.tracks[track]), "ORGANIC", "LOCAL_THEN_VAULT")
            }
            val first = entries.first().queueEntryId
            val duplicate = entries.last().queueEntryId
            fixture.rememberSnapshot(snapshot)
            PlaybackPersistenceRepository(fixture.database).activateQueue(
                snapshot, entries, "USER", null, null, "GENERAL", System.currentTimeMillis(),
            )
            fixture.owner.dispatch(PlaybackCommand.StartQueue(snapshot))
            fixture.await("replacement queue playing its first occurrence") {
                fixture.main { fixture.controller?.let {
                    it.isPlaying && it.currentMediaItem?.mediaId == first.value && it.duration == 40_000L
                } == true }
            }
            fixture.owner.dispatch(PlaybackCommand.Pause)
            fixture.await { fixture.main { fixture.controller?.playWhenReady == false } }
            fixture.owner.dispatch(PlaybackCommand.SeekTo(12_000, first))
            fixture.await("paused at twelve seconds") {
                dao.activeSnapshotOnce()?.let {
                    it.currentEntryId == first.value && it.currentPositionMs == 12_000L && it.repeatMode == "OFF"
                } == true && fixture.main { fixture.controller?.currentPosition == 12_000L }
            }

            suspend fun reject(command: PlaybackCommand.SelectQueueEntry, repeat: String) {
                fixture.owner.dispatch(command)
                // Wait for a later checkpoint under the service mutex before checking the rejected selection.
                fixture.owner.dispatch(PlaybackCommand.SetRepeatMode(repeat))
                fixture.await("repeat checkpoint after rejected selection") { dao.activeSnapshotOnce()?.repeatMode == repeat }
                val persisted = requireNotNull(dao.activeSnapshotOnce())
                assertEquals(snapshot.value, persisted.queueSnapshotId)
                assertEquals(first.value, persisted.currentEntryId)
                assertEquals(12_000L, persisted.currentPositionMs)
                fixture.main {
                    val player = requireNotNull(fixture.controller)
                    assertFalse(player.playWhenReady)
                    assertEquals(first.value, player.currentMediaItem?.mediaId)
                    assertEquals(12_000L, player.currentPosition)
                }
            }
            reject(PlaybackCommand.SelectQueueEntry(stale, entries[1].queueEntryId), "ALL")
            reject(PlaybackCommand.SelectQueueEntry(snapshot, LocalId.random()), "OFF")

            fixture.owner.dispatch(PlaybackCommand.SelectQueueEntry(snapshot, duplicate))
            fixture.await("third entry playing from the beginning") {
                fixture.main { fixture.controller?.let {
                    it.isPlaying && it.currentMediaItem?.mediaId == duplicate.value &&
                        it.currentMediaItemIndex == 2 && it.currentPosition in 0L..3_000L
                } == true }
            }
            fixture.await("selected duplicate persisted without replacing the queue") {
                dao.activeSnapshotOnce()?.let {
                    it.queueSnapshotId == snapshot.value && it.currentEntryId == duplicate.value &&
                        it.activeListeningEventId != null && it.currentPositionMs in 0L..3_000L
                } == true
            }
            assertEquals(entries.map { it.queueEntryId.value }, dao.entries(snapshot.value, 4).map { it.queueEntryId })
            assertEquals(fixture.tracks[0], PlaybackRuntimeState.state.value.localUserTrackRefId)
        } finally { fixture.close() }
    }

    @Test fun dislikeSkipResumesPausedSuccessorAndRejectsDuplicateOrStaleCommand() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "readable", "readable"))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.main { fixture.controller?.pause() }
            fixture.await { fixture.main { fixture.controller?.isPlaying == false } }
            fixture.owner.dispatch(PlaybackCommand.NextIfCurrent(fixture.entries[0]))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true && fixture.controller?.currentMediaItem?.mediaId == fixture.entries[1].value } }
            fixture.owner.dispatch(PlaybackCommand.NextIfCurrent(fixture.entries[0]))
            delay(250)
            assertEquals(fixture.entries[1].value, fixture.main { fixture.controller?.currentMediaItem?.mediaId })
            fixture.owner.dispatch(PlaybackCommand.NextIfCurrent(fixture.entries[1]))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true && fixture.controller?.currentMediaItem?.mediaId == fixture.entries[2].value } }
            fixture.owner.dispatch(PlaybackCommand.NextIfCurrent(fixture.entries[2]))
            fixture.await { fixture.main { fixture.controller?.isPlaying == false } }
        } finally { fixture.close() }
    }

    @Test fun preloadingPreservesFullTracksVolumeAndSeekPosition() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "readable", "readable"), smooth = true)
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.main { fixture.controller?.pause(); fixture.controller?.volume = 0.8f }
            fixture.await("initial full duration") { fixture.main { fixture.controller?.duration == 40_000L } }
            assertEquals(0L, fixture.main { fixture.controller?.currentMediaItem?.clippingConfiguration?.startPositionMs })
            fixture.owner.dispatch(PlaybackCommand.Next)
            fixture.await("middle full duration") { fixture.main { fixture.controller?.currentMediaItem?.mediaId == fixture.entries[1].value && fixture.controller?.duration == 40_000L } }
            fixture.owner.dispatch(PlaybackCommand.SeekTo(10_000))
            fixture.await("middle source seek") { fixture.main { fixture.controller?.duration == 40_000L && fixture.controller?.currentPosition == 10_000L } }
            assertEquals(0.8f, fixture.main { fixture.controller!!.volume }, 0.001f)
            fixture.await("source seek persisted") { fixture.database.queueDao().activeSnapshotOnce()?.currentPositionMs == 10_000L }
            fixture.smoothTransitions(false)
            fixture.await("disabled preload retains position") { fixture.main { fixture.controller?.duration == 40_000L && fixture.controller?.currentPosition == 10_000L } }
            assertEquals(0.8f, fixture.main { fixture.controller!!.volume }, 0.001f)
            fixture.main { fixture.controller?.volume = 0f }
            fixture.smoothTransitions(true)
            fixture.await("reenabled preload retains mute") { fixture.main { fixture.controller?.duration == 40_000L } }
            assertEquals(0f, fixture.main { fixture.controller!!.volume }, 0f)
        } finally { fixture.close() }
    }

    @Test fun transitionKeepsFullTailAndStartsSuccessorAtZero() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "readable"), smooth = true)
            fixture.await { fixture.main { fixture.controller?.isPlaying == true && fixture.controller?.duration == 40_000L } }
            fixture.await("initial listening session persisted") {
                fixture.database.queueDao().activeSnapshotOnce()?.let {
                    it.currentEntryId == fixture.entries[0].value && it.activeListeningEventId != null
                } == true
            }
            fixture.main { fixture.controller?.pause(); fixture.controller?.volume = 0.35f }
            fixture.owner.dispatch(PlaybackCommand.SeekTo(39_800))
            fixture.await { fixture.main { fixture.controller?.currentPosition == 39_800L } }
            val previousListen = requireNotNull(fixture.database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
            fixture.main { fixture.controller?.play() }
            fixture.await { fixture.main { fixture.controller?.currentMediaItem?.mediaId == fixture.entries[1].value && fixture.controller?.isPlaying == true } }
            fixture.main { fixture.controller?.pause() }
            fixture.await { fixture.main { fixture.controller?.duration == 40_000L } }
            assertEquals(0L, fixture.main { fixture.controller?.currentMediaItem?.clippingConfiguration?.startPositionMs })
            fixture.await("successor runtime source position") {
                PlaybackRuntimeState.state.value.queueEntryId == fixture.entries[1].value &&
                    PlaybackRuntimeState.state.value.positionMs in 0..2_000
            }
            assertEquals(0.35f, fixture.main { fixture.controller!!.volume }, 0.001f)
            fixture.await { fixture.database.queueDao().activeSnapshotOnce()?.currentEntryId == fixture.entries[1].value }
            assertTrue((fixture.database.queueDao().activeSnapshotOnce()?.currentPositionMs ?: 0) >= 0)
            val event = requireNotNull(fixture.database.historyDao().event(previousListen))
            assertEquals(40_000L, event.trackDurationMs)
            assertEquals(40_000L, event.sessionEndPositionMs)
            assertTrue(event.playedMs < 5_000)
            fixture.owner.dispatch(PlaybackCommand.SeekTo(0))
            fixture.await { fixture.database.queueDao().activeSnapshotOnce()?.currentPositionMs == 0L }
        } finally { fixture.close() }
    }

    @Test fun lateResolvedSuccessorUsesItsRealHeadBeforePlaybackStarts() = runBlocking {
        for (source in listOf("readable", "short")) {
            val fixture = Fixture(entryCount = 4)
            try {
                fixture.start(listOf("readable", "readable", "readable", source), smooth = true)
                fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
                val firstPlayingSourcePosition = java.util.concurrent.atomic.AtomicLong(-1)
                fixture.main {
                    val controller = checkNotNull(fixture.controller)
                    controller.pause()
                    // The fourth entry is outside current + two-successor URI preflight.
                    assertEquals("autplay-unresolved", controller.getMediaItemAt(3).localConfiguration?.uri?.scheme)
                    controller.addListener(object : Player.Listener {
                        override fun onIsPlayingChanged(isPlaying: Boolean) {
                            if (isPlaying && controller.currentMediaItem?.mediaId == fixture.entries[3].value) {
                                firstPlayingSourcePosition.compareAndSet(-1,
                                    controller.currentPosition + (controller.currentMediaItem?.clippingConfiguration?.startPositionMs ?: 0))
                            }
                        }
                    })
                    controller.seekToDefaultPosition(3)
                    controller.play()
                }
                fixture.await { firstPlayingSourcePosition.get() >= 0 }
                fixture.main { fixture.controller?.pause() }
                val expectedStart = 0L
                assertTrue("$source started at ${firstPlayingSourcePosition.get()}",
                    firstPlayingSourcePosition.get() in expectedStart..expectedStart + 1_000)
                fixture.await { fixture.main { fixture.controller?.duration == if (source == "short") 2_000L else 40_000L } }
            } finally { fixture.close() }
        }
    }

    @Test fun repeatButtonConsumesOneReplayOrKeepsLoopingUntilCleared() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "readable"))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }

            suspend fun cycle(index: Int, expected: String) {
                fixture.owner.dispatch(PlaybackCommand.CycleTrackRepeat(fixture.entries[index]))
                fixture.await { PlaybackRuntimeState.state.value.repeatMode == expected }
            }

            suspend fun reachEnd(index: Int, nextIndex: Int) {
                assertEquals(fixture.entries[index].value, fixture.main { fixture.controller?.currentMediaItem?.mediaId })
                fixture.main { fixture.controller?.pause() }
                fixture.owner.dispatch(PlaybackCommand.SeekTo(39_800))
                fixture.await { fixture.main { fixture.controller?.currentPosition == 39_800L } }
                fixture.main { fixture.controller?.play() }
                fixture.await { fixture.main {
                    val player = fixture.controller ?: return@main false
                    player.currentMediaItem?.mediaId == fixture.entries[nextIndex].value &&
                        player.currentPosition < 3_000 && player.isPlaying
                } }
            }

            cycle(0, "ONCE")
            reachEnd(0, 0)
            fixture.await { PlaybackRuntimeState.state.value.repeatMode == "OFF" }
            reachEnd(0, 1)
            cycle(1, "ONCE")
            cycle(1, "ONE")
            repeat(2) {
                reachEnd(1, 1)
                assertEquals("ONE", PlaybackRuntimeState.state.value.repeatMode)
            }
            cycle(1, "OFF")
        } finally { fixture.close() }
    }

    @Test fun repeatOneReplaysFromZeroAndCreatesANewListen() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable"), smooth = true)
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.await("initial listening session persisted") {
                fixture.database.queueDao().activeSnapshotOnce()?.let {
                    it.currentEntryId == fixture.entries[0].value && it.activeListeningEventId != null
                } == true
            }
            fixture.main { fixture.controller?.pause(); fixture.controller?.repeatMode = Player.REPEAT_MODE_ONE }
            fixture.owner.dispatch(PlaybackCommand.SeekTo(39_800))
            fixture.await { fixture.main { fixture.controller?.duration == 40_000L && fixture.controller?.currentPosition == 39_800L } }
            val previousListen = fixture.database.queueDao().activeSnapshotOnce()?.activeListeningEventId
            assertTrue(previousListen != null)
            fixture.main { fixture.controller?.play() }
            fixture.await { fixture.database.queueDao().activeSnapshotOnce()?.activeListeningEventId?.let { it != previousListen } == true }
            fixture.main { fixture.controller?.pause() }
            val event = requireNotNull(fixture.database.historyDao().event(requireNotNull(previousListen)))
            assertEquals(40_000L, event.sessionEndPositionMs)
            assertEquals(40_000L, event.trackDurationMs)
            assertEquals(fixture.entries[0].value, fixture.main { fixture.controller?.currentMediaItem?.mediaId })
            assertTrue(PlaybackRuntimeState.state.value.positionMs in 0..2_000)
        } finally { fixture.close() }
    }

    @Test fun stopAfterTrackRestoresFullEndAndPausesBeforeSuccessor() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "readable"), smooth = true)
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.main { fixture.controller?.pause() }
            fixture.owner.dispatch(PlaybackCommand.SeekTo(10_000))
            fixture.await { fixture.main { fixture.controller?.duration == 40_000L } }
            fixture.owner.dispatch(PlaybackCommand.StopAfterCurrentItem(fixture.entries[0]))
            fixture.await { fixture.main { fixture.controller?.duration == 40_000L } }
            fixture.owner.dispatch(PlaybackCommand.SeekTo(39_800))
            fixture.await { fixture.main { fixture.controller?.currentPosition == 39_800L } }
            fixture.main { fixture.controller?.play() }
            fixture.await { fixture.main { fixture.controller?.playWhenReady == false } }
            assertEquals(fixture.entries[0].value, fixture.main { fixture.controller?.currentMediaItem?.mediaId })
            assertEquals(40_000L, PlaybackRuntimeState.state.value.positionMs)
        } finally { fixture.close() }
    }

    @Test fun preloadUsesActualShortDurationAndLeavesWaveSynchronized() = runBlocking {
        val short = Fixture()
        try {
            // Deliberately stale 40s tags: the actual two-second source must remain whole.
            short.start(listOf("short", "readable"), smooth = true)
            short.await { short.main { short.controller?.isPlaying == true } }
            short.main { short.controller?.pause() }
            assertEquals(2_000L, short.main { short.controller?.duration })
            assertEquals(0L, short.main { short.controller?.currentMediaItem?.clippingConfiguration?.startPositionMs })
        } finally { short.close() }
        for (type in listOf("WAVE", "GUEST_WAVE")) {
            val wave = Fixture()
            try {
                wave.start(listOf("readable", "readable"), smooth = true, queueType = type)
                wave.await { wave.main { wave.controller?.isPlaying == true } }
                wave.main { wave.controller?.pause() }
                wave.owner.dispatch(PlaybackCommand.SeekTo(500))
                wave.await { wave.main { wave.controller?.currentPosition == 500L } }
                assertEquals(40_000L, wave.main { wave.controller?.duration })
                assertEquals(0L, wave.main { wave.controller?.currentMediaItem?.clippingConfiguration?.startPositionMs })
            } finally { wave.close() }
        }
    }

    @Test fun preloadedQueueRestoreKeepsOriginalPositionAndListeningIdentity() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "readable"), smooth = true)
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.main { fixture.controller?.pause() }
            fixture.owner.dispatch(PlaybackCommand.Next)
            fixture.await { fixture.main { fixture.controller?.currentMediaItem?.mediaId == fixture.entries[1].value && fixture.controller?.duration == 40_000L } }
            fixture.main { fixture.controller?.play() }
            fixture.await("successor listening session started") {
                fixture.database.queueDao().activeSnapshotOnce()?.let {
                    it.currentEntryId == fixture.entries[1].value && it.activeListeningEventId != null
                } == true
            }
            fixture.main { fixture.controller?.pause() }
            fixture.owner.dispatch(PlaybackCommand.SeekTo(10_000))
            fixture.await { fixture.database.queueDao().activeSnapshotOnce()?.currentPositionMs == 10_000L }
            val snapshot = requireNotNull(fixture.database.queueDao().activeSnapshotOnce())
            assertNotNull(snapshot.activeListeningEventId)
            fixture.stop()
            PlaybackShutdownPersistence.awaitPending()
            fixture.owner.dispatch(PlaybackCommand.PrepareQueue(LocalId(snapshot.queueSnapshotId)))
            fixture.connect()
            fixture.await { fixture.main { fixture.controller?.playbackState == Player.STATE_READY && fixture.controller?.currentPosition == 10_000L } }
            assertEquals(10_000L, PlaybackRuntimeState.state.value.positionMs)
            assertEquals(snapshot.activeListeningEventId, fixture.database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
            assertEquals(40_000L, fixture.main { fixture.controller?.duration })
        } finally { fixture.close() }
    }

    @Test fun repeatAllAndShufflePreserveFullTrackBoundaries() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "readable", "readable"), smooth = true)
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.main { fixture.controller?.pause() }
            fixture.owner.dispatch(PlaybackCommand.Next)
            fixture.await { fixture.main { fixture.controller?.currentMediaItem?.mediaId == fixture.entries[1].value } }
            fixture.owner.dispatch(PlaybackCommand.Next)
            fixture.await { fixture.main { fixture.controller?.currentMediaItem?.mediaId == fixture.entries[2].value && fixture.controller?.duration == 40_000L } }
            fixture.main { fixture.controller?.repeatMode = Player.REPEAT_MODE_ALL }
            fixture.await { fixture.main { fixture.controller?.duration == 40_000L } }
            fixture.main { fixture.controller?.repeatMode = Player.REPEAT_MODE_OFF; fixture.controller?.shuffleModeEnabled = true }
            fixture.await {
                fixture.main {
                    val controller = fixture.controller ?: return@main false
                    val expected = 40_000L
                    controller.duration == expected
                }
            }
            assertEquals(0L, fixture.main { fixture.controller?.currentMediaItem?.clippingConfiguration?.startPositionMs })
        } finally { fixture.close() }
    }

    @Test fun enablingAndRestoringInsideTailDoesNotRewindAnExistingPosition() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "readable"))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.main { fixture.controller?.pause() }
            fixture.owner.dispatch(PlaybackCommand.SeekTo(39_500))
            fixture.await { fixture.database.queueDao().activeSnapshotOnce()?.currentPositionMs == 39_500L }
            fixture.smoothTransitions(true)
            fixture.await { fixture.main { fixture.controller?.duration == 40_000L && fixture.controller?.currentPosition == 39_500L } }
            val snapshot = requireNotNull(fixture.database.queueDao().activeSnapshotOnce())
            fixture.stop()
            PlaybackShutdownPersistence.awaitPending()
            fixture.owner.dispatch(PlaybackCommand.PrepareQueue(LocalId(snapshot.queueSnapshotId)))
            fixture.connect()
            fixture.await { fixture.main { fixture.controller?.playbackState == Player.STATE_READY && fixture.controller?.currentPosition == 39_500L } }
            assertEquals(39_500L, PlaybackRuntimeState.state.value.positionMs)
            assertEquals(snapshot.activeListeningEventId, fixture.database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
        } finally { fixture.close() }
    }

    @Test fun nextDuringSlowInitialProbeBecomesPlayableAndDestroyCancelsBinder() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("slow", "readable"))
            fixture.await { fixture.providerCount("started") > 0 }
            fixture.owner.dispatch(PlaybackCommand.Next)
            fixture.await { fixture.main { fixture.controller?.isPlaying == true && fixture.controller?.currentMediaItem?.mediaId == fixture.entries[1].value } }
            fixture.stop()
            fixture.await { fixture.providerCount("cancelled") > 0 }
            assertEquals("AVAILABLE", fixture.database.localAudioDao().state(fixture.audioIds[0])?.status)
        } finally { fixture.close() }
    }

    @Test fun missingNextHasExplicitTerminalStateWithoutBufferingForever() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(listOf("readable", "missing"))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.await { fixture.main { fixture.controller?.getMediaItemAt(1)?.mediaMetadata?.extras?.getString("unavailable_reason") != null } }
            fixture.owner.dispatch(PlaybackCommand.Next)
            fixture.await { PlaybackRuntimeState.state.value.unavailableReason != null }
            assertEquals(Player.STATE_IDLE, fixture.main { fixture.controller?.playbackState })
            assertFalse(PlaybackRuntimeState.state.value.isPlaying)
        } finally { fixture.close() }
    }

    @Test fun skippingPastMissingAudioResumesTheSelectedQueueEntry() = runBlocking {
        val fixture = Fixture(3)
        try {
            fixture.start(listOf("readable", "missing", "readable"))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.owner.dispatch(PlaybackCommand.Next)
            fixture.await {
                fixture.main { fixture.controller?.currentMediaItem?.mediaId == fixture.entries[1].value &&
                    fixture.controller?.playbackState == Player.STATE_IDLE } &&
                    PlaybackRuntimeState.state.value.unavailableReason.isMissingPlaybackAudio()
            }
            fixture.owner.dispatch(PlaybackCommand.Next)
            fixture.await {
                fixture.main { fixture.controller?.currentMediaItem?.mediaId == fixture.entries[2].value &&
                    fixture.controller?.isPlaying == true }
            }
        } finally { fixture.close() }
    }

    @Test fun personalWaveRechecksPreloadedAudioWhenAnotherCopyIsDisliked() = runBlocking {
        val fixture = Fixture(4)
        val wave = app.autplay.application.recommendation.PersonalWaveSession.start("GENERAL")
        try {
            val library = fixture.database.libraryDao()
            val alias = fixture.tracks[3]
            fixture.start(List(3) { "readable" }, sourceContextId = wave.queueContext(null), sourceOrigin = "WAVE") {
                val track = requireNotNull(library.trackRef(fixture.tracks[1])).copy(serverRecordingId = LocalId.random().value)
                library.upsertTrackRef(track)
                library.upsertTrackRef(track.copy(localUserTrackRefId = alias))
            }
            suspend fun nextExtra(key: String) = fixture.main {
                fixture.controller?.takeIf { it.mediaItemCount > 1 }?.getMediaItemAt(1)
                    ?.mediaMetadata?.extras?.getString(key)
            }
            fixture.await("preloaded wave audio") { nextExtra("selected_source") == "LOCAL_URI" }
            val veto = app.autplay.data.local.entity.UserTrackPreferenceEntity(
                alias, "DISLIKED", null, false, "CLEAN", 0, 1, "legacy-unscoped")
            library.upsertPreference(veto)
            fixture.await("preloaded copy removed") { nextExtra("unavailable_reason") == WAVE_EXCLUDED }
            library.upsertPreference(veto.copy(preference = "NEUTRAL"))
            fixture.await("preloaded copy restored") { nextExtra("selected_source") == "LOCAL_URI" }
            assertEquals(0, fixture.main { fixture.controller?.currentMediaItemIndex })
        } finally { fixture.close() }
    }

    @Test fun personalWaveSkipsAStaleMissingTrackAndPlaysTheNextEntry() = runBlocking {
        val fixture = Fixture(2)
        val wave = app.autplay.application.recommendation.PersonalWaveSession.start("GENERAL")
        try {
            fixture.start(listOf("missing", "readable"), sourceContextId = wave.queueContext(null))
            fixture.await {
                fixture.main { fixture.controller?.currentMediaItem?.mediaId == fixture.entries[1].value &&
                    fixture.controller?.isPlaying == true }
            }
            assertEquals(wave.queueContext(null), fixture.database.queueDao().activeSnapshotOnce()?.sourceContextId)
        } finally { fixture.close() }
    }

    @Test fun missingAudioRecoveryQueuesTheMatchedVariantForTheOriginalTrack() = runBlocking {
        val fixture = Fixture(1)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val work = androidx.work.WorkManager.getInstance(context)
        val searchId = UUID.randomUUID().toString()
        val acquisitionId = UUID.randomUUID().toString()
        val variant = fixture.audioIds.single()
        val track = fixture.tracks.single()
        val searchPath = "/api/v1/music/internet/search"
        val selectPath = "/api/v1/music/internet/acquisitions"
        val statusPath = "$selectPath/$acquisitionId"
        val streamPath = "/api/v1/stream/audio-variants/$variant"
        val networkCalls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val binding = fixture.binding()
        val name = app.autplay.work.TrackAudioRecoveryWork.name(binding, track)
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    networkCalls += path
                    return when (path) {
                        searchPath -> MockResponse().setBody("""{
                            "contract_version":"internet-music-v1","search_id":"$searchId",
                            "candidates":[{"candidate_id":"abcdefghijk","title":"Queue Up For Infinity",
                            "artist":"April Rain","provider":"fixture","duration_ms":341000}]
                        }""")
                        selectPath, statusPath -> MockResponse().setBody("""{
                            "contract_version":"internet-music-v1","acquisition_id":"$acquisitionId",
                            "state":"READY","audio_variant_id":"$variant","user_track_ref_id":null
                        }""")
                        streamPath -> MockResponse().setBody("fixture audio")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }, extraPaths = setOf(searchPath, selectPath, statusPath))
            fixture.database.libraryDao().upsertTrackRef(UserTrackRefEntity(
                track, null, null, null, "UNRESOLVED", "Queue Up For Infinity", "April Rain",
                null, 341_000, null, "LOCAL_ONLY", null, 0, 1, 1, null, binding.serverProfileId.value,
            ))
            app.autplay.work.TrackAudioRecoveryWork.enqueue(context, binding, track)
            val finished = withTimeout(15_000) {
                work.getWorkInfosForUniqueWorkFlow(name).first { it.any { job -> job.state.isFinished } }
            }
            assertEquals(androidx.work.WorkInfo.State.SUCCEEDED, finished.single().state)
            val download = fixture.database.localAudioDao().downloadIntentsForTrack(track, 1).single()
            assertEquals(variant, download.serverAudioVariantId)
            assertEquals(binding.serverProfileId.value, download.serverProfileId)
            assertTrue(networkCalls.containsAll(listOf(searchPath, selectPath, statusPath)))
        } finally {
            work.cancelUniqueWork(name)
            fixture.database.localAudioDao().downloadIntentsForTrack(track, 10).forEach { download ->
                androidx.media3.exoplayer.offline.DownloadService.sendRemoveDownload(
                    context, app.autplay.download.AutPlayDownloadService::class.java, download.downloadIntentId, false,
                )
            }
            fixture.close()
        }
    }

    @Test fun blockedRemoteNextNeverDelaysCurrentAndCannotEnterReplacementQueue() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.remoteServer()
            fixture.start(listOf("readable", "remote"))
            fixture.await { fixture.remoteEntered.count == 0L }
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            val replacement = fixture.activate(listOf(0))
            fixture.owner.dispatch(PlaybackCommand.StartQueue(replacement))
            fixture.await { PlaybackRuntimeState.state.value.queueSnapshotId == replacement.value && fixture.main { fixture.controller?.isPlaying == true } }
            fixture.remoteRelease.countDown()
            delay(300)
            assertEquals(1, fixture.main { fixture.controller?.mediaItemCount })
            assertEquals(fixture.entries[0].value, fixture.main { fixture.controller?.currentMediaItem?.mediaId })
        } finally { fixture.close() }
    }

    @Test fun explicitStartCanPlayBeforeFirstControllerAndAcceptLateControls() = runBlocking {
        val fixture = Fixture(1)
        try {
            fixture.bindOnStart = false
            fixture.start(listOf("readable"))
            val entryId = fixture.entries.single().value
            fixture.await("playback before a controller binds") {
                val state = PlaybackRuntimeState.state.value
                // The runtime snapshot may still report position zero until the
                // 15-second checkpoint. Read elapsed media time from Media3 below.
                state.queueEntryId == entryId && state.isPlaying && state.isPrepared
            }
            fixture.connect()
            fixture.await("late controller sees the same playing entry") {
                fixture.main {
                    val controller = requireNotNull(fixture.controller)
                    controller.currentMediaItem?.mediaId == entryId && controller.isPlaying &&
                        controller.currentPosition > 0
                }
            }
            fixture.main { requireNotNull(fixture.controller).pause() }
            fixture.await("late controller pauses the service") {
                !PlaybackRuntimeState.state.value.isPlaying && fixture.main {
                    fixture.controller?.isPlaying == false
                }
            }
        } finally { fixture.close() }
    }

    @Test fun destroyWithHeldRoomWriterKeepsMainResponsiveAndOrdersSuccessorRestore() = runBlocking {
        val fixture = Fixture()
        val releaseWriter = CompletableDeferred<Unit>()
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            fixture.start(listOf("readable"))
            fixture.await { fixture.main { fixture.controller?.isPlaying == true } }
            fixture.await { fixture.main { (fixture.controller?.currentPosition ?: 0) >= 1_000 } }
            val event = requireNotNull(fixture.database.queueDao().activeSnapshotOnce()).activeListeningEventId
            val enteredWriter = CompletableDeferred<Unit>()
            writerScope.launch {
                fixture.database.withWriteTransaction { enteredWriter.complete(Unit); releaseWriter.await() }
            }
            enteredWriter.await()
            fixture.main { fixture.controller?.pause(); fixture.controller?.seekTo(12_000) }
            delay(100)
            fixture.stop()
            withTimeout(1_000) { repeat(5) { fixture.main { assertEquals(android.os.Looper.getMainLooper(), android.os.Looper.myLooper()) }; delay(10) } }
            assertFalse(PlaybackRuntimeState.state.value.isPlaying)
            fixture.connect()
            assertEquals(0, fixture.main { fixture.controller?.mediaItemCount })
            releaseWriter.complete(Unit)
            fixture.await {
                fixture.main {
                    fixture.controller?.playbackState == Player.STATE_READY &&
                        (fixture.controller?.currentPosition ?: 0) >= 12_000
                }
            }
            val persisted = requireNotNull(fixture.database.queueDao().activeSnapshotOnce())
            assertEquals(event, persisted.activeListeningEventId)
            assertTrue((persisted.activeSessionObservedPlayedMs ?: 0) >= 800)
            fixture.main { fixture.controller?.seekTo(18_000) }
            fixture.await { (fixture.database.queueDao().activeSnapshotOnce()?.currentPositionMs ?: 0) >= 18_000 }
            delay(150)
            assertTrue((fixture.database.queueDao().activeSnapshotOnce()?.currentPositionMs ?: 0) >= 18_000)
        } finally { releaseWriter.complete(Unit); writerScope.cancel(); fixture.close() }
    }

    internal class Fixture(entryCount: Int = 3) {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val context = instrumentation.targetContext
        private val testPackage = instrumentation.context.packageName
        val database = AutPlayRuntime.database(context)
        val owner = ServicePlaybackSessionOwner(context)
        private val settings = applicationNonSecretSettingsStore(context)
        private var original: NonSecretSettings? = null
        private val ids = List(15) { UUID.randomUUID().toString() }
        val entries = MutableList(entryCount) { LocalId.random() }
        val audioIds = List(entryCount) { UUID.randomUUID().toString() }
        val tracks = List(entryCount) { UUID.randomUUID().toString() }
        private val snapshots = mutableListOf<String>()
        private val profile = ServerProfileId(ids[10])
        private val slowUri = Uri.parse("content://$testPackage.slow/audio/${ids[11]}")
        private var server: MockWebServer? = null
        val remoteEntered = CountDownLatch(1)
        val remoteRelease = CountDownLatch(1)
        var controller: MediaController? = null
        var bindOnStart = true

        suspend fun remoteServer() {
            original = settings.settings.first()
            val mock = MockWebServer()
            mock.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    remoteEntered.countDown()
                    check(remoteRelease.await(20, TimeUnit.SECONDS))
                    return MockResponse().setBody("""{"audio_variant_id":"${ids[12]}"}""")
                }
            }
            mock.start()
            server = mock
            val origin = mock.url("/").toString().trimEnd('/')
            settings.update(NonSecretSettings(activeServerProfileId = profile,
                activeUserId = app.autplay.domain.UserId(ids[13]), deviceId = app.autplay.domain.DeviceId(ids[14]),
                serverBaseUrl = origin, streamBaseUrl = origin))
            AndroidKeystoreCredentialStore(context).write(profile, "a".repeat(64).toByteArray())
        }

        fun binding() = app.autplay.application.sync.ClientEventBinding(
            app.autplay.domain.UserId(ids[13]), app.autplay.domain.DeviceId(ids[14]), profile,
        )

        suspend fun vaultServer(dispatcher: Dispatcher, extraPaths: Set<String> = emptySet()) {
            original = settings.settings.first()
            val audioPaths = audioIds.map { "/api/v1/stream/audio-variants/$it" }.toSet()
            val variantPath = "/api/v1/vault/user-tracks/${ids[9]}/playback-variant"
            val mock = MockWebServer()
            // The same origin receives background API traffic while this profile is active.
            mock.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    val audio = path in audioPaths && (request.method == "GET" || request.method == "HEAD")
                    if (audio || (path == variantPath && request.method == "GET") || path in extraPaths) {
                        return dispatcher.dispatch(request)
                    }
                    return MockResponse().setResponseCode(404)
                }
            }
            mock.start()
            server = mock
            val origin = mock.url("/").toString().trimEnd('/')
            settings.update(NonSecretSettings(activeServerProfileId = profile,
                activeUserId = app.autplay.domain.UserId(ids[13]), deviceId = app.autplay.domain.DeviceId(ids[14]),
                serverBaseUrl = origin, streamBaseUrl = origin))
            AndroidKeystoreCredentialStore(context).write(profile, "a".repeat(64).toByteArray())
        }

        suspend fun disconnectProfile() {
            settings.mutate { it.copy(activeServerProfileId = null, activeUserId = null, deviceId = null) }
        }

        suspend fun start(sources: List<String>, smooth: Boolean = false, queueType: String = "USER", startPositionMs: Long = 0,
            sourceContextId: String? = null, queueIndices: List<Int> = sources.indices.toList(),
            sourceOrigin: String = "ORGANIC", beforePlayback: suspend () -> Unit = {}) {
            if (original == null) { original = settings.settings.first(); settings.update(NonSecretSettings()) }
            smoothTransitions(smooth)
            main { context.stopService(Intent(context, AutPlayPlaybackService::class.java)) }
            PlaybackShutdownPersistence.awaitPending()
            context.contentResolver.call(slowUri, "reset", null, null)
            sources.forEachIndexed { index, source ->
                database.libraryDao().upsertTrackRef(UserTrackRefEntity(tracks[index], if (source == "remote") ids[9] else null,
                    null, null, "UNRESOLVED", "Lifecycle fixture", "Fixture", null, 40_000, null,
                    "LOCAL_ONLY", null, 0, 1, 1, null))
                if (source in listOf("slow", "readable", "short", "xing", "xing-short", "vault")) {
                    val uri = when (source) {
                        "vault" -> "content://$testPackage.missing/audio/${audioIds[index]}"
                        "slow" -> slowUri.toString()
                        "short" -> "content://$testPackage.readable/audio/short"
                        "xing" -> "content://$testPackage.xing/audio/${audioIds[index]}"
                        "xing-short" -> "content://$testPackage.xing/short/${audioIds[index]}"
                        else -> "content://$testPackage.readable/audio/${audioIds[index]}"
                    }
                    database.localAudioDao().upsertState(LocalAudioStateEntity(audioIds[index], tracks[index], null,
                        audioIds[index].takeIf { source == "vault" },
                        uri, false, null, null, null, null,
                        if (source.startsWith("xing")) "mp3" else "pcm_s16le",
                        if (source.startsWith("xing")) "mp3" else "wav", 128_000,
                        if (source.startsWith("xing")) 44_100 else 8_000, if (source.startsWith("xing")) 2 else 1, 40_000,
                        "AVAILABLE", "USER_IMPORT", 640_044, null, null, 1, 1))
                }
            }
            val snapshot = activate(queueIndices, queueType, sourceContextId, sourceOrigin)
            if (startPositionMs > 0) PlaybackPersistenceRepository(database).selectIdleEntry(
                snapshot, entries[0], startPositionMs, "OFF", "OFF", null, System.currentTimeMillis(),
            )
            beforePlayback()
            owner.dispatch(PlaybackCommand.StartQueue(snapshot))
            if (bindOnStart) connect()
        }

        suspend fun activate(indices: List<Int>, queueType: String = "USER", sourceContextId: String? = null,
            sourceOrigin: String = "ORGANIC"): LocalId {
            val snapshot = LocalId.random()
            if (snapshots.isNotEmpty()) indices.forEach { entries[it] = LocalId.random() }
            snapshots += snapshot.value
            PlaybackPersistenceRepository(database).activateQueue(snapshot,
                indices.map { NewPlaybackQueueEntry(entries[it], LocalId(tracks[it]), sourceOrigin, "LOCAL_THEN_VAULT") },
                queueType, sourceContextId, null, "GENERAL", System.currentTimeMillis())
            return snapshot
        }

        fun rememberSnapshot(snapshot: LocalId) { snapshots += snapshot.value }

        suspend fun switchProfile() {
            settings.update(NonSecretSettings(activeServerProfileId = profile,
                activeUserId = app.autplay.domain.UserId(ids[13]), deviceId = app.autplay.domain.DeviceId(ids[14])))
        }

        fun connect() {
            controller = MediaController.Builder(context, SessionToken(context,
                ComponentName(context, AutPlayPlaybackService::class.java))).buildAsync().get(10, TimeUnit.SECONDS)
        }
        suspend fun platformController(): android.media.session.MediaController {
            var token: android.media.session.MediaSession.Token? = null
            await {
                token = context.getSystemService(android.app.NotificationManager::class.java).activeNotifications
                    .firstNotNullOfOrNull { notification ->
                        androidx.core.os.BundleCompat.getParcelable(notification.notification.extras,
                            android.app.Notification.EXTRA_MEDIA_SESSION, android.media.session.MediaSession.Token::class.java)
                    }
                token != null
            }
            return android.media.session.MediaController(context, checkNotNull(token))
        }
        suspend fun stop() {
            main {
                controller?.release()
                controller = null
                // Serialize with Media3's main-thread foreground promotion (two Binder calls).
                context.stopService(Intent(context, AutPlayPlaybackService::class.java))
            }
            var absentSinceMs: Long? = null
            var lastStopMs = android.os.SystemClock.elapsedRealtime()
            var stopAttempts = 1
            await("service teardown settled") {
                val service = context.getSystemService(ActivityManager::class.java).getRunningServices(100)
                    .firstOrNull { it.service.className == AutPlayPlaybackService::class.java.name }
                val absent = service == null
                val now = android.os.SystemClock.elapsedRealtime()
                // A pending notification update can re-start this same foreground instance after
                // stopService. Reissue cleanup only for a confirmed started, promoted instance.
                if (service?.started == true && service.foreground && now - lastStopMs >= 250 && stopAttempts < 4) {
                    main { context.stopService(Intent(context, AutPlayPlaybackService::class.java)) }
                    lastStopMs = now
                    stopAttempts++
                }
                if (!absent) absentSinceMs = null
                else if (absentSinceMs == null) absentSinceMs = now
                // A late Media3 foreground self-start can briefly recreate the service. The next
                // fixture must not stop that instance before its stale-intent shutdown runs.
                absent && now - (absentSinceMs ?: now) >= 500
            }
        }
        fun providerCount(key: String): Int = context.contentResolver.call(slowUri, "status", null, null)?.getInt(key) ?: 0
        suspend fun smoothTransitions(enabled: Boolean) { settings.mutate { it.copy(smoothTrackTransitions = enabled) } }
        suspend fun <T> main(block: () -> T): T = withContext(Dispatchers.Main) { block() }
        suspend fun await(label: String = "condition", timeoutMs: Long = 10_000, condition: suspend () -> Boolean) {
            try {
                withTimeout(timeoutMs) { while (!condition()) delay(20) }
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                val details = main { controller?.let {
                    "entry=${it.currentMediaItemIndex} position=${it.currentPosition} duration=${it.duration} " +
                        "cutStart=${it.currentMediaItem?.clippingConfiguration?.startPositionMs} " +
                        "cutEnd=${it.currentMediaItem?.clippingConfiguration?.endPositionMs} playing=${it.isPlaying} state=${it.playbackState} " +
                        "playWhenReady=${it.playWhenReady} suppression=${it.playbackSuppressionReason} error=${it.playerError?.errorCodeName}"
                } }
                throw AssertionError("$label not reached: $details runtime=${PlaybackRuntimeState.state.value.positionMs}", timeout)
            }
        }

        suspend fun close() {
            remoteRelease.countDown()
            // Ordinary fixture cleanup must let the platform notification observe pause before
            // stopping a service that Media3 may still be promoting. Explicit stop() calls in
            // shutdown/restore tests retain their immediate teardown semantics.
            val hasPreparedPlayer = main { controller?.playbackState in listOf(Player.STATE_READY, Player.STATE_BUFFERING) }
            if (hasPreparedPlayer) {
                val platform = platformController()
                main { controller?.pause() }
                await("platform pause before cleanup") {
                    platform.playbackState?.state == android.media.session.PlaybackState.STATE_PAUSED
                }
                instrumentation.waitForIdleSync()
            }
            stop()
            PlaybackShutdownPersistence.awaitPending()
            original?.let { settings.update(it) }
            if (server != null) {
                AndroidKeystoreCredentialStore(context).clear(profile)
                val work = DeferredWorkRequest(DeferredWorkKind.SYNC, DeferredWorkSubject.Device(binding().deviceId), profile)
                WorkManager.getInstance(context).cancelUniqueWork(work.uniqueName()).await()
            }
            database.useWriterConnection { connection ->
                if (server != null) {
                    for (table in listOf("offline_journal_event", "sync_runtime_status", "sync_bootstrap_state", "sync_cursor")) {
                        connection.usePrepared("DELETE FROM $table WHERE server_profile_id = ?") {
                            it.bindText(1, profile.value)
                            it.step()
                        }
                    }
                    connection.usePrepared("DELETE FROM journal_lineage WHERE device_id = ? AND user_id = ?") {
                        it.bindText(1, binding().deviceId.value)
                        it.bindText(2, binding().userId.value)
                        it.step()
                    }
                }
                for (snapshot in snapshots) connection.usePrepared("DELETE FROM queue_snapshot WHERE queue_snapshot_id = ?") { it.bindText(1, snapshot); it.step() }
                for (track in tracks) {
                    connection.usePrepared("DELETE FROM local_mutation_outbox WHERE aggregate_local_id = ?") { it.bindText(1, track); it.step() }
                    for (history in listOf("listening_event", "recommendation_listen")) {
                        connection.usePrepared("""
                            DELETE FROM local_mutation_outbox WHERE aggregate_local_id IN
                            (SELECT listening_event_id FROM $history WHERE local_user_track_ref_id = ?)
                        """.trimIndent()) { it.bindText(1, track); it.step() }
                    }
                    for (table in listOf("track_search_content", "track_metadata_projection",
                        "user_track_preference", "listening_event", "recommendation_listen",
                        "listening_track_totals", "portable_listening_pending", "library_entry", "local_audio_state",
                        "download_intent", "user_track_ref")) {
                        connection.usePrepared("DELETE FROM $table WHERE local_user_track_ref_id = ?") { it.bindText(1, track); it.step() }
                    }
                }
            }
            server?.close()
        }
    }
}
