package app.autplay.voice

import android.content.Context
import androidx.media3.common.util.UnstableApi
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.artist.ArtistExclusions
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.MomentRepository
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.playback.QueueEditFailure
import app.autplay.application.playback.QueueEditGuard
import app.autplay.application.playback.QueueEditorRepository
import app.autplay.application.playback.collectionEntries
import app.autplay.application.recommendation.HomeFeed
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.voice.VoiceIntent
import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import app.autplay.myWaveNetworkAvailable
import app.autplay.playback.AndroidPlaybackSourceResolver
import app.autplay.playback.AndroidSourceResolution
import app.autplay.playback.PendingPlayback
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.PlaybackRuntimeState
import app.autplay.playback.SelectedAudioSource
import app.autplay.playback.ServicePlaybackSessionOwner
import app.autplay.playback.VoiceTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private typealias Choose = suspend (String, List<String>) -> Int?

@UnstableApi
internal class VoiceLibrary(
    private val context: Context,
    private val owner: ServicePlaybackSessionOwner,
    private val feed: HomeFeed? = null,
    private val hiddenEntries: (String) -> Set<String> = { emptySet() },
) {
    private val staleMessage get() = context.getString(R.string.voice_action_stale)
    private val unavailable get() = context.getString(R.string.voice_action_no_audio)
    private val cancelledMessage get() = context.getString(R.string.voice_action_cancelled)
    private val notFound get() = context.getString(R.string.voice_action_not_found)
    private val noSimilar get() = context.getString(R.string.voice_action_no_similar)

    private val app = context.applicationContext
    private val database = AutPlayRuntime.database(app)
    private val settings = applicationNonSecretSettingsStore(app)
    private val core = CoreProductRepository(database)
    private val sources = AndroidPlaybackSourceResolver.production(app, database)
    private val editor = QueueEditorRepository(database, owner)

    suspend fun execute(
        target: VoiceTarget,
        command: VoiceIntent,
        valid: () -> Boolean,
        choose: Choose,
    ): String {
        val state = PlaybackRuntimeState.state.value
        val order = target.initialOrder
        val profile = target.owner?.serverProfileId?.value
        fun current(): Boolean {
            val online = PlaybackRuntimeState.online.value
            return valid() && !online.transferring && online.otherDevice == null &&
                target.matches(PlaybackRuntimeState.state.value)
        }
        fun sameOrder() = current() && PlaybackRuntimeState.state.value.reflectedEntries == order
        if (!sameOrder() || !bound(target)) return staleMessage
        val loaded = target.queue as? ActiveQueueContext.Loaded
        val initial = QueueEditGuard(loaded?.currentEntryId, order, ::sameOrder)
        return try {
            val found = if (command is VoiceIntent.Find) {
                val search = VoiceLibrarySearch(database, target.owner, ::choiceLabel, hiddenEntries)
                val matches = withTimeoutOrNull(4000) {
                    withContext(Dispatchers.Default) { search.find(command) }
                } ?: return context.getString(R.string.voice_action_search_timeout)
                if (!sameOrder()) return staleMessage
                if (matches.items.isEmpty()) return if (matches.clipped)
                    context.getString(R.string.voice_action_search_limited) else notFound
                val choice = matches.automatic ?: run {
                    val index = choose(context.getString(R.string.voice_action_choose_item), matches.items.map {
                        if (it.momentList == null) it.label else it.label + " · " + context.getString(R.string.moments_title)
                    })
                        ?: return cancelledMessage
                    matches.items.getOrNull(index) ?: return cancelledMessage
                }
                if (!sameOrder()) return staleMessage
                val selection = withTimeoutOrNull(4000) {
                    withContext(Dispatchers.Default) { search.resolve(command, choice) }
                } ?: return notFound
                if (selection.rows.isEmpty()) return notFound
                if (!command.next) return play(target, selection, initial, ::sameOrder)
                selection
            } else null
            val queue = loaded ?: return context.getString(R.string.voice_action_no_queue)
            val entryId = queue.currentEntryId ?: return staleMessage
            val index = order.indexOf(entryId)
            if (index < 0 || !sameOrder()) return staleMessage
            val snapshot = LocalId(queue.snapshotId)
            val clear = command == VoiceIntent.Action.Clear
            val remove = command == VoiceIntent.Action.RemoveNext
            val similar = command == VoiceIntent.Action.Similar
            val remaining = order.size - index - 1
            if (remaining == 0 && (remove || clear && !PersonalWaveSession.isPersonalQueue(queue.sourceContextId))) {
                return context.getString(R.string.voice_action_no_upcoming)
            }
            val selection = if (similar) {
                withTimeoutOrNull(8000) {
                    withContext(Dispatchers.IO) {
                        SimilarTrackSearch(database, target.owner, feed, myWaveNetworkAvailable(app))
                            .choose(queue.snapshotId, target.trackId ?: return@withContext null) {
                                sameOrder() && playable(it, profile)
                            }
                    }
                } ?: return if (sameOrder()) noSimilar else staleMessage
            } else null
            val insert = when {
                found != null -> {
                    val id = found.rows.singleOrNull()?.second ?: return notFound
                    if (!playable(id, profile)) return unavailable
                    manual(id)
                }
                command == VoiceIntent.Action.AppendCurrent -> manual(target.trackId ?: return staleMessage)
                similar -> requireNotNull(selection).entry
                remove || clear -> null
                else -> return cancelledMessage
            }
            if (!sameOrder()) return staleMessage
            val expected = order.toMutableList()
            val title = when {
                clear -> {
                    expected.subList(index + 1, expected.size).clear()
                    if (PersonalWaveSession.isPersonalQueue(queue.sourceContextId)) {
                        context.getString(R.string.voice_action_clear_wave, remaining)
                    } else context.getString(R.string.voice_action_clear, remaining)
                }
                remove -> {
                    val next = expected.removeAt(index + 1)
                    val ref = database.queueDao().entry(next)?.localUserTrackRefId ?: return staleMessage
                    val track = core.trackDetail(ref, profile) ?: return staleMessage
                    val label = listOfNotNull(track.title, track.artistName).joinToString(" — ")
                    context.getString(R.string.voice_action_remove_next, label)
                }
                found != null -> {
                    expected.add(index + 1, requireNotNull(insert).queueEntryId.value)
                    context.getString(R.string.voice_action_play_next, found.label)
                }
                similar -> {
                    expected.add(index + 1, requireNotNull(insert).queueEntryId.value)
                    context.getString(R.string.voice_action_similar)
                }
                else -> {
                    expected.add(requireNotNull(insert).queueEntryId.value)
                    context.getString(R.string.voice_action_appended)
                }
            }
            val ordered = clear || remove || found != null
            val changeModes = ordered && (state.shuffleEnabled || state.repeatMode != "OFF")
            fun modesMatch(shuffle: Boolean, repeat: String) = sameOrder() && PlaybackRuntimeState.state.value.let {
                it.shuffleEnabled == shuffle && it.repeatMode == repeat
            }
            if (!modesMatch(state.shuffleEnabled, state.repeatMode)) return staleMessage
            if (clear || changeModes) {
                val question = if (changeModes) context.getString(R.string.voice_action_change_modes, title) else title
                if (choose(question, listOf(context.getString(R.string.voice_action_confirm))) != 0) return cancelledMessage
            }
            if (!modesMatch(state.shuffleEnabled, state.repeatMode) || !bound(target)) return staleMessage
            if (changeModes) {
                val active = database.queueDao().activeSnapshotOnce() ?: return staleMessage
                if (active.queueSnapshotId != queue.snapshotId || active.serverProfileId != profile ||
                    active.queueType != queue.queueType) return staleMessage
                initial.verify(active.currentEntryId, ids(queue.snapshotId))
                if (state.shuffleEnabled && !PendingPlayback.send(owner,
                        PendingPlayback(target, PlaybackCommand.SetShuffleEnabled(false), ::sameOrder))) return staleMessage
                if (!modesMatch(false, state.repeatMode)) return staleMessage
                if (state.repeatMode != "OFF" && !PendingPlayback.send(owner,
                        PendingPlayback(target, PlaybackCommand.SetRepeatMode("OFF"), ::sameOrder))) return staleMessage
            }
            val guard = QueueEditGuard(entryId, order) {
                if (ordered) modesMatch(false, "OFF") else modesMatch(state.shuffleEnabled, state.repeatMode)
            }
            try {
                BindingAuthorityWriteGate.serialized {
                    if (!bound(target)) throw QueueEditFailure("QUEUE_PROFILE_MISMATCH")
                    when {
                        remove -> editor.removeUpcoming(LocalId(order[index + 1]), profile, snapshot, guard)
                        clear -> editor.clearUpcoming(profile, snapshot, guard)
                        command == VoiceIntent.Action.AppendCurrent -> editor.addToEnd(requireNotNull(insert), profile, snapshot, guard)
                        else -> editor.addNext(requireNotNull(insert), profile, snapshot, guard, selection?.stillEligible)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (stale: QueueEditFailure) {
                throw stale
            } catch (error: Exception) {
                // startService can fail after commit. Never repeat the Room edit.
                if (ids(queue.snapshotId) != expected) throw error
                return context.getString(R.string.voice_action_queue_update_unconfirmed)
            }
            val reflected = withTimeoutOrNull(3000) {
                PlaybackRuntimeState.state.first { it.queueSnapshotId == queue.snapshotId && it.reflectedEntries == expected }
            }
            if (reflected == null) return if (ids(queue.snapshotId) == expected)
                context.getString(R.string.voice_action_queue_update_unconfirmed) else staleMessage
            if (!similar) return when {
                clear -> context.getString(R.string.voice_action_cleared)
                remove -> context.getString(R.string.voice_action_removed)
                found != null -> context.getString(R.string.voice_action_next, found.label)
                else -> title
            }
            val added = requireNotNull(insert)
            suspend fun afterFailedSelection(): String {
                if (!bound(target)) return staleMessage
                val active = database.queueDao().activeSnapshotOnce()
                if (active?.queueSnapshotId != queue.snapshotId || active.serverProfileId != profile) return staleMessage
                val row = database.queueDao().entry(added.queueEntryId.value)
                return if (row?.queueSnapshotId == queue.snapshotId && row.localUserTrackRefId == added.trackRefId.value)
                    context.getString(R.string.voice_action_added_unconfirmed) else context.getString(R.string.voice_action_gone)
            }
            if (!current() || !bound(target) ||
                !database.libraryDao().wavePlaybackAllowed(profile ?: "legacy-unscoped", added.trackRefId.value) ||
                ArtistExclusions(database).blockedTracks(profile, listOf(added.trackRefId.value)).isNotEmpty() ||
                !current() || PlaybackRuntimeState.state.value.reflectedEntries != expected) return afterFailedSelection()
            if (!dispatchCommitted(PlaybackCommand.SelectQueueEntry(snapshot, added.queueEntryId,
                    LocalId(entryId), target.selection))) return afterFailedSelection()
            val selected = withTimeoutOrNull(4000) {
                PlaybackRuntimeState.state.first { it.queueSnapshotId == queue.snapshotId &&
                    it.queueEntryId == added.queueEntryId.value && it.isPlaying && it.unavailableReason == null }
            }
            if (selected == null) afterFailedSelection()
            else context.getString(R.string.voice_action_similar_selected, selected.title.orEmpty())
        } catch (_: QueueEditFailure) {
            staleMessage
        }
    }

    private fun choiceLabel(kind: VoiceIntent.Kind, label: String, durationMs: Long?): String = when (kind) {
        VoiceIntent.Kind.Track -> if (durationMs == null) context.getString(R.string.voice_action_track, label)
            else context.getString(R.string.voice_action_track_duration, label, durationMs / 1000)
        VoiceIntent.Kind.Artist -> context.getString(R.string.voice_action_artist, label)
        VoiceIntent.Kind.Album -> context.getString(R.string.voice_action_album, label)
        VoiceIntent.Kind.Playlist -> context.getString(R.string.voice_action_playlist, label)
        VoiceIntent.Kind.Favorites -> context.getString(R.string.voice_action_favorites)
        VoiceIntent.Kind.Any -> label
    }

    private suspend fun ids(snapshot: String) =
        database.queueDao().entries(snapshot, QueueEditorRepository.MAX_QUEUE_ENTRIES).map { it.queueEntryId }

    // Delivery can fail after a successful transaction. The caller reports the persisted state once.
    private suspend fun dispatchCommitted(command: PlaybackCommand): Boolean = try {
        owner.dispatch(command)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        false
    }

    private suspend fun bound(target: VoiceTarget) = settings.settings.first().let { active ->
        !active.accountSignedOut && active.activeServerProfileId == target.owner?.serverProfileId &&
            active.activeUserId == target.owner?.userId && (target.owner == null || active.deviceId == target.owner.deviceId)
    }

    private fun manual(id: String) = NewPlaybackQueueEntry(LocalId.random(), LocalId(id), "LIBRARY", "LOCAL_THEN_VAULT")

    private suspend fun playable(id: String, profile: String?): Boolean {
        val track = database.libraryDao().trackRef(id) ?: return false
        if (track.serverProfileId != (profile ?: "legacy-unscoped") || track.deletedAtMs != null) return false
        val source = sources.resolve(LocalId(id), System.currentTimeMillis()) as? AndroidSourceResolution.Available ?: return false
        return source.value.source != SelectedAudioSource.VAULT_STREAM || myWaveNetworkAvailable(app)
    }

    private suspend fun play(
        target: VoiceTarget,
        selection: LibrarySelection,
        guard: QueueEditGuard,
        current: () -> Boolean,
    ): String {
        val profile = target.owner?.serverProfileId?.value
        val replacement = core.ordinaryPlaybackReplacementGuard(profile) ?: return staleMessage
        val previous = target.queue as? ActiveQueueContext.Loaded
        if (!current() || replacement.snapshotId != previous?.snapshotId || replacement.queueType != previous?.queueType) return staleMessage
        if (selection.rows.size !in 1..QueueEditorRepository.MAX_QUEUE_ENTRIES) return unavailable
        val snapshot = LocalId.random()
        val type = if (selection.playlist) "PLAYLIST" else "LIBRARY"
        val first = withTimeoutOrNull(8000) {
            selection.rows.indices.firstOrNull { current() && playable(selection.rows[it].second, profile) }
        } ?: return unavailable
        val moments = selection.moments
        val entries = if (moments == null) withContext(Dispatchers.Default) {
            collectionEntries(selection.rows, type, snapshot, selection.album)
        } else emptyList()
        val start = BindingAuthorityWriteGate.serialized {
            if (!bound(target) || !current()) throw QueueEditFailure("QUEUE_PROFILE_MISMATCH")
            val checked = replacement.copy(editGuard = guard)
            if (moments != null) {
                MomentRepository(database, profile ?: "legacy-unscoped")
                    .activate(snapshot, moments.rows[first], moments, checked)
            } else {
                PlaybackPersistenceRepository(database).activateQueue(snapshot, entries, type, selection.collection,
                    profile, "GENERAL", System.currentTimeMillis(), startEntryId = entries[first].queueEntryId,
                    ordinaryReplacementGuard = checked, startsFromFavorites = selection.favorites)
                entries[first].queueEntryId
            }
        }
        if (!bound(target) || !current()) return context.getString(R.string.voice_action_queue_start_cancelled)
        if (!dispatchCommitted(PlaybackCommand.StartQueue(snapshot)))
            return context.getString(R.string.voice_action_queue_start_unconfirmed)
        val response = withTimeoutOrNull(5000) {
            PlaybackRuntimeState.state.first { it.queueSnapshotId == snapshot.value &&
                it.queueEntryId == start.value && it.isPlaying && it.unavailableReason == null }
        }
        return if (response == null) context.getString(R.string.voice_action_queue_start_unconfirmed)
            else context.getString(R.string.voice_action_playing, selection.label)
    }
}
