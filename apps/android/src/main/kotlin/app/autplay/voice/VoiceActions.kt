package app.autplay.voice

import android.content.Context
import androidx.media3.common.util.UnstableApi
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.artist.ArtistExclusions
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.playback.QueueEditFailure
import app.autplay.application.playback.QueueEditGuard
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.voice.VoiceIntent
import app.autplay.application.voice.VoiceIntent.Action
import app.autplay.application.voice.VoiceIntent.Transport
import app.autplay.applyPlaybackDislike
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import app.autplay.myWaveNetworkAvailable
import app.autplay.playback.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

@UnstableApi
internal class VoiceActions(
    private val context: Context,
    private val owner: ServicePlaybackSessionOwner,
    private val wave: PersonalWaveQueue,
    private val feed: app.autplay.application.recommendation.HomeFeed?,
    private val hiddenEntries: (String) -> Set<String>,
) {
    private val db = AutPlayRuntime.database(context)
    private val store = applicationNonSecretSettingsStore(context)

    private suspend fun authorized(target: VoiceTarget): Boolean {
        val settings = store.settings.first()
        return !settings.accountSignedOut && target.owner?.userId == settings.activeUserId &&
            target.owner?.serverProfileId == settings.activeServerProfileId &&
            (target.owner == null || target.owner.deviceId == settings.deviceId)
    }

    suspend fun execute(
        target: VoiceTarget,
        command: VoiceIntent,
        valid: () -> Boolean,
        choose: suspend (String, List<String>) -> Int?,
    ): String {
        val profile = target.owner?.serverProfileId?.value
        fun current() = valid() && target.matches(PlaybackRuntimeState.state.value)
        if (!authorized(target) || !current()) return context.getString(R.string.voice_action_profile_queue_changed)
        if (PlaybackRuntimeState.online.value.let { it.otherDevice != null || it.transferring })
            return context.getString(R.string.voice_action_other_device)
        return when (command) {
            is Transport -> {
                if (target.queue !is ActiveQueueContext.Loaded) return context.getString(R.string.voice_action_no_track)
                val accepted = PendingPlayback.send(owner, PendingPlayback(target, command.playbackCommand(), valid))
                if (!accepted) return context.getString(R.string.voice_action_unconfirmed)
                when (command) {
                    Transport.Pause -> context.getString(R.string.voice_action_paused)
                    Transport.Resume -> context.getString(R.string.voice_action_resumed)
                    Transport.Next, Transport.Previous -> PlaybackRuntimeState.state.value.title
                        ?: context.getString(R.string.voice_action_switched)
                    Transport.RepeatOne -> context.getString(R.string.voice_action_repeat_one)
                    Transport.RepeatOnce -> context.getString(R.string.voice_action_repeat_once)
                    Transport.RepeatOff -> context.getString(R.string.voice_action_repeat_off)
                    Transport.Shuffle -> context.getString(R.string.voice_action_shuffle_on)
                    Transport.Ordered -> context.getString(R.string.voice_action_ordered)
                }
            }
            Action.Like, Action.Unlike, Action.Dislike -> rate(target, command as Action, valid)
            Action.StartWave -> {
                val guard = CoreProductRepository(db).ordinaryPlaybackReplacementGuard(profile)
                    ?: return context.getString(R.string.voice_action_queue_unavailable)
                val loaded = target.queue as? ActiveQueueContext.Loaded
                fun unchanged() = current() && PlaybackRuntimeState.state.value.reflectedEntries == target.initialOrder
                if (!unchanged() || guard.snapshotId != loaded?.snapshotId || guard.queueType != loaded?.queueType)
                    return context.getString(R.string.voice_action_queue_changed)
                val edit = QueueEditGuard(loaded?.currentEntryId, target.initialOrder, ::unchanged)
                val id = try {
                    wave.start(target.owner, guard.copy(editGuard = edit), myWaveNetworkAvailable(context), ::unchanged) { user, session ->
                        AutPlayRuntime.serverFeatures(context, user).startWave(session)
                    }
                } catch (_: QueueEditFailure) {
                    return context.getString(R.string.voice_action_queue_changed)
                } ?: return context.getString(R.string.voice_action_wave_empty)
                if (!authorized(target) || !unchanged()) return context.getString(R.string.voice_action_start_cancelled)
                owner.dispatch(PlaybackCommand.StartQueue(id))
                val started = withTimeoutOrNull(5000) {
                    PlaybackRuntimeState.state.first { it.queueSnapshotId == id.value && it.playWhenReady }
                }
                if (started == null) context.getString(R.string.voice_action_start_unconfirmed)
                else context.getString(R.string.voice_action_wave_title, started.title.orEmpty())
            }
            Action.Exclude -> {
                val id = target.trackId ?: return context.getString(R.string.voice_action_no_track)
                val exclusions = ArtistExclusions(db)
                val candidates = exclusions.artists(profile, id)
                if (candidates.isEmpty()) return context.getString(R.string.voice_action_artist_unverified)
                val artist = if (candidates.size == 1) candidates.first() else {
                    val index = choose(context.getString(R.string.voice_action_choose_artist), candidates.map { it.name })
                        ?: return context.getString(R.string.voice_action_cancelled)
                    candidates[index]
                }
                val prompt = if (artist.portable) context.getString(R.string.voice_action_exclude_account, artist.name)
                    else context.getString(R.string.voice_action_exclude_device, artist.name)
                if (choose(prompt, listOf(context.getString(R.string.voice_action_exclude))) != 0)
                    return context.getString(R.string.voice_action_cancelled)
                if (artist !in exclusions.artists(profile, id) || !authorized(target) || !current())
                    return context.getString(R.string.voice_action_track_profile_changed)
                exclusions.saveAndSchedule(context, profile, artist, true, ::current)
                context.getString(R.string.voice_action_excluded, artist.name)
            }
            is VoiceIntent.Volume -> error("VOLUME_ALREADY_HANDLED")
            else -> VoiceLibrary(context, owner, feed, hiddenEntries).execute(target, command, valid, choose)
        }
    }

    private suspend fun rate(target: VoiceTarget, command: Action, valid: () -> Boolean): String {
        val id = target.trackId ?: return context.getString(R.string.voice_action_no_track)
        val queue = target.queue as? ActiveQueueContext.Loaded ?: return context.getString(R.string.voice_action_no_queue)
        val entry = queue.currentEntryId ?: return context.getString(R.string.voice_action_no_track)
        val before = db.libraryDao().preference(id)?.preference ?: "NEUTRAL"
        val desired = when (command) {
            Action.Like -> "LIKED"
            Action.Dislike -> "DISLIKED"
            else -> "NEUTRAL"
        }
        if (before == desired || command == Action.Unlike && before != "LIKED")
            return context.getString(R.string.voice_action_rating_unchanged)
        val library = LibraryVerticalSliceRepository(db, syncScheduler = AutPlayRuntime.syncScheduler(context))
        val now = PlaybackRuntimeState.state.value
        if (!target.matches(now) || !valid()) return context.getString(R.string.voice_action_track_changed)
        val advance = command == Action.Dislike && now.playWhenReady && !now.ended
        var skipped = false
        var saved = false
        applyPlaybackDislike(
            advance = {
                if (advance) skipped = PendingPlayback.send(owner,
                    PendingPlayback(target, PlaybackCommand.NextIfCurrent(LocalId(entry)), valid))
            },
            record = {
                check(valid() && authorized(target))
                app.autplay.data.security.BindingAuthorityWriteGate.serialized {
                    // Only a confirmed skip allows the original entry to have changed.
                    check(authorized(target) && valid() && (skipped || target.matches(PlaybackRuntimeState.state.value)))
                    library.setPlaybackPreference(target.owner, LocalId(id), LocalId.random(), desired,
                        null, System.currentTimeMillis(), onlyIfLiked = command == Action.Unlike)
                }
                saved = true
            },
            reportError = {},
        )
        val result = if (saved) context.getString(R.string.voice_action_rating_saved)
            else context.getString(R.string.voice_action_rating_failed)
        return when {
            skipped -> context.getString(R.string.voice_action_rating_skipped, result)
            advance -> context.getString(R.string.voice_action_rating_skip_unconfirmed, result)
            else -> result
        }
    }
}
