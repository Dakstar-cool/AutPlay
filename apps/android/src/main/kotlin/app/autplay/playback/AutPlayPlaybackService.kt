package app.autplay.playback

import app.autplay.data.local.withDatabaseTimeoutOrNull
import app.autplay.application.library.names
import app.autplay.application.library.decoded
import app.autplay.application.library.TrackMetadata
import app.autplay.application.library.TrackMetadataRepository
import app.autplay.data.local.entity.UserTrackRefEntity

import android.content.Intent
import androidx.core.net.toUri
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionError
import app.autplay.waveConnections
import app.autplay.domain.wave.WavePrefetchMode
import app.autplay.AutPlayRuntime
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.artist.artistScope
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.OnlinePlaybackCheckpoint
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.playback.PortablePlaybackEntry
import app.autplay.application.recommendation.AlbumWave
import app.autplay.application.search.VaultSearchProjector
import app.autplay.application.search.VaultSearchResult
import app.autplay.application.playback.RestoredPlaybackQueue
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import app.autplay.application.wave.WavePlaybackAnchor
import app.autplay.domain.wave.DriftAction
import app.autplay.domain.wave.WaveDriftDecision
import app.autplay.domain.wave.WaveDriftMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture

/** Background player/session owner with bounded Room checkpoints and lazy source preflight. */
@UnstableApi
class AutPlayPlaybackService : MediaSessionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateMutex = Mutex()
    private lateinit var player: ExoPlayer
    private lateinit var mediaSession: MediaSession
    private lateinit var persistence: PlaybackPersistenceRepository
    private lateinit var libraryRepository: LibraryVerticalSliceRepository
    private lateinit var sourceResolver: AndroidPlaybackSourceResolver
    private var restored: RestoredPlaybackQueue? = null
    private var logicalSession: LogicalListeningCheckpoint? = null
    private var observedPlaybackStartedAtMs: Long? = null
    private var uncommittedPlaybackDeltaMs = 0L
    private var shuffleSeed: Long? = null
    private var scheduledPlayJob: kotlinx.coroutines.Job? = null
    private var waveDriftJob: Job? = null
    private var waveSpeedResetJob: Job? = null
    private var waveAnchor: WavePlaybackAnchor? = null
    private var waveSynchronizationDegraded = false
    private var sleepTimerJob: kotlinx.coroutines.Job? = null
    private var sleepTimerDeadlineElapsedRealtimeMs: Long? = null
    private var stopAfterQueueEntryId: String? = null
    private var sleepTimerGeneration = 0L
    private var queueGeneration = 0L
    private var waveExtensionJob: Job? = null
    private var waveAdvancePastMissingEntry: String? = null
    private var queueRestoreRequest = 0L
    private val resolutionJobs = mutableMapOf<String, Job>()
    private val resolvedQueueEntryIds = mutableSetOf<String>()
    private var queueEntryIndices: Map<String, Int> = emptyMap()
    private var lastPlayerMetrics: PlayerMetricsSnapshot? = null
    private var pendingTransitionMetrics: PlayerMetricsSnapshot? = null
    private val metadataTrack = MutableStateFlow<String?>(null)
    private val notificationTarget = MutableStateFlow<Pair<String?, String?>>(null to null)
    private val queueHasSuccessor = MutableStateFlow(false)
    private var smoothTrackTransitions = false
    private var repeatOnceEntry: String? = null
    private var personalWavePreload = false
    private val sourceTimelines = mutableMapOf<String, PlaybackSourceTimeline>()
    private val recovery = PlaybackRecoveryPolicy()
    private var activePlaybackProfileId: String? = null
    private val audioPreferences = PlaybackAudioPreferences()

    private var accountSignedOut: Boolean? = null
    private var onlineBinding: ClientEventBinding? = null
    private lateinit var onlinePlayback: OnlinePlaybackDevice

    override fun onCreate() {
        super.onCreate()
        val database = AutPlayRuntime.database(applicationContext)
        libraryRepository = LibraryVerticalSliceRepository(database, syncScheduler = AutPlayRuntime.syncScheduler(applicationContext))
        persistence = PlaybackPersistenceRepository(
            database,
            LibraryVerticalSliceRepository(
                database,
                syncScheduler = AutPlayRuntime.syncScheduler(applicationContext),
            ),
        )
        sourceResolver = AndroidPlaybackSourceResolver.production(applicationContext, database)
        player = ExoPlayer.Builder(this, PlaybackRenderersFactory(this, audioPreferences))
            .setMediaSourceFactory(PlaybackMediaSourceFactory.create(this, ::onSourceTimeline))
            .setLoadControl(PlaybackTransitions.loadControl())
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .also {
                // Media3 schedules one successor only after the current item is buffered.
                // This is a bounded sample preload, never a full-file download before play.
                it.setPreloadConfiguration(ExoPlayer.PreloadConfiguration(0))
                it.addListener(PlayerListener())
            }
        onlinePlayback = OnlinePlaybackDevice(
            scope = scope,
            binding = { onlineBinding },
            queueId = ::onlinePersonalQueueId,
            connected = { app.autplay.myWaveNetworkAvailable(applicationContext) },
            now = SystemClock::elapsedRealtime,
            wantsPlayback = { player.playWhenReady && player.playbackState != Player.STATE_ENDED },
            pause = player::pause,
            play = ::resumeSelectedTrack,
            checkpoint = ::onlineCheckpoint,
            applyCheckpoint = ::applyOnlineCheckpoint,
            call = { owner, action, lease, checkpoint ->
                AutPlayRuntime.serverFeatures(applicationContext, owner).onlinePlayback(action, lease, checkpoint)
            },
            publish = { PlaybackRuntimeState.online.value = it },
        )
        scope.launch { onlinePlayback.monitor() }
        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(PlaybackNotification.sessionActivity(this))
            .setMediaButtonPreferences(PlaybackNotification.buttons(this, null, null, false))
            .setCallback(AutPlaySessionCallback(packageName, ::handleNotificationFeedback, canUseAccount = { accountSignedOut == false },
                interceptEndedPlay = {
                    if (!player.playWhenReady && onlinePlayback.requiresAuthorization()) {
                        onlinePlayback.start()
                        true
                    } else resumeEndedWave()
                }) { command ->
                if (command == Player.COMMAND_STOP || (command == Player.COMMAND_PLAY_PAUSE && player.playWhenReady)) {
                    onlinePlayback.cancelStart()
                    waveAdvancePastMissingEntry = null
                }
                if (command == Player.COMMAND_STOP || command == Player.COMMAND_PLAY_PAUSE ||
                    command == Player.COMMAND_SET_MEDIA_ITEM || command == Player.COMMAND_CHANGE_MEDIA_ITEMS ||
                    command == Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM || command == Player.COMMAND_SEEK_TO_MEDIA_ITEM ||
                    command == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM || command == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) recovery.cancel()
            })
            .build()
        scope.launch {
            notificationTarget.collectLatest { (entryId, id) ->
                mediaSession.setMediaButtonPreferences(PlaybackNotification.buttons(this@AutPlayPlaybackService, entryId, null, false))
                if (id == null) return@collectLatest
                val ref = withContext(Dispatchers.IO) { database.libraryDao().trackRef(id) } ?: return@collectLatest
                combine(database.libraryDao().observePreference(id), applicationNonSecretSettingsStore(applicationContext).settings, queueHasSuccessor) { preference, settings, hasNext ->
                    val owned = !settings.accountSignedOut && ref.deletedAtMs == null && ref.serverProfileId == (settings.activeServerProfileId?.value ?: "legacy-unscoped")
                    val libraryNext = owned && !hasNext &&
                        !app.autplay.application.recommendation.PersonalWaveSession.isPersonalQueue(restored?.snapshot?.sourceContextId) &&
                        restored?.snapshot?.queueType in ORDINARY_QUEUE_TYPES &&
                        database.libraryDao().nextPlayableLibraryTrack(ref.serverProfileId, id, settings.activeServerProfileId != null) != null
                    Triple(preference?.preference, owned, libraryNext)
                }.collectLatest { (preference, owned, libraryNext) ->
                    stateMutex.withLock {
                        val item = player.currentMediaItem ?: return@withLock
                        if (item.mediaId != entryId || item.mediaMetadata.extras?.getString("local_user_track_ref_id") != id) return@withLock
                        mediaSession.setMediaButtonPreferences(PlaybackNotification.buttons(this@AutPlayPlaybackService, item.mediaId, preference, owned, libraryNext))
                    }
                }
            }
        }
        scope.launch { restoreQueue(autoplay = false) }
        val playbackSettings = applicationNonSecretSettingsStore(applicationContext).settings
        scope.launch {
            metadataTrack.collectLatest { trackId ->
                val profile = restored?.snapshot?.serverProfileId ?: return@collectLatest
                if (trackId == null) return@collectLatest
                database.localAudioDao().observeDownloadedTrack(trackId, profile).first { it }
                stateMutex.withLock {
                    val queue = restored ?: return@withLock
                    val item = player.currentMediaItem ?: return@withLock
                    if (queue.snapshot.serverProfileId != profile ||
                        item.mediaMetadata.extras?.getString("local_user_track_ref_id") != trackId ||
                        !currentUnavailableReason().isMissingPlaybackAudio()) return@withLock
                    resolvedQueueEntryIds.remove(item.mediaId)
                    player.replaceMediaItem(player.currentMediaItemIndex, placeholder(item.mediaId))
                    scheduleQueueResolution(queue, queueGeneration)
                }
            }
        }
        scope.launch {
            val catalog = RoomArtistCatalogPort(database)
            val repository = CoreProductRepository(database)
            val cache = AutPlayRuntime.artistPages(applicationContext)
            val audibleTrack = PlaybackRuntimeState.state.map { state ->
                state.localUserTrackRefId.takeIf { state.isPlaying }
            }.distinctUntilChanged()
            combine(audibleTrack, playbackSettings) { trackId, settings ->
                if (trackId == null || settings.accountSignedOut) return@combine null
                val owner = settings.activeServerProfileId?.let { profile ->
                    val user = settings.activeUserId ?: return@combine null
                    val device = settings.deviceId ?: return@combine null
                    ClientEventBinding(user, device, profile)
                }
                trackId to owner
            }.distinctUntilChanged().collectLatest { target ->
                val (trackId, owner) = target ?: return@collectLatest
                val profile = owner?.serverProfileId?.value
                try {
                    val ref = database.libraryDao().trackRef(trackId) ?: return@collectLatest
                    if (ref.deletedAtMs != null || ref.serverProfileId != (profile ?: "legacy-unscoped")) return@collectLatest
                    withDatabaseTimeoutOrNull(ARTIST_PREFETCH_TIMEOUT_MS) {
                        val queue = restored?.entries.orEmpty()
                        val upcoming = upcomingQueueIndices(queue.size, 25).drop(1)
                            .map { queue[it].localUserTrackRefId }
                        val artists = linkedMapOf<app.autplay.application.artist.ArtistKey, app.autplay.application.artist.ArtistSummary>()
                        for (id in (listOf(trackId) + upcoming).distinct()) {
                            val artist = catalog.observeTrackArtists(artistScope(profile), id).first().firstOrNull()
                                ?: continue
                            artists.putIfAbsent(artist.key, artist)
                            if (artists.size == 1 + MAX_PREFETCH_ARTISTS) break
                        }
                        for (artist in artists.values) cache.load(repository, catalog, owner, artist.key, profile)
                        artists.values.toList()
                    }.orEmpty().takeIf { it.isNotEmpty() && owner != null && app.autplay.myWaveNetworkAvailable(applicationContext) }
                        ?.let { artists ->
                            kotlinx.coroutines.coroutineScope {
                                for (artist in artists) launch(kotlinx.coroutines.Dispatchers.IO) {
                                    app.autplay.warmArtistCatalogue(applicationContext, requireNotNull(owner), artist)
                                }
                            }
                        }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Optional local preload. Opening the page can retry through the same cache.
                }
            }
        }
        scope.launch {
            playbackSettings.collectLatest { settings ->
                stateMutex.withLock {
                    accountSignedOut = settings.accountSignedOut
                    if (accountSignedOut == true) { recovery.cancel(); scheduledPlayJob?.cancel(); cancelWaveSynchronization(); player.pause() }
                    onlineBinding = if (settings.accountSignedOut == true) null else settings.activeServerProfileId?.let { profile ->
                        val user = settings.activeUserId ?: return@let null
                        val device = settings.deviceId ?: return@let null
                        ClientEventBinding(user, device, profile)
                    }
                    val profileId = settings.activeServerProfileId?.value
                    if (activePlaybackProfileId != profileId) recovery.cancel()
                    activePlaybackProfileId = profileId
                    audioPreferences.value = settings.playbackAudio
                    if (smoothTrackTransitions != settings.smoothTrackTransitions) {
                        smoothTrackTransitions = settings.smoothTrackTransitions
                        updatePreloadConfiguration()
                    }
                }
            }
        }
        scope.launch {
            combine(playbackSettings, waveConnections(getSystemService(android.net.ConnectivityManager::class.java))) { settings, link ->
                link.prefetch(settings.downloadOnMeteredNetwork) != WavePrefetchMode.OFF
            }.distinctUntilChanged().collectLatest { preload ->
                stateMutex.withLock {
                    personalWavePreload = preload
                    updatePreloadConfiguration()
                }
            }
        }
        scope.launch {
            val playingAlbum = PlaybackRuntimeState.state.map { state -> state.queueSnapshotId.takeIf { state.isPlaying } }
                .distinctUntilChanged()
            val connection = waveConnections(getSystemService(android.net.ConnectivityManager::class.java))
            val cache = PlaybackMediaSourceFactory.cachedVault(applicationContext)
            combine(playingAlbum, playbackSettings, connection) { snapshotId, settings, link ->
                snapshotId.takeIf { link.prefetch(settings.downloadOnMeteredNetwork) != WavePrefetchMode.OFF }
            }.distinctUntilChanged().collectLatest { snapshotId ->
                val queue = restored?.takeIf { it.snapshot.queueSnapshotId == snapshotId } ?: return@collectLatest
                if (PersonalWaveSession.albumOf(queue.snapshot.sourceContextId) == null) return@collectLatest
                val upcoming = upcomingQueueIndices(queue.entries.size, queue.entries.size).drop(1)
                    .map { queue.entries[it] }.filter { it.sourceOrigin == "LIBRARY" }
                // Cache a small prefix of each remaining album track through the ordinary playback cache.
                for (entry in upcoming.distinctBy { it.localUserTrackRefId }) {
                    try {
                        withTimeoutOrNull(8_000) {
                            val source = sourceResolver.resolve(LocalId(entry.localUserTrackRefId), System.currentTimeMillis())
                            val vault = (source as? AndroidSourceResolution.Available)?.value
                                ?.takeIf { it.source == SelectedAudioSource.VAULT_STREAM }
                            vault?.let { warmStreamPrefix(cache, it.runtimeUri) }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Each track can still resolve when it becomes current.
                    }
                }
            }
        }
        scope.launch {
            val metadataRepository = TrackMetadataRepository(applicationContext)
            metadataTrack.collectLatest { id ->
                val item = player.currentMediaItem ?: return@collectLatest
                val uri = item.localConfiguration?.uri ?: return@collectLatest
                if (id == null || uri.scheme != AndroidPlaybackSourceResolver.VAULT_SCHEME ||
                    item.mediaMetadata.extras?.getString("local_user_track_ref_id") != id) return@collectLatest
                val settings = applicationNonSecretSettingsStore(applicationContext).settings.first()
                val profile = settings.activeServerProfileId ?: return@collectLatest
                if (settings.accountSignedOut || profile.value != uri.authority) return@collectLatest
                val binding = ClientEventBinding(settings.activeUserId ?: return@collectLatest,
                    settings.deviceId ?: return@collectLatest, profile)
                try {
                    val api = AutPlayRuntime.serverFeatures(applicationContext, binding)
                    metadataRepository.loadForPlayback(profile.value, id, api::trackMetadata, api::metadataArtwork)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Optional description fetch. Room observation and durable sync stay active.
                }
            }
        }
        scope.launch {
            metadataTrack.collectLatest { id ->
                if (id == null) return@collectLatest
                val ref = withContext(Dispatchers.IO) { database.libraryDao().trackRef(id) } ?: return@collectLatest
                combine(database.trackMetadataDao().observe(ref.serverProfileId, id),
                    database.trackMetadataDao().observeArtwork(ref.serverProfileId, id)) { metadata, art -> metadata to art }
                    .distinctUntilChanged()
                    .collectLatest { (metadata, art) ->
                        val description = metadata?.decoded()
                        val names = description.names(ref.rawTitle, ref.rawArtist)
                        val bytes = withContext(Dispatchers.IO) { readArtwork(art?.filePath) }
                        stateMutex.withLock {
                            val item = player.currentMediaItem ?: return@withLock
                            if (item.mediaMetadata.extras?.getString("local_user_track_ref_id") != id) return@withLock
                            val updated = item.mediaMetadata.buildUpon()
                                .setTitle(names.title)
                                .setArtist(names.artist)
                                .setAlbumTitle(mediaText(description, "album", ref.rawAlbum))
                                .setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()
                            if (updated != item.mediaMetadata) {
                                // Preserve the URI, position and listening session: only description changes.
                                player.replaceMediaItem(player.currentMediaItemIndex, item.buildUpon().setMediaMetadata(updated).build())
                                publishRuntimeState(title = updated.title?.toString())
                            }
                        }
                    }
            }
        }
        scope.launch {
            val connectivity = getSystemService(android.net.ConnectivityManager::class.java)
            var lastPosition = -1L
            while (isActive) {
                delay(1_000)
                stateMutex.withLock {
                    val position = sourcePositionMs()
                    val ticket = recovery.tick(
                        recoveryOwner(), SystemClock.elapsedRealtime(), position,
                        player.playWhenReady, player.playbackState == Player.STATE_BUFFERING,
                        player.isPlaying && position > lastPosition, connectivity.activeNetwork != null,
                    )
                    lastPosition = position
                    if (recovery.takeExhaustion()) {
                        player.pause()
                        player.stop()
                        publishRuntimeState(unavailableReason = "NETWORK_RECOVERY_EXHAUSTED")
                    }
                    if (ticket != null) {
                        // Re-read after suspension: profile switches and queued commands revoke ownership.
                        if (ticket.owner == recoveryOwner() && recovery.owns(ticket) && player.playWhenReady) {
                            logicalSession?.let { checkpointCurrent(it, ticket.positionMs) }
                            val settings = applicationNonSecretSettingsStore(applicationContext).settings.first()
                            if (ticket.owner == recoveryOwner() && recovery.owns(ticket) && player.playWhenReady &&
                                settings.activeServerProfileId?.value == ticket.owner.profileId) {
                                // stop/prepare retain the current period and position without a synthetic seek.
                                player.stop()
                                player.prepare()
                            }
                        } else recovery.cancel()
                    }
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(PERIODIC_CHECKPOINT_MS)
                stateMutex.withLock {
                    if (player.isPlaying) {
                        logicalSession?.let { checkpointCurrent(it, sourcePositionMs()) }
                    }
                    publishRuntimeState()
                }
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = mediaSession

    /** Capture the rated entry before any navigation or asynchronous Room work. */
    private fun handleNotificationFeedback(action: String, expectedEntryId: String?): ListenableFuture<SessionResult> {
        val item = player.currentMediaItem
        val trackId = item?.mediaMetadata?.extras?.getString("local_user_track_ref_id")
        if (item == null || trackId == null || expectedEntryId != item.mediaId) {
            return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
        }
        val result = SettableFuture.create<SessionResult>()
        val job = scope.launch {
            try {
                var nextSnapshot: LocalId? = null
                stateMutex.withLock {
                    if (player.currentMediaItem?.mediaId != expectedEntryId) {
                        result.set(SessionResult(SessionError.ERROR_INVALID_STATE))
                        return@withLock
                    }
                    val settings = applicationNonSecretSettingsStore(applicationContext).settings.first()
                    val binding = settings.activeUserId?.let { user ->
                        val device = settings.deviceId ?: return@let null
                        val profile = settings.activeServerProfileId ?: return@let null
                        ClientEventBinding(user, device, profile)
                    }
                    val database = AutPlayRuntime.database(applicationContext)
                    val ref = database.libraryDao().trackRef(trackId)
                    if (ref == null || ref.deletedAtMs != null || ref.serverProfileId != (binding?.serverProfileId?.value ?: "legacy-unscoped")) {
                        result.set(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
                        return@withLock
                    }
                    if (action == PlaybackNotification.ACTION_LIBRARY_NEXT) {
                        val snapshot = restored?.snapshot
                        if (snapshot == null || snapshot.queueType !in ORDINARY_QUEUE_TYPES || settings.accountSignedOut ||
                            app.autplay.application.recommendation.PersonalWaveSession.isPersonalQueue(snapshot.sourceContextId)) {
                            result.set(SessionResult(SessionError.ERROR_INVALID_STATE))
                            return@withLock
                        }
                        if (hasDifferentSuccessor()) {
                            player.seekToNextMediaItem()
                            result.set(SessionResult(SessionResult.RESULT_SUCCESS))
                            return@withLock
                        }
                        val next = database.libraryDao().nextPlayableLibraryTrack(ref.serverProfileId, trackId, binding != null)
                        if (next == null) {
                            result.set(SessionResult(SessionError.ERROR_INVALID_STATE))
                            return@withLock
                        }
                        val entries = listOf(trackId, next).map { id -> app.autplay.application.playback.NewPlaybackQueueEntry(
                            LocalId.random(), LocalId(id), "HOME", "LOCAL_THEN_VAULT") }
                        val target = LocalId.random()
                        persistence.activateQueue(target, entries, "USER", null, binding?.serverProfileId?.value, "GENERAL",
                            System.currentTimeMillis(), startEntryId = entries.last().queueEntryId,
                            ordinaryReplacementGuard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(
                                snapshot.queueSnapshotId, snapshot.queueType, snapshot.serverProfileId))
                        nextSnapshot = target
                        return@withLock
                    }
                    val requested = if (action == PlaybackNotification.ACTION_LIKE) "LIKED" else "DISLIKED"
                    val preference = if (database.libraryDao().preference(trackId)?.preference == requested) "NEUTRAL" else requested
                    // Match the in-app Dislike behavior while keeping Wave movement authoritative.
                    if (preference == "DISLIKED" && restored?.snapshot?.queueType in ORDINARY_QUEUE_TYPES && player.currentMediaItem?.mediaId == expectedEntryId) {
                        if (player.hasNextMediaItem() && player.getMediaItemAt(player.nextMediaItemIndex).mediaId != expectedEntryId) {
                            player.seekToNextMediaItem()
                            settleCurrentSource()
                            if (currentUnavailableReason() == null) onlinePlayback.start()
                        } else player.pause()
                    }
                    libraryRepository.setPlaybackPreference(binding, LocalId(trackId), LocalId.random(), preference, null, System.currentTimeMillis())
                    result.set(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                nextSnapshot?.let {
                    restoreQueue(autoplay = true, requiredSnapshotId = it.value)
                    result.set(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            } catch (error: CancellationException) {
                result.cancel(false)
                throw error
            } catch (_: Exception) {
                result.set(SessionResult(SessionError.ERROR_UNKNOWN))
            }
        }
        job.invokeOnCompletion { if (!result.isDone) result.cancel(false) }
        return result
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action in APP_COMMAND_ACTIONS &&
            intent?.getStringExtra(PlaybackCommandAuthorization.EXTRA_PROCESS_TOKEN) !=
            PlaybackCommandAuthorization.processToken
        ) {
            return START_NOT_STICKY
        }
        if (accountSignedOut == true && intent?.action in APP_COMMAND_ACTIONS && intent?.action !in setOf(ACTION_PAUSE, ACTION_STOP)) return START_NOT_STICKY
        if (accountSignedOut == null && intent?.action in APP_COMMAND_ACTIONS) {
            scope.launch {
                accountSignedOut = applicationNonSecretSettingsStore(applicationContext).settings.first().accountSignedOut
                onStartCommand(intent, flags, startId)
            }
            return START_NOT_STICKY
        }
        // Revoke before asynchronous Room work can wait behind a recovery checkpoint.
        if (intent?.action in setOf(ACTION_START_QUEUE, ACTION_PREPARE_QUEUE, ACTION_REFRESH_QUEUE)) recovery.cancel()
        when (intent?.action) {
            ACTION_OBSERVE_ONLINE -> Unit
            ACTION_TRANSFER_ONLINE -> if (restored?.snapshot?.queueType in ORDINARY_QUEUE_TYPES || restored == null) {
                onlinePlayback.transfer()
            }
            ACTION_START_QUEUE -> scope.launch {
                onlinePlayback.cancelStart()
                val requested = intent.getStringExtra(EXTRA_QUEUE_SNAPSHOT_ID)
                restoreQueue(autoplay = true, requiredSnapshotId = requested)
            }
            ACTION_PREPARE_QUEUE -> scope.launch {
                val requested = intent.getStringExtra(EXTRA_QUEUE_SNAPSHOT_ID)
                restoreQueue(autoplay = false, requiredSnapshotId = requested)
            }
            ACTION_REFRESH_QUEUE -> scope.launch {
                val requested = intent.getStringExtra(EXTRA_QUEUE_SNAPSHOT_ID)
                refreshQueue(requested)
            }
            ACTION_NEXT -> moveWithinOrdinaryQueue(next = true)
            ACTION_NEXT_IF_CURRENT -> moveWithinOrdinaryQueue(
                next = true,
                expectedQueueEntryId = intent.getStringExtra(EXTRA_EXPECTED_QUEUE_ENTRY_ID),
                resume = true,
            )
            ACTION_PREVIOUS -> moveWithinOrdinaryQueue(next = false)
            ACTION_RESUME -> {
                val queue = restored
                val entry = player.currentMediaItem?.mediaId
                if (player.playbackState == Player.STATE_ENDED) {
                    onlinePlayback.start()
                    return START_NOT_STICKY
                }
                recovery.cancel()
                if (currentUnavailableReason() == PlaybackUnavailableReason.VAULT_NETWORK_UNAVAILABLE.name &&
                    queue != null && entry != null) {
                    resolvedQueueEntryIds.remove(entry)
                    player.replaceMediaItem(player.currentMediaItemIndex, placeholder(entry))
                    scheduleQueueResolution(queue, queueGeneration)
                } else settleCurrentSource(allowRetry = true)
                onlinePlayback.start()
            }
            ACTION_PAUSE -> {
                waveAdvancePastMissingEntry = null
                onlinePlayback.cancelStart()
                cancelWaveSynchronization()
                scheduledPlayJob?.cancel()
                scheduledPlayJob = null
                player.pause()
            }
            ACTION_STOP -> scope.launch {
                waveAdvancePastMissingEntry = null
                onlinePlayback.cancelStart()
                recovery.cancel()
                cancelWaveSynchronization()
                scheduledPlayJob?.cancel()
                scheduledPlayJob = null
                stateMutex.withLock {
                    finalizeCurrentLocked(capturePlayerMetrics())
                    player.stop()
                    stopSelf()
                }
            }
            ACTION_SEEK -> {
                val expected = intent.getStringExtra(EXTRA_EXPECTED_QUEUE_ENTRY_ID)
                // Room synchronization also uses this action, without an ordinary queue target.
                if (expected == null || (player.currentMediaItem?.mediaId == expected &&
                        restored?.snapshot?.queueType in ORDINARY_QUEUE_TYPES && player.currentMediaItem.isResolvedPlaybackSource() &&
                        player.isCurrentMediaItemSeekable && !player.isCurrentMediaItemLive)) {
                    if (expected != null) recovery.cancel()
                    player.seekTo(intent.getLongExtra(EXTRA_POSITION_MS, 0).coerceAtLeast(0))
                }
            }
            ACTION_SET_SHUFFLE -> player.shuffleModeEnabled = intent.getBooleanExtra(EXTRA_SHUFFLE_ENABLED, false)
            ACTION_SET_REPEAT -> {
                val entry = intent.getStringExtra(EXTRA_EXPECTED_QUEUE_ENTRY_ID)
                if (entry == null) {
                    repeatOnceEntry = null
                    player.repeatMode = intent.getStringExtra(EXTRA_REPEAT_MODE).orEmpty().toMedia3RepeatMode()
                } else if (player.currentMediaItem?.mediaId == entry && restored?.snapshot?.queueType in ORDINARY_QUEUE_TYPES &&
                    player.currentMediaItem.isResolvedPlaybackSource()) {
                    when {
                        repeatOnceEntry == entry -> repeatOnceEntry = null
                        player.repeatMode == Player.REPEAT_MODE_ONE -> player.repeatMode = Player.REPEAT_MODE_OFF
                        else -> {
                            repeatOnceEntry = entry
                            player.repeatMode = Player.REPEAT_MODE_ONE
                        }
                    }
                } else return START_NOT_STICKY
                publishRuntimeState()
                scope.launch { stateMutex.withLock { checkpointPlayerStateLocked() } }
            }
            ACTION_SCHEDULED_PLAY -> {
                cancelWaveSynchronization()
                scheduledPlayJob?.cancel()
                // Wave timing is monotonic: wall-clock changes must not shift an accepted start.
                val delayMs = (intent.getLongExtra(EXTRA_SCHEDULED_AT_MS, 0) - SystemClock.elapsedRealtime()).coerceAtLeast(0)
                val scheduledGeneration = queueGeneration
                val scheduledEntryId = player.currentMediaItem?.mediaId
                scheduledPlayJob = scope.launch {
                    delay(delayMs)
                    if (scheduledGeneration == queueGeneration && scheduledEntryId == player.currentMediaItem?.mediaId &&
                        player.currentMediaItem.isResolvedPlaybackSource()) onlinePlayback.start()
                }
            }
            ACTION_SYNCHRONIZE_WAVE -> synchronizeWavePlayback(intent)
            ACTION_SCHEDULE_SLEEP_TIMER -> scheduleSleepTimer(
                intent.getLongExtra(EXTRA_SLEEP_TIMER_DURATION_MS, 0),
            )
            ACTION_STOP_AFTER_CURRENT_ITEM -> stopAfterCurrentItem(
                intent.getStringExtra(EXTRA_EXPECTED_QUEUE_ENTRY_ID),
            )
            ACTION_CANCEL_SLEEP_TIMER -> cancelSleepTimer()
            ACTION_SET_SPEED -> player.playbackParameters = PlaybackParameters(intent.getFloatExtra(EXTRA_SPEED, 1f).coerceIn(.98f, 1.02f))
            ACTION_SET_CURRENT_LISTEN_TASTE_EXCLUDED -> scope.launch {
                stateMutex.withLock {
                    setCurrentListenTasteExcluded(
                        intent.getStringExtra(EXTRA_EXPECTED_QUEUE_ENTRY_ID),
                        intent.getStringExtra(EXTRA_EXPECTED_LISTENING_EVENT_ID),
                        intent.getBooleanExtra(EXTRA_TASTE_EXCLUDED, false),
                    )
                }
            }
            ACTION_SET_SESSION_TASTE_EXCLUDED -> scope.launch {
                stateMutex.withLock {
                    setSessionTasteExcluded(
                        intent.getStringExtra(EXTRA_QUEUE_SNAPSHOT_ID),
                        intent.getBooleanExtra(EXTRA_TASTE_EXCLUDED, false),
                    )
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        // Service callbacks and every player read run on the player looper. Persist this immutable
        // snapshot independently: lifecycle teardown must never block behind Room or stateMutex.
        val shutdownCheckpoint = logicalSession?.let { current ->
            ShutdownCheckpoint(
                current = current,
                positionMs = metricsFor(current)?.positionMs ?: sourcePositionMs(),
                observedPlaybackDeltaMs = collectObservedDelta(continueIfPlaying = false),
                shuffleMode = if (player.shuffleModeEnabled) "SEEDED" else "OFF",
                repeatMode = player.repeatMode.fromMedia3RepeatMode(),
                seed = shuffleSeed,
                nowMs = System.currentTimeMillis(),
            )
        }
        val cancelledService = requireNotNull(scope.coroutineContext[Job])
        scope.cancel()
        cancelResolutionJobs(resolutionJobs)
        resolvedQueueEntryIds.clear()
        mediaSession.release()
        scheduledPlayJob?.cancel()
        cancelWaveSynchronization()
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        ++sleepTimerGeneration
        sleepTimerDeadlineElapsedRealtimeMs = null
        stopAfterQueueEntryId = null
        player.setPauseAtEndOfMediaItems(false)
        player.pause()
        player.stop()
        publishRuntimeState()
        player.release()
        shutdownCheckpoint?.let { checkpoint ->
            PlaybackShutdownPersistence.enqueue(cancelledService) {
                persistence.checkpointExistingSession(
                    checkpoint.current,
                    checkpoint.positionMs,
                    checkpoint.observedPlaybackDeltaMs,
                    checkpoint.shuffleMode,
                    checkpoint.repeatMode,
                    checkpoint.seed,
                    checkpoint.nowMs,
                )
            }
        }
        super.onDestroy()
    }

    private suspend fun restoreQueue(autoplay: Boolean, requiredSnapshotId: String? = null) {
        val request = ++queueRestoreRequest
        PlaybackShutdownPersistence.awaitPending()
        val plan = stateMutex.withLock {
            // An older ambient restore must never overwrite a later explicit play/prepare command.
            if (request != queueRestoreRequest) return@withLock null
            audioPreferences.value = applicationNonSecretSettingsStore(applicationContext).settings.first().playbackAudio
            val queue = persistence.restoreActive(liveListeningEventId = logicalSession?.listeningEventId) ?: return@withLock null
            if (!GuestQueueRestorePolicy.allows(queue.snapshot.queueType, requiredSnapshotId)) {
                return@withLock null
            }
            if (requiredSnapshotId != null && queue.snapshot.queueSnapshotId != requiredSnapshotId) {
                return@withLock null
            }
            val replacingQueue = restored?.snapshot?.queueSnapshotId?.let { it != queue.snapshot.queueSnapshotId } == true
            if (replacingQueue && logicalSession != null) finalizeCurrentLocked(capturePlayerMetrics())
            restored = queue
            if (replacingQueue || !SleepTimerPolicy.allows(queue.snapshot.queueType)) {
                cancelSleepTimerLocked()
            }
            logicalSession = if (replacingQueue) persistence.recoverSession() else logicalSession ?: persistence.recoverSession()
            val generation = beginQueueGeneration()
            val placeholders = withContext(Dispatchers.Default) {
                queue.entries.map { entry -> placeholder(entry.queueEntryId) }
            }
            val index = queue.media.currentIndex.coerceIn(placeholders.indices)
            sourceTimelines.clear()
            player.setMediaItems(placeholders, index, queue.media.currentPositionMs)
            player.seekTo(index, queue.media.currentPositionMs)
            player.playWhenReady = false
            repeatOnceEntry = queue.snapshot.currentEntryId?.takeIf { queue.snapshot.repeatMode == "ONCE" && it == queue.entries[index].queueEntryId }
            player.repeatMode = if (queue.snapshot.repeatMode == "ONCE" && repeatOnceEntry == null) Player.REPEAT_MODE_OFF
                else queue.snapshot.repeatMode.toMedia3RepeatMode()
            shuffleSeed = queue.snapshot.seed
            if (queue.snapshot.shuffleMode != "OFF") {
                val seed = shuffleSeed ?: queue.snapshot.queueSnapshotId.hashCode().toLong().also { shuffleSeed = it }
                player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(placeholders.size, seed))
            }
            player.shuffleModeEnabled = queue.snapshot.shuffleMode != "OFF"
            publishRuntimeState(unavailableReason = currentUnavailableReason())
            QueueResolutionPlan(queue, generation)
        }
        plan ?: return
        scheduleQueueResolution(plan.queue, plan.generation)
        if (autoplay && plan.generation == queueGeneration) onlinePlayback.start()
    }

    /** Reloads a committed ordinary queue while preserving the active stable entry and player mode. */
    private suspend fun refreshQueue(requiredSnapshotId: String?) {
        PlaybackShutdownPersistence.awaitPending()
        val plan = stateMutex.withLock {
            val currentId = player.currentMediaItem?.mediaId ?: return@withLock null
            val currentPositionMs = sourcePositionMs()
            val preservedRepeatMode = player.repeatMode
            val preservedShuffleEnabled = player.shuffleModeEnabled
            val preservedShuffleSeed = if (preservedShuffleEnabled) {
                shuffleSeed ?: System.currentTimeMillis()
            } else {
                shuffleSeed
            }
            shuffleSeed = preservedShuffleSeed
            logicalSession?.let { checkpointCurrent(it, currentPositionMs) }
            val queue = persistence.restoreActive(liveListeningEventId = logicalSession?.listeningEventId) ?: return@withLock null
            if (queue.snapshot.queueSnapshotId != requiredSnapshotId || queue.snapshot.currentEntryId != currentId) return@withLock null
            val retainedResolved = resolvedQueueEntryIds.toSet()
            restored = queue
            val generation = beginQueueGeneration()
            val retainedIds = queue.entries.map { it.queueEntryId }.toSet()
            sourceTimelines.keys.retainAll(retainedIds)
            resolvedQueueEntryIds += retainedResolved.intersect(retainedIds)
            val index = queue.entries.indexOfFirst { it.queueEntryId == currentId }
            if (index < 0) return@withLock null
            // Media3 retains the current period for moves. Replacing the entire playlist
            // would reload its source and synthesize a seek/new listening session.
            for (oldIndex in player.mediaItemCount - 1 downTo 0) {
                if (player.getMediaItemAt(oldIndex).mediaId !in retainedIds) player.removeMediaItem(oldIndex)
            }
            queue.entries.forEachIndexed { desiredIndex, entry ->
                val existingIndex = (desiredIndex until player.mediaItemCount)
                    .firstOrNull { player.getMediaItemAt(it).mediaId == entry.queueEntryId }
                when {
                    existingIndex == null -> player.addMediaItem(desiredIndex, placeholder(entry.queueEntryId))
                    existingIndex != desiredIndex -> player.moveMediaItem(existingIndex, desiredIndex)
                }
            }
            player.repeatMode = preservedRepeatMode
            if (preservedShuffleEnabled) {
                player.setShuffleOrder(
                    ShuffleOrder.DefaultShuffleOrder(queue.entries.size, requireNotNull(preservedShuffleSeed)),
                )
            }
            player.shuffleModeEnabled = preservedShuffleEnabled
            if (player.playWhenReady) player.playerError?.let { error ->
                recoveryOwner()?.let { recovery.error(it, SystemClock.elapsedRealtime(), isTransientPlaybackFailure(error)) }
            }
            publishRuntimeState(unavailableReason = currentUnavailableReason())
            QueueResolutionPlan(queue, generation)
        }
        plan ?: return
        scheduleQueueResolution(plan.queue, plan.generation)
    }

    /** Wave movement is room-authoritative; only ordinary queues may invoke local navigation. */
    private fun moveWithinOrdinaryQueue(next: Boolean, expectedQueueEntryId: String? = null, resume: Boolean = false) {
        scope.launch {
            stateMutex.withLock {
                if (restored?.snapshot?.queueType !in ORDINARY_QUEUE_TYPES) return@withLock
                if (resume && (expectedQueueEntryId == null || player.currentMediaItem?.mediaId != expectedQueueEntryId)) {
                    return@withLock
                }
                if (resume && (!player.hasNextMediaItem() ||
                        player.getMediaItemAt(player.nextMediaItemIndex).mediaId == expectedQueueEntryId)) {
                    player.pause()
                    return@withLock
                }
                val entryId = player.currentMediaItem?.mediaId
                val missing = currentUnavailableReason().isMissingPlaybackAudio()
                waveAdvancePastMissingEntry = null
                val index = if (next) player.nextMediaItemIndex else player.previousMediaItemIndex
                if (missing && (index == C.INDEX_UNSET || index == player.currentMediaItemIndex)) {
                    val queue = restored
                    if (next && queue != null && player.repeatMode == Player.REPEAT_MODE_OFF &&
                        PersonalWaveSession.isPersonalQueue(queue.snapshot.sourceContextId)) {
                        waveAdvancePastMissingEntry = entryId
                        scheduleWaveExtension(queue)
                    }
                    return@withLock
                }
                if (index != C.INDEX_UNSET && index != player.currentMediaItemIndex) {
                    val target = player.getMediaItemAt(index)
                    if (target.mediaMetadata.extras?.getString("unavailable_reason").isMissingPlaybackAudio()) {
                        resolvedQueueEntryIds.remove(target.mediaId)
                        player.replaceMediaItem(index, placeholder(target.mediaId))
                    }
                }
                if (next) player.seekToNextMediaItem() else player.seekToPreviousMediaItem()
                if (resume || (missing && player.currentMediaItem?.mediaId != entryId)) {
                    settleCurrentSource()
                    if (currentUnavailableReason() == null) onlinePlayback.start()
                }
            }
        }
    }

    private fun sourcePositionMs(): Long = player.currentPosition.coerceAtLeast(0)
        .coerceAtMost(sourceTimelines[player.currentMediaItem?.mediaId]?.durationMs ?: Long.MAX_VALUE)

    /** Called by Media3's playback thread; all player mutation is dispatched to its app looper. */
    private fun onSourceTimeline(item: MediaItem, timeline: PlaybackSourceTimeline) {
        scope.launch {
            stateMutex.withLock {
                val index = queueEntryIndices[item.mediaId]?.takeIf { it < player.mediaItemCount }
                    ?: return@withLock
                val active = player.getMediaItemAt(index)
                if (active.mediaId != item.mediaId || active.localConfiguration?.uri != item.localConfiguration?.uri ||
                    active.mediaMetadata.extras?.getString("queue_snapshot_id") !=
                    item.mediaMetadata.extras?.getString("queue_snapshot_id")) return@withLock
                if (sourceTimelines[item.mediaId] == timeline) return@withLock
                sourceTimelines[player.getMediaItemAt(index).mediaId] = timeline
                if (app.autplay.BuildConfig.DEBUG) android.util.Log.d("AutPlayPlayback",
                    "source_timeline durationMs=${timeline.durationMs} seekable=${timeline.seekable}")
            }
        }
    }

    private fun beginQueueGeneration(): Long {
        recovery.cancel()
        updatePreloadConfiguration()
        cancelWaveSynchronization()
        scheduledPlayJob?.cancel()
        scheduledPlayJob = null
        queueGeneration += 1
        waveExtensionJob?.cancel()
        waveExtensionJob = null
        waveAdvancePastMissingEntry = null
        cancelResolutionJobs(resolutionJobs)
        resolvedQueueEntryIds.clear()
        queueEntryIndices = restored?.entries?.mapIndexed { index, entry -> entry.queueEntryId to index }?.toMap()
            ?: emptyMap()
        pendingTransitionMetrics = null
        return queueGeneration
    }

    private fun updatePreloadConfiguration() {
        val personal = app.autplay.application.recommendation.PersonalWaveSession.isPersonalQueue(restored?.snapshot?.sourceContextId)
        player.setPreloadConfiguration(ExoPlayer.PreloadConfiguration(
            PlaybackTransitions.preloadDurationUs(smoothTrackTransitions || (personal && personalWavePreload), restored?.snapshot?.queueType),
        ))
    }

    /** Bound speculative work even when a user skips repeatedly through a large queue. */
    private fun scheduleQueueResolution(queue: RestoredPlaybackQueue, generation: Long) {
        if (generation != queueGeneration) return
        val indices = upcomingQueueIndices(queue.entries.size, 3)
        val wanted = indices.map { queue.entries[it].queueEntryId }.toSet()
        resolutionJobs.filterKeys { it !in wanted }.values.toList().forEach { it.cancel() }
        indices.forEach { scheduleResolveIndex(queue, it, generation) }
    }

    private fun upcomingQueueIndices(queueSize: Int, limit: Int): List<Int> {
        val timeline = player.currentTimeline
        val indices = mutableListOf<Int>()
        var index = player.currentMediaItemIndex
        while (indices.size < limit && index in 0 until queueSize && index !in indices) {
            indices += index
            index = if (index in 0 until timeline.windowCount) {
                timeline.getNextWindowIndex(index, player.repeatMode, player.shuffleModeEnabled)
            } else C.INDEX_UNSET
        }
        return indices
    }

    /** Resolves each candidate independently; a slow remote lookup cannot gate local play. */
    private fun scheduleResolveIndex(
        queue: RestoredPlaybackQueue,
        index: Int,
        generation: Long,
    ) {
        if (index !in queue.entries.indices) return
        val entry = queue.entries[index]
        if (entry.queueEntryId in resolvedQueueEntryIds) {
            if (index == player.currentMediaItemIndex) settleCurrentSource()
            return
        }
        if (resolutionJobs[entry.queueEntryId]?.isActive == true) return
        val job = scope.launch {
            try {
                val startedAt = SystemClock.elapsedRealtime()
                val resolution = resolveForPlayback(queue, index, generation)
                if (app.autplay.BuildConfig.DEBUG) android.util.Log.d("AutPlayPlayback",
                    "source_resolved elapsedMs=${SystemClock.elapsedRealtime() - startedAt} source=${resolution.source}")
                stateMutex.withLock {
                    if (generation != queueGeneration ||
                        restored?.snapshot?.queueSnapshotId != queue.snapshot.queueSnapshotId ||
                        index >= player.mediaItemCount ||
                        player.getMediaItemAt(index).mediaId != entry.queueEntryId
                    ) {
                        return@withLock
                    }
                    // A failed speculative lookup must be tried again when its track becomes current.
                    if (index != player.currentMediaItemIndex &&
                        resolution.unavailableReason == PlaybackUnavailableReason.VAULT_NETWORK_UNAVAILABLE.name) return@withLock
                    val currentPositionMs = if (index == player.currentMediaItemIndex) {
                        sourcePositionMs()
                    } else null
                    player.replaceMediaItem(index, resolution.item)
                    // Preserve explicit seek/restore; every new successor starts at its original head.
                    currentPositionMs?.let { player.seekTo(index, it) }
                    resolvedQueueEntryIds += entry.queueEntryId
                    if (index == player.currentMediaItemIndex) {
                        metadataTrack.value = entry.localUserTrackRefId
                        notificationTarget.value = entry.queueEntryId to entry.localUserTrackRefId
                        publishRuntimeState(
                            source = resolution.source,
                            unavailableReason = resolution.unavailableReason,
                            title = resolution.title,
                        )
                        // A newly resolved source may replace an errored item or queue. This runs
                        // once per entry/generation; callbacks for existing sources cannot retry it.
                        settleCurrentSource(allowRetry = true)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            }
        }
        resolutionJobs[entry.queueEntryId] = job
        job.invokeOnCompletion {
            if (resolutionJobs[entry.queueEntryId] === job) {
                resolutionJobs.remove(entry.queueEntryId)
            }
        }
    }

    private suspend fun resolveForPlayback(queue: RestoredPlaybackQueue, index: Int, generation: Long): QueueItemResolution {
        val profile = activePlaybackProfileId
        val first = resolveQueueItem(queue, index)
        fun stillWanted() = generation == queueGeneration && index == player.currentMediaItemIndex &&
            profile != null && profile == activePlaybackProfileId && accountSignedOut != true && player.playWhenReady &&
            queue.snapshot.queueType in ORDINARY_QUEUE_TYPES
        if (first.unavailableReason != PlaybackUnavailableReason.VAULT_NETWORK_UNAVAILABLE.name || !stillWanted()) return first
        // Preserve this occurrence while the server restarts or Android restores a network route.
        delay(1_500)
        val manager = getSystemService(android.net.ConnectivityManager::class.java)
        if (manager.activeNetwork == null && stillWanted()) {
            kotlinx.coroutines.withTimeoutOrNull(20_000) { app.autplay.networkAvailability(manager).first { it } }
        }
        return if (stillWanted() && manager.activeNetwork != null) resolveQueueItem(queue, index) else first
    }

    private fun settleCurrentSource(allowRetry: Boolean = false) {
        val unavailable = currentUnavailableReason()
        if (unavailable.isMissingPlaybackAudio() && player.playWhenReady && advancePastMissingWaveSource()) return
        if (unavailable != null) {
            player.pause()
            player.stop()
            publishRuntimeState(unavailableReason = currentUnavailableReason())
        } else if (player.currentMediaItem.isResolvedPlaybackSource() && player.playbackState == Player.STATE_IDLE &&
            (allowRetry || player.playerError == null)) {
            player.prepare()
        }
        publishRuntimeState(
            source = player.mediaMetadata.extras?.getString("selected_source"),
            unavailableReason = currentUnavailableReason(),
        )
    }

    /** Skip stale entries during an active personal wave, stopping at the end of the current order. */
    private fun advancePastMissingWaveSource(): Boolean {
        val queue = restored ?: return false
        if (!PersonalWaveSession.isPersonalQueue(queue.snapshot.sourceContextId) ||
            stopAfterQueueEntryId != null || player.repeatMode == Player.REPEAT_MODE_ONE) return false
        val timeline = player.currentTimeline
        val current = player.currentMediaItemIndex
        if (current !in 0 until timeline.windowCount) return false
        val successor = timeline.getNextWindowIndex(current, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        if (successor == C.INDEX_UNSET) return false
        player.seekTo(successor, 0)
        return true
    }

    private suspend fun resolveQueueItem(queue: RestoredPlaybackQueue, index: Int): QueueItemResolution =
        withContext(Dispatchers.IO) {
            val entry = queue.entries[index]
            val metadataDatabase = AutPlayRuntime.database(applicationContext)
            val originalTrack = metadataDatabase.libraryDao().trackRef(entry.localUserTrackRefId)
            val description = originalTrack?.let { metadataDatabase.trackMetadataDao().get(it.serverProfileId, it.localUserTrackRefId)?.decoded() }
            val names = description.names(originalTrack?.rawTitle, originalTrack?.rawArtist)
            val track = originalTrack?.copy(rawTitle = names.title, rawArtist = names.artist,
                rawAlbum = mediaText(description, "album", originalTrack.rawAlbum))
            val artwork = if (track != null && description?.artworkSha256 != null) metadataDatabase.trackMetadataDao().artwork(track.serverProfileId, description.artworkSha256) else null
            val artworkBytes = readArtwork(artwork?.filePath)
            when (val resolved = sourceResolver.resolve(LocalId(entry.localUserTrackRefId), System.currentTimeMillis())) {
                is AndroidSourceResolution.Unavailable -> {
                    val reason = resolved.reason.name
                    QueueItemResolution(
                        item = unavailableItem(queue.snapshot.queueSnapshotId, entry.queueEntryId, entry.localUserTrackRefId,
                            reason, track?.rawTitle, track?.rawArtist),
                        source = null,
                        unavailableReason = reason,
                        title = track?.rawTitle,
                    )
                }
                is AndroidSourceResolution.Available -> QueueItemResolution(
                    item = MediaItem.Builder()
                        .setMediaId(entry.queueEntryId)
                        .setUri(resolved.value.runtimeUri)
                        .setTag(gainForSource(resolved.value, originalTrack, description))
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(track?.rawTitle ?: "Unavailable title")
                                .setArtist(track?.rawArtist)
                                .setAlbumTitle(track?.rawAlbum)
                                .setArtworkData(artworkBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                .setExtras(Bundle().apply {
                                    putString("queue_snapshot_id", queue.snapshot.queueSnapshotId)
                                    putString("local_user_track_ref_id", entry.localUserTrackRefId)
                                    putString("selected_source", resolved.value.source.name)
                                })
                                .build(),
                        )
                        .build(),
                    source = resolved.value.source.name,
                    unavailableReason = null,
                    title = track?.rawTitle,
                )
            }
        }

    private suspend fun gainForSource(source: ResolvedPlaybackSource, track: UserTrackRefEntity?,
        description: TrackMetadata?): ServerLoudness? {
        val reference = track?.serverUserTrackRefId ?: return null
        serverLoudness(description?.payload, source, track.serverProfileId)?.let { return it }
        // A catalogue track may start streaming before its first metadata sync.
        if (source.source != SelectedAudioSource.VAULT_STREAM || (description?.revision ?: 0) > 0 ||
            audioPreferences.value.replayGainMode == "OFF") return null
        val active = applicationNonSecretSettingsStore(applicationContext).settings.first()
        val profile = active.activeServerProfileId ?: return null
        if (active.accountSignedOut || profile.value != source.runtimeUri.authority || profile.value != track.serverProfileId) return null
        val binding = ClientEventBinding(active.activeUserId ?: return null, active.deviceId ?: return null, profile)
        return try {
            withDatabaseTimeoutOrNull(1_200) {
                val payload = AutPlayRuntime.serverFeatures(applicationContext, binding).trackMetadata(reference)
                TrackMetadataRepository(applicationContext).project(profile.value, track.localUserTrackRefId, payload)
                serverLoudness(payload, source, profile.value)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    private fun mediaText(description: app.autplay.application.library.TrackMetadata?, field: String, fallback: String?): String? =
        // Media3 fills nulls from embedded tags; an explicit user clear must override them.
        if (description?.fields?.get(field) == kotlinx.serialization.json.JsonNull) ""
        else if (description == null) fallback else description.text(field, fallback)

    private fun readArtwork(path: String?): ByteArray? = runCatching {
        path?.let {
            val file = java.io.File(it)
            val root = java.io.File(filesDir, "metadata-art").canonicalPath + java.io.File.separator
            file.takeIf { it.canonicalPath.startsWith(root) && it.isFile && it.length() in 1..2_097_152 }?.readBytes()
        }
    }.getOrNull()

    private data class QueueItemResolution(
        val item: MediaItem,
        val source: String?,
        val unavailableReason: String?,
        val title: String?,
    )

    private data class QueueResolutionPlan(
        val queue: RestoredPlaybackQueue,
        val generation: Long,
    )

    private data class PlayerMetricsSnapshot(
        val queueEntryId: String,
        val positionMs: Long,
        val durationMs: Long?,
    )

    private data class ShutdownCheckpoint(
        val current: LogicalListeningCheckpoint,
        val positionMs: Long,
        val observedPlaybackDeltaMs: Long,
        val shuffleMode: String,
        val repeatMode: String,
        val seed: Long?,
        val nowMs: Long,
    )

    private fun placeholder(queueEntryId: String): MediaItem = MediaItem.Builder()
        .setMediaId(queueEntryId)
        .setUri("autplay-unresolved://queue/$queueEntryId".toUri())
        .build()

    private fun unavailableItem(
        snapshotId: String,
        queueEntryId: String,
        localTrackRefId: String,
        reason: String,
        title: String?,
        artist: String?,
    ): MediaItem = MediaItem.Builder()
        .setMediaId(queueEntryId)
        .setUri("autplay-unavailable://$reason/$queueEntryId".toUri())
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(artist)
            .setExtras(Bundle().apply {
                putString("queue_snapshot_id", snapshotId)
                putString("unavailable_reason", reason)
                putString("local_user_track_ref_id", localTrackRefId)
            })
                .build(),
        )
        .build()

    private fun currentUnavailableReason(): String? =
        player.currentMediaItem?.mediaMetadata?.extras?.getString("unavailable_reason")

    private suspend fun ensureSession(): LogicalListeningCheckpoint? {
        logicalSession?.let { return it }
        val queue = restored ?: return null
        val mediaId = player.currentMediaItem?.mediaId ?: return null
        return persistence.startSessionIfActive(
            LocalId(queue.snapshot.queueSnapshotId),
            LocalId(mediaId),
            sourcePositionMs(),
            System.currentTimeMillis(),
            sessionOwnerBinding(),
        ).also { logicalSession = it }
    }

    private suspend fun checkpointCurrent(
        current: LogicalListeningCheckpoint,
        positionMs: Long,
    ): LogicalListeningCheckpoint {
        val delta = collectObservedDelta(continueIfPlaying = true)
        return persistence.checkpoint(
            current,
            positionMs,
            delta,
            if (player.shuffleModeEnabled) "SEEDED" else "OFF",
            player.repeatMode.fromMedia3RepeatMode(),
            shuffleSeed,
            System.currentTimeMillis(),
        ).also { logicalSession = it; uncommittedPlaybackDeltaMs = 0 }
    }

    private suspend fun checkpointPlayerStateLocked() {
        val positionMs = sourcePositionMs()
        logicalSession?.let {
            checkpointCurrent(it, positionMs)
            return
        }
        val queue = restored ?: return
        val entryId = player.currentMediaItem?.mediaId ?: return
        persistence.selectIdleEntry(
            snapshotId = LocalId(queue.snapshot.queueSnapshotId),
            entryId = LocalId(entryId),
            positionMs = positionMs,
            shuffleMode = if (player.shuffleModeEnabled) "SEEDED" else "OFF",
            repeatMode = player.repeatMode.fromMedia3RepeatMode(),
            seed = shuffleSeed,
            nowMs = System.currentTimeMillis(),
        )
    }

    private suspend fun finalizeCurrentLocked(metrics: PlayerMetricsSnapshot? = null) {
        val current = logicalSession ?: return
        val stableMetrics = metrics?.takeIf { it.queueEntryId == current.queueEntryId.value }
            ?: metricsFor(current)
        val duration = stableMetrics?.durationMs ?: withContext(Dispatchers.IO) {
            AutPlayRuntime.database(applicationContext).libraryDao()
                .trackRef(current.trackRefId.value)
                ?.rawDurationMs
                ?.takeIf { it > 0 }
        }
        persistence.finalizeSession(
            current = current,
            endPositionMs = stableMetrics?.positionMs ?: current.lastObservedPositionMs,
            durationMs = duration,
            observedPlaybackDeltaMs = collectObservedDelta(continueIfPlaying = false),
            nowMs = System.currentTimeMillis(),
        )
        logicalSession = null
        uncommittedPlaybackDeltaMs = 0
        restored = restored?.let { queue ->
            queue.copy(snapshot = queue.snapshot.copy(activeListenExcludedFromTaste = false))
        }
        observedPlaybackStartedAtMs = null
    }

    private suspend fun setCurrentListenTasteExcluded(
        expectedQueueEntryId: String?,
        expectedListeningEventId: String?,
        excluded: Boolean,
    ) {
        val current = logicalSession
        if (current == null || current.queueEntryId.value != expectedQueueEntryId ||
            current.listeningEventId.value != expectedListeningEventId
        ) {
            publishRuntimeState(tasteExclusionError = "TASTE_LISTEN_STALE")
            return
        }
        runCatching {
            persistence.setCurrentListenTasteExcluded(current, excluded)
        }.onSuccess { updated ->
            logicalSession = updated
            restored = restored?.let { queue ->
                queue.copy(snapshot = queue.snapshot.copy(activeListenExcludedFromTaste = excluded))
            }
            publishRuntimeState(tasteExclusionError = null)
        }.onFailure {
            publishRuntimeState(tasteExclusionError = "TASTE_EXCLUSION_UNAVAILABLE")
        }
    }

    private suspend fun setSessionTasteExcluded(expectedSnapshotId: String?, excluded: Boolean) {
        val queue = restored
        if (queue == null || queue.snapshot.queueSnapshotId != expectedSnapshotId) {
            publishRuntimeState(tasteExclusionError = "TASTE_SESSION_STALE")
            return
        }
        runCatching {
            persistence.setSessionTasteExcluded(LocalId(queue.snapshot.queueSnapshotId), logicalSession, excluded)
        }.onSuccess { updated ->
            logicalSession = updated
            restored = queue.copy(
                snapshot = queue.snapshot.copy(
                    sessionExcludedFromTaste = excluded,
                ),
            )
            publishRuntimeState(tasteExclusionError = null)
        }.onFailure {
            publishRuntimeState(tasteExclusionError = "TASTE_EXCLUSION_UNAVAILABLE")
        }
    }

    private fun capturePlayerMetrics(): PlayerMetricsSnapshot? {
        val queueEntryId = player.currentMediaItem?.mediaId ?: return null
        return PlayerMetricsSnapshot(
            queueEntryId = queueEntryId,
            positionMs = sourcePositionMs(),
            durationMs = sourceTimelines[queueEntryId]?.durationMs
                ?: player.duration.takeUnless { it == C.TIME_UNSET || it <= 0 },
        )
    }

    private fun metricsFor(current: LogicalListeningCheckpoint): PlayerMetricsSnapshot? =
        sequenceOf(pendingTransitionMetrics, capturePlayerMetrics(), lastPlayerMetrics)
            .filterNotNull()
            .firstOrNull { it.queueEntryId == current.queueEntryId.value }

    private fun collectObservedDelta(continueIfPlaying: Boolean): Long {
        uncommittedPlaybackDeltaMs = (uncommittedPlaybackDeltaMs + consumeObservedDelta(continueIfPlaying))
            .coerceAtMost(MAX_CHECKPOINT_DELTA_MS)
        return uncommittedPlaybackDeltaMs
    }

    private fun consumeObservedDelta(continueIfPlaying: Boolean): Long {
        val now = SystemClock.elapsedRealtime()
        val started = observedPlaybackStartedAtMs
        if (started == null) {
            observedPlaybackStartedAtMs = if (continueIfPlaying && player.isPlaying) now else null
            return 0
        }
        observedPlaybackStartedAtMs = if (continueIfPlaying && player.isPlaying) now else null
        return (now - started).coerceIn(0, MAX_CHECKPOINT_DELTA_MS)
    }

    private suspend fun sessionOwnerBinding(): PlaybackSessionOwnerBinding? {
        val queueProfileId = restored?.snapshot?.serverProfileId ?: return null
        val value = applicationNonSecretSettingsStore(applicationContext).settings.first()
        val profile = value.activeServerProfileId?.takeIf { it.value == queueProfileId } ?: return null
        return PlaybackSessionOwnerBinding(
            userId = value.activeUserId?.value ?: return null,
            deviceId = value.deviceId?.value ?: return null,
            serverProfileId = profile.value,
        )
    }

    private fun recoveryOwner(): PlaybackRecoveryOwner? {
        val item = player.currentMediaItem ?: return null
        // Room playback must recover through its authoritative synchronization commands.
        if (restored?.snapshot?.queueType !in ORDINARY_QUEUE_TYPES ||
            item.localConfiguration?.uri?.scheme != AndroidPlaybackSourceResolver.VAULT_SCHEME) return null
        val profile = item.localConfiguration?.uri?.authority ?: return null
        if (profile != activePlaybackProfileId) return null
        return PlaybackRecoveryOwner(queueGeneration, item.mediaId, profile)
    }

    private fun publishRuntimeState(
        source: String? = PlaybackRuntimeState.state.value.source,
        unavailableReason: String? = PlaybackRuntimeState.state.value.unavailableReason,
        title: String? = player.mediaMetadata.title?.toString() ?: PlaybackRuntimeState.state.value.title,
        tasteExclusionError: String? = PlaybackRuntimeState.state.value.tasteExclusionError,
    ) {
        lastPlayerMetrics = capturePlayerMetrics()
        val queueEntryId = player.currentMediaItem?.mediaId
        val localTrackRefId = resolveCurrentTrackRefId(
            queueEntryId,
            restored?.entries?.map { entry -> entry.queueEntryId to entry.localUserTrackRefId }.orEmpty(),
        )
        PlaybackRuntimeState.publish(
            PlaybackUiState(
                queueSnapshotId = restored?.snapshot?.queueSnapshotId,
                queueEntryId = queueEntryId,
                localUserTrackRefId = localTrackRefId,
                title = title,
                source = source,
                unavailableReason = unavailableReason,
                positionMs = sourcePositionMs(),
                isPlaying = player.isPlaying,
                isPrepared = player.playbackState == Player.STATE_READY,
                playWhenReady = player.playWhenReady,
                ended = player.playbackState == Player.STATE_ENDED,
                waveSynchronizationDegraded = waveSynchronizationDegraded,
                bufferedMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0),
                shuffleEnabled = player.shuffleModeEnabled,
                repeatMode = player.repeatMode.fromMedia3RepeatMode(),
                sleepTimerDeadlineElapsedRealtimeMs = sleepTimerDeadlineElapsedRealtimeMs,
                stopAfterQueueEntryId = stopAfterQueueEntryId,
                listeningEventId = logicalSession?.listeningEventId?.value,
                listenExcludedFromTaste = logicalSession?.excludedFromTaste
                    ?: restored?.snapshot?.activeListenExcludedFromTaste
                    ?: false,
                sessionExcludedFromTaste = restored?.snapshot?.sessionExcludedFromTaste ?: false,
                tasteExclusionError = tasteExclusionError,
            ),
        )
    }

    private fun cancelWaveSynchronization(degraded: Boolean = false) {
        val wasWave = waveAnchor != null
        waveDriftJob?.cancel(); waveDriftJob = null
        waveSpeedResetJob?.cancel(); waveSpeedResetJob = null
        waveAnchor = null
        waveSynchronizationDegraded = degraded
        if (wasWave) player.playbackParameters = PlaybackParameters(1f)
    }

    /** Player reads and corrections stay on its application looper and are fenced by queue generation. */
    private fun synchronizeWavePlayback(intent: Intent) {
        val anchor = runCatching { WavePlaybackAnchor(
            intent.getStringExtra(EXTRA_QUEUE_SNAPSHOT_ID).orEmpty(),
            intent.getStringExtra(EXTRA_EXPECTED_QUEUE_ENTRY_ID).orEmpty(),
            intent.getLongExtra(EXTRA_WAVE_SEQUENCE, 0),
            intent.getLongExtra(EXTRA_SCHEDULED_AT_MS, 0),
            intent.getLongExtra(EXTRA_WAVE_VALID_UNTIL_MS, 0),
        ) }.getOrNull() ?: return
        if (!anchor.owns(restored?.snapshot?.queueType, restored?.snapshot?.queueSnapshotId, player.currentMediaItem?.mediaId) ||
            anchor.validUntilElapsedRealtimeMs <= SystemClock.elapsedRealtime() || !player.currentMediaItem.isResolvedPlaybackSource()) return
        val previous = waveAnchor
        if (previous?.queueSnapshotId == anchor.queueSnapshotId && previous.queueEntryId == anchor.queueEntryId &&
            previous.commandSequence == anchor.commandSequence && waveDriftJob?.isActive == true) {
            waveAnchor = previous.renewLease(anchor)
            return
        }
        if (!intent.getBooleanExtra(EXTRA_WAVE_START_PLAYBACK, false)) return
        cancelWaveSynchronization()
        scheduledPlayJob?.cancel()
        waveAnchor = anchor
        val expectedGeneration = queueGeneration
        val monitor = WaveDriftMonitor()
        waveDriftJob = scope.launch {
            delay((anchor.startElapsedRealtimeMs - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            stateMutex.withLock {
                if (!ownsWaveAnchor(anchor, expectedGeneration)) return@withLock
                if (SystemClock.elapsedRealtime() >= anchor.validUntilElapsedRealtimeMs ||
                    player.playbackState != Player.STATE_READY) {
                    cancelWaveSynchronization(degraded = true)
                    player.pause()
                    publishRuntimeState()
                    return@withLock
                }
                player.playbackParameters = PlaybackParameters(1f)
                player.seekTo((SystemClock.elapsedRealtime() - anchor.startElapsedRealtimeMs).coerceAtLeast(0))
                player.play()
            }
            while (isActive) {
                delay(2_000)
                stateMutex.withLock {
                    val current = waveAnchor ?: return@withLock
                    if (!ownsWaveAnchor(current, expectedGeneration)) {
                        cancelWaveSynchronization()
                        return@withLock
                    }
                    when (val decision = monitor.sample(
                        SystemClock.elapsedRealtime(), current.startElapsedRealtimeMs, current.validUntilElapsedRealtimeMs,
                        sourcePositionMs(), player.isPlaying, player.playbackState == Player.STATE_BUFFERING,
                    )) {
                        WaveDriftDecision.Wait -> Unit
                        WaveDriftDecision.Degraded -> {
                            cancelWaveSynchronization(degraded = true)
                            player.pause()
                        }
                        is WaveDriftDecision.Correct -> when (val action = decision.action) {
                            DriftAction.None -> Unit
                            is DriftAction.Seek -> {
                                waveSpeedResetJob?.cancel(); waveSpeedResetJob = null
                                player.playbackParameters = PlaybackParameters(1f)
                                player.seekTo(action.positionMs)
                            }
                            is DriftAction.Speed -> {
                                player.playbackParameters = PlaybackParameters(action.multiplier)
                                if (action.multiplier == 1f) {
                                    waveSpeedResetJob?.cancel(); waveSpeedResetJob = null
                                } else if (waveSpeedResetJob?.isActive != true) {
                                    waveSpeedResetJob = scope.launch {
                                        delay(5_000)
                                        stateMutex.withLock {
                                            if (ownsWaveAnchor(current, expectedGeneration)) player.playbackParameters = PlaybackParameters(1f)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    publishRuntimeState()
                }
            }
        }
    }

    private fun ownsWaveAnchor(anchor: WavePlaybackAnchor, expectedGeneration: Long): Boolean =
        waveAnchor?.commandSequence == anchor.commandSequence && expectedGeneration == queueGeneration &&
            anchor.owns(restored?.snapshot?.queueType, restored?.snapshot?.queueSnapshotId, player.currentMediaItem?.mediaId)

    /**
     * Service-owned, session-local timer. It intentionally has no persistence: after process
     * death there is no trustworthy deadline or authorization context to resume from.
     */
    private fun scheduleSleepTimer(durationMs: Long) {
        if (durationMs !in SleepTimerPolicy.MIN_DURATION_MS..SleepTimerPolicy.MAX_DURATION_MS) return
        scope.launch {
            stateMutex.withLock {
                val queueType = restored?.snapshot?.queueType
                if (!SleepTimerPolicy.allows(queueType)) {
                    cancelSleepTimerLocked()
                    return@withLock
                }
                val deadline = SleepTimerPolicy.deadline(SystemClock.elapsedRealtime(), durationMs)
                val generation = ++sleepTimerGeneration
                sleepTimerJob?.cancel()
                stopAfterQueueEntryId = null
                player.setPauseAtEndOfMediaItems(false)
                sleepTimerDeadlineElapsedRealtimeMs = deadline
                publishRuntimeState()
                sleepTimerJob = scope.launch {
                    while (true) {
                        val waitMs = SleepTimerPolicy.nextDelay(deadline, SystemClock.elapsedRealtime())
                        if (waitMs <= 0L) break
                        delay(waitMs)
                    }
                    stateMutex.withLock {
                        if (generation != sleepTimerGeneration || sleepTimerDeadlineElapsedRealtimeMs != deadline) {
                            return@withLock
                        }
                        sleepTimerDeadlineElapsedRealtimeMs = null
                        sleepTimerJob = null
                        // Pause retains the Media3 queue and the durable playback checkpoint.
                        player.pause()
                        publishRuntimeState()
                    }
                }
            }
        }
    }

    private fun cancelSleepTimer() {
        scope.launch { stateMutex.withLock { cancelSleepTimerLocked() } }
    }

    private fun stopAfterCurrentItem(expectedQueueEntryId: String?) {
        scope.launch {
            stateMutex.withLock {
                val currentQueueEntryId = player.currentMediaItem?.mediaId
                when (SleepTimerPolicy.stopAfterCurrentItemDecision(
                    queueType = restored?.snapshot?.queueType,
                    expectedQueueEntryId = expectedQueueEntryId,
                    currentQueueEntryId = currentQueueEntryId,
                )) {
                    StopAfterCurrentItemDecision.CLEAR_UNSUPPORTED_QUEUE -> {
                        cancelSleepTimerLocked()
                        return@withLock
                    }
                    StopAfterCurrentItemDecision.REJECT_STALE -> return@withLock
                    StopAfterCurrentItemDecision.ARM -> Unit
                }
                ++sleepTimerGeneration
                sleepTimerJob?.cancel()
                sleepTimerJob = null
                sleepTimerDeadlineElapsedRealtimeMs = null
                stopAfterQueueEntryId = expectedQueueEntryId
                player.setPauseAtEndOfMediaItems(true)
                publishRuntimeState()
            }
        }
    }

    private fun cancelSleepTimerLocked() {
        ++sleepTimerGeneration
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        val changed = sleepTimerDeadlineElapsedRealtimeMs != null || stopAfterQueueEntryId != null
        sleepTimerDeadlineElapsedRealtimeMs = null
        stopAfterQueueEntryId = null
        player.setPauseAtEndOfMediaItems(false)
        if (changed) publishRuntimeState()
    }

    private fun resumeSelectedTrack() {
        if (currentUnavailableReason().isMissingPlaybackAudio() &&
            PersonalWaveSession.isPersonalQueue(restored?.snapshot?.sourceContextId)) {
            if (advancePastMissingWaveSource()) player.playWhenReady = true
            return
        }
        if (!resumeEndedWave()) player.play()
    }

    private fun onlinePersonalQueueId(): String? {
        val owner = onlineBinding ?: return null
        return restored?.snapshot?.takeIf {
            it.queueType in ORDINARY_QUEUE_TYPES && it.serverProfileId == owner.serverProfileId.value
        }?.queueSnapshotId
    }

    private suspend fun onlineCheckpoint(): OnlinePlaybackCheckpoint? {
        val queueId = onlinePersonalQueueId() ?: return null
        val owner = onlineBinding ?: return null
        val queue = restored?.takeIf { it.snapshot.queueSnapshotId == queueId } ?: return null
        val current = player.currentMediaItem?.mediaId ?: return null
        val position = sourcePositionMs()
        val mode = player.repeatMode.fromMedia3RepeatMode()
        val timeline = player.currentTimeline
        val order = if (player.shuffleModeEnabled && timeline.windowCount == queue.entries.size) {
            generateSequence(timeline.getFirstWindowIndex(true)) { index ->
                timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true).takeIf { it != C.INDEX_UNSET }
            }.take(queue.entries.size).mapNotNull(queue.entries::getOrNull).toList()
        } else queue.entries
        val library = AutPlayRuntime.database(applicationContext).libraryDao()
        val refs = order.map { it.localUserTrackRefId }.distinct().chunked(200)
            .flatMap { ids -> library.trackRefs(ids, ids.size) }.associateBy { it.localUserTrackRefId }
        val ctx = queue.snapshot.sourceContextId
        val wave = PersonalWaveSession.restore(ctx, owner)
        val album = PersonalWaveSession.albumOf(ctx)
        if (onlinePersonalQueueId() != queueId || order.none { it.queueEntryId == current }) return null
        return OnlinePlaybackCheckpoint(
            order.map { entry ->
                val ref = refs[entry.localUserTrackRefId]
                PortablePlaybackEntry(
                    entry.queueEntryId, ref?.serverUserTrackRefId, ref?.serverRecordingId,
                    ref?.rawTitle, ref?.rawArtist, album != null && entry.sourceOrigin == "LIBRARY",
                )
            },
            current, position, mode,
            wave?.mode ?: if (PersonalWaveSession.isPersonalQueue(ctx)) queue.snapshot.listeningContext else null,
            PersonalWaveSession.genreOf(ctx), album?.title, album?.artist,
        )
    }

    private suspend fun applyOnlineCheckpoint(state: OnlinePlaybackCheckpoint, owner: ClientEventBinding): Boolean {
        val database = AutPlayRuntime.database(applicationContext)
        val profile = owner.serverProfileId.value
        val request = queueRestoreRequest
        val library = database.libraryDao()
        val candidates = state.items.mapNotNull { item ->
            val remoteRef = item.trackRefId ?: return@mapNotNull null
            VaultSearchResult(item.entryId, remoteRef, item.title, item.artist,
                "SERVER_CATALOG", "VAULT", null, recordingId = item.recordingId)
        }
        val projected = VaultSearchProjector(database).playbackRows(profile, candidates, emptySet()).toMap()
        val recordings = state.items.mapNotNull { it.recordingId }.distinct().chunked(200)
            .flatMap { ids -> library.trackRefsByServerRecordings(profile, ids, ids.size) }
            .associateBy { it.serverRecordingId }
        val entries = state.items.mapNotNull { item ->
            val id = projected[item.entryId] ?: recordings[item.recordingId]?.localUserTrackRefId
                ?: return@mapNotNull null
            item.entryId to NewPlaybackQueueEntry(LocalId.random(), LocalId(id),
                if (item.albumTrack || state.waveMode == null) "LIBRARY" else "WAVE", "LOCAL_THEN_VAULT")
        }
        val current = entries.firstOrNull { it.first == state.currentEntryId }?.second ?: return false
        if (sourceResolver.resolve(current.trackRefId, System.currentTimeMillis()) !is AndroidSourceResolution.Available) return false
        val active = database.queueDao().activeSnapshotOnce()
        if (request != queueRestoreRequest || onlineBinding != owner ||
            (active != null && active.queueType !in ORDINARY_QUEUE_TYPES)) return false
        val album = state.albumTitle?.let { AlbumWave(it, state.albumArtist) }
        val wave = state.waveMode?.let { PersonalWaveSession.start(it, genre = state.genre, album = album) }
        val snapshot = wave?.id ?: LocalId.random()
        try {
            persistence.activateQueue(
                snapshot, entries.map { it.second }, "USER", wave?.queueContext(owner), profile, wave?.mode ?: "GENERAL",
                System.currentTimeMillis(), startEntryId = current.queueEntryId, startPositionMs = state.positionMs,
                startRepeatMode = state.repeatMode,
                ordinaryReplacementGuard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(
                    profile, active?.queueSnapshotId, active?.queueType,
                ),
            )
        } catch (_: IllegalStateException) {
            return false
        }
        restoreQueue(autoplay = false, requiredSnapshotId = snapshot.value)
        return onlinePersonalQueueId() == snapshot.value
    }

    private fun resumeEndedWave(): Boolean {
        val queue = restored ?: return false
        if (player.playbackState != Player.STATE_ENDED ||
            !app.autplay.application.recommendation.PersonalWaveSession.isPersonalQueue(queue.snapshot.sourceContextId))
            return false
        val entryId = player.currentMediaItem?.mediaId ?: return false
        scope.launch {
            stateMutex.withLock {
                val active = restored ?: return@withLock
                if (active.snapshot.queueSnapshotId != queue.snapshot.queueSnapshotId ||
                    player.currentMediaItem?.mediaId != entryId || player.playbackState != Player.STATE_ENDED) return@withLock
                player.playWhenReady = true
                scheduleWaveExtension(active)
            }
        }
        return true
    }

    /** Start one refill near the tail; the HTTP request never owns the player mutex. */
    private fun scheduleWaveExtension(queue: RestoredPlaybackQueue) {
        val current = player.currentMediaItemIndex
        if (!PersonalWaveSession.isPersonalQueue(queue.snapshot.sourceContextId) ||
            current !in queue.entries.indices || (current < queue.entries.size - 3 && hasDifferentSuccessor()) ||
            player.repeatMode != Player.REPEAT_MODE_OFF || waveExtensionJob?.isActive == true) return
        val generation = queueGeneration
        waveExtensionJob = scope.launch {
            val store = applicationNonSecretSettingsStore(applicationContext)
            val settings = store.settings.first()
            if (settings.accountSignedOut) return@launch
            val binding = settings.activeUserId?.let { user ->
                val device = settings.deviceId ?: return@let null
                val profile = settings.activeServerProfileId ?: return@let null
                ClientEventBinding(user, device, profile)
            }
            val remote = if (binding != null && app.autplay.myWaveNetworkAvailable(applicationContext)) {
                persistence.prepareWaveContinuation(queue, binding)?.let { request ->
                    PersonalWaveQueue.fetchContinuation {
                        AutPlayRuntime.serverFeatures(applicationContext, binding)
                            .continueWave(request.session, request.excludedRecordingIds)
                    }
                }
            } else null

            stateMutex.withLock {
                val active = restored ?: return@withLock
                if (generation != queueGeneration || active.snapshot.queueSnapshotId != queue.snapshot.queueSnapshotId ||
                    active.entries.lastOrNull()?.queueEntryId != queue.entries.last().queueEntryId ||
                    player.repeatMode != Player.REPEAT_MODE_OFF) return@withLock
                val latest = store.settings.first()
                if (latest.accountSignedOut || latest.activeServerProfileId != settings.activeServerProfileId ||
                    latest.activeUserId != settings.activeUserId || latest.deviceId != settings.deviceId ||
                    latest.serverBaseUrl != settings.serverBaseUrl || latest.streamBaseUrl != settings.streamBaseUrl ||
                    latest.m5Binding?.bindingCommitId != settings.m5Binding?.bindingCommitId) return@withLock

                val additions = persistence.extendWave(
                    queue.snapshot.queueSnapshotId, queue.entries.last().queueEntryId, queue.entries.size, binding,
                    app.autplay.myWaveNetworkAvailable(applicationContext), remote,
                )
                val advanceFromMissing = waveAdvancePastMissingEntry != null &&
                    waveAdvancePastMissingEntry == player.currentMediaItem?.mediaId &&
                    currentUnavailableReason().isMissingPlaybackAudio() && !hasDifferentSuccessor()
                waveAdvancePastMissingEntry = null
                if (additions.isEmpty()) return@withLock
                val updated = active.copy(entries = active.entries + additions)
                restored = updated
                queueEntryIndices = updated.entries.mapIndexed { i, entry -> entry.queueEntryId to i }.toMap()
                val resume = player.playbackState == Player.STATE_ENDED && player.playWhenReady && stopAfterQueueEntryId == null
                player.addMediaItems(additions.map { placeholder(it.queueEntryId) })
                if (resume || advanceFromMissing) player.seekTo(queue.entries.size, 0L)
                scheduleQueueResolution(updated, generation)
                if (advanceFromMissing) onlinePlayback.start()
                publishRuntimeState()
            }
        }
    }

    private fun hasDifferentSuccessor(activePlayer: Player = player) =
        activePlayer.hasNextMediaItem() && activePlayer.nextMediaItemIndex != activePlayer.currentMediaItemIndex

    private inner class PlayerListener : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            queueHasSuccessor.value = hasDifferentSuccessor(player)
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val generation = queueGeneration
            val playingEntryId = player.currentMediaItem?.mediaId
            scope.launch {
                stateMutex.withLock {
                    if (isPlaying) {
                        if (!player.isPlaying || generation != queueGeneration ||
                            playingEntryId != player.currentMediaItem?.mediaId) return@withLock
                        if (ensureSession() != null && observedPlaybackStartedAtMs == null) {
                            observedPlaybackStartedAtMs = SystemClock.elapsedRealtime()
                        }
                    } else {
                        logicalSession?.let { checkpointCurrent(it, sourcePositionMs()) }
                    }
                    publishRuntimeState()
                }
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val armed = repeatOnceEntry
            if (armed != null && (mediaItem?.mediaId != armed || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)) {
                repeatOnceEntry = null
                player.repeatMode = Player.REPEAT_MODE_OFF
            }
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) recovery.cancel()
            metadataTrack.value = mediaItem?.mediaMetadata?.extras?.getString("local_user_track_ref_id")
            notificationTarget.value = mediaItem?.mediaId to metadataTrack.value
            // Capture before later playlist edits or queued persistence can replace this occurrence.
            val departingMetrics = pendingTransitionMetrics
            val generation = queueGeneration
            scope.launch {
                stateMutex.withLock {
                    if (generation != queueGeneration ||
                        (mediaItem != null && mediaItem.mediaId !in queueEntryIndices)) return@withLock
                    val current = logicalSession
                    val isSameRestore = current?.queueEntryId?.value == mediaItem?.mediaId &&
                        reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
                    // A metadata replacement during repeat must not consume the
                    // departing occurrence's metrics before the actual repeat is finalized.
                    val transitionMetrics = departingMetrics
                        ?.takeIf { !isSameRestore && it.queueEntryId == current?.queueEntryId?.value }
                    if (!isSameRestore && pendingTransitionMetrics === departingMetrics) pendingTransitionMetrics = null
                    if (stopAfterQueueEntryId != null && stopAfterQueueEntryId != mediaItem?.mediaId) {
                        cancelSleepTimerLocked()
                    }
                    if (current != null && !isSameRestore) finalizeCurrentLocked(transitionMetrics)
                    val queue = restored ?: return@withLock
                    scheduleWaveExtension(queue)
                    scheduleQueueResolution(queue, queueGeneration)
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && player.currentMediaItem?.mediaId == mediaItem?.mediaId) {
                        // An explicit skip may leave a failed remote source for an already resolved local one.
                        settleCurrentSource(allowRetry = true)
                    }
                    if (player.isPlaying) {
                        if (ensureSession() != null) observedPlaybackStartedAtMs = SystemClock.elapsedRealtime()
                    } else if (!isSameRestore && mediaItem != null && player.currentMediaItem?.mediaId == mediaItem.mediaId) {
                        persistence.selectIdleEntry(
                            snapshotId = LocalId(queue.snapshot.queueSnapshotId),
                            entryId = LocalId(mediaItem.mediaId),
                            positionMs = sourcePositionMs(),
                            shuffleMode = if (player.shuffleModeEnabled) "SEEDED" else "OFF",
                            repeatMode = player.repeatMode.fromMedia3RepeatMode(),
                            seed = shuffleSeed,
                            nowMs = System.currentTimeMillis(),
                        )
                    }
                    publishRuntimeState()
                }
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) recovery.cancel()
            if (oldPosition.mediaItem?.mediaId != newPosition.mediaItem?.mediaId ||
                reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                val oldQueueEntryId = oldPosition.mediaItem?.mediaId
                if (oldQueueEntryId != null) {
                    pendingTransitionMetrics = PlayerMetricsSnapshot(
                        queueEntryId = oldQueueEntryId,
                        positionMs = if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
                            sourceTimelines[oldQueueEntryId]?.durationMs
                                ?: oldPosition.positionMs
                            else oldPosition.positionMs,
                        durationMs = sourceTimelines[oldQueueEntryId]?.durationMs ?: lastPlayerMetrics
                            ?.takeIf { it.queueEntryId == oldQueueEntryId }
                            ?.durationMs,
                    )
                }
            }
            if (reason != Player.DISCONTINUITY_REASON_SEEK) return
            scope.launch {
                stateMutex.withLock {
                    val positionMs = newPosition.positionMs
                    // A navigation seek belongs to the new session, never the departing item.
                    if (oldPosition.mediaItem?.mediaId != newPosition.mediaItem?.mediaId) return@withLock
                    val current = logicalSession
                    if (current == null) {
                        checkpointPlayerStateLocked()
                    } else {
                        logicalSession = LogicalListeningSession.seek(current, positionMs)
                        checkpointCurrent(requireNotNull(logicalSession), positionMs)
                    }
                    publishRuntimeState()
                }
            }
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            scope.launch {
                stateMutex.withLock {
                    if (shuffleModeEnabled && shuffleSeed == null) {
                        val size = player.mediaItemCount
                        shuffleSeed = System.currentTimeMillis()
                        player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(size, requireNotNull(shuffleSeed)))
                    }
                    checkpointPlayerStateLocked()
                    restored?.let { scheduleQueueResolution(it, queueGeneration) }
                    publishRuntimeState()
                }
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            if (repeatMode != Player.REPEAT_MODE_ONE) repeatOnceEntry = null
            scope.launch {
                stateMutex.withLock {
                    checkpointPlayerStateLocked()
                    restored?.let { scheduleQueueResolution(it, queueGeneration) }
                    publishRuntimeState()
                }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            capturePlayerMetrics()?.let { lastPlayerMetrics = it }
            if (playbackState == Player.STATE_ENDED) scope.launch {
                stateMutex.withLock {
                    // Only finalize if no queued command has replaced the ended queue.
                    if (player.playbackState == Player.STATE_ENDED) {
                        finalizeCurrentLocked(capturePlayerMetrics())
                        restored?.let {
                            scheduleWaveExtension(it)
                            scheduleQueueResolution(it, queueGeneration)
                        }
                        publishRuntimeState()
                    }
                }
            }
            else scope.launch { stateMutex.withLock { publishRuntimeState() } }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) recovery.cancel()
            if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) return
            scope.launch {
                stateMutex.withLock {
                    if (stopAfterQueueEntryId != null) cancelSleepTimerLocked()
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (player.playerError !== error) return
            recoveryOwner()?.let { recovery.error(it, SystemClock.elapsedRealtime(), isTransientPlaybackFailure(error)) }
            scope.launch {
                stateMutex.withLock {
                    logicalSession?.let { checkpointCurrent(it, sourcePositionMs()) }
                }
            }
        }
    }

    private fun String.toMedia3RepeatMode(): Int = when (this) {
        "ONE", "ONCE" -> Player.REPEAT_MODE_ONE
        "ALL" -> Player.REPEAT_MODE_ALL
        else -> Player.REPEAT_MODE_OFF
    }

    private fun Int.fromMedia3RepeatMode(): String = when (this) {
        Player.REPEAT_MODE_ONE -> if (repeatOnceEntry != null) "ONCE" else "ONE"
        Player.REPEAT_MODE_ALL -> "ALL"
        else -> "OFF"
    }

    companion object {
        const val ACTION_OBSERVE_ONLINE = "app.autplay.playback.OBSERVE_ONLINE"
        const val ACTION_TRANSFER_ONLINE = "app.autplay.playback.TRANSFER_ONLINE"
        const val ACTION_START_QUEUE = "app.autplay.playback.START_QUEUE"
        const val ACTION_PREPARE_QUEUE = "app.autplay.playback.PREPARE_QUEUE"
        const val ACTION_REFRESH_QUEUE = "app.autplay.playback.REFRESH_QUEUE"
        const val ACTION_NEXT = "app.autplay.playback.NEXT"
        const val ACTION_NEXT_IF_CURRENT = "app.autplay.playback.NEXT_IF_CURRENT"
        const val ACTION_PREVIOUS = "app.autplay.playback.PREVIOUS"
        const val ACTION_RESUME = "app.autplay.playback.RESUME"
        const val ACTION_PAUSE = "app.autplay.playback.PAUSE"
        const val ACTION_STOP = "app.autplay.playback.STOP"
        const val ACTION_SEEK = "app.autplay.playback.SEEK"
        const val ACTION_SET_SHUFFLE = "app.autplay.playback.SET_SHUFFLE"
        const val ACTION_SET_REPEAT = "app.autplay.playback.SET_REPEAT"
        const val ACTION_SCHEDULED_PLAY = "app.autplay.playback.SCHEDULED_PLAY"
        const val ACTION_SYNCHRONIZE_WAVE = "app.autplay.playback.SYNCHRONIZE_WAVE"
        const val ACTION_SCHEDULE_SLEEP_TIMER = "app.autplay.playback.SCHEDULE_SLEEP_TIMER"
        const val ACTION_STOP_AFTER_CURRENT_ITEM = "app.autplay.playback.STOP_AFTER_CURRENT_ITEM"
        const val ACTION_CANCEL_SLEEP_TIMER = "app.autplay.playback.CANCEL_SLEEP_TIMER"
        const val ACTION_SET_SPEED = "app.autplay.playback.SET_SPEED"
        const val ACTION_SET_CURRENT_LISTEN_TASTE_EXCLUDED = "app.autplay.playback.SET_CURRENT_LISTEN_TASTE_EXCLUDED"
        const val ACTION_SET_SESSION_TASTE_EXCLUDED = "app.autplay.playback.SET_SESSION_TASTE_EXCLUDED"
        const val EXTRA_QUEUE_SNAPSHOT_ID = "queue_snapshot_id"
        const val EXTRA_POSITION_MS = "position_ms"
        const val EXTRA_SHUFFLE_ENABLED = "shuffle_enabled"
        const val EXTRA_REPEAT_MODE = "repeat_mode"
        const val EXTRA_SCHEDULED_AT_MS = "scheduled_at_ms"
        const val EXTRA_WAVE_SEQUENCE = "wave_sequence"
        const val EXTRA_WAVE_VALID_UNTIL_MS = "wave_valid_until_ms"
        const val EXTRA_WAVE_START_PLAYBACK = "wave_start_playback"
        const val EXTRA_SLEEP_TIMER_DURATION_MS = "sleep_timer_duration_ms"
        const val EXTRA_EXPECTED_QUEUE_ENTRY_ID = "expected_queue_entry_id"
        const val EXTRA_SPEED = "speed"
        const val EXTRA_EXPECTED_LISTENING_EVENT_ID = "expected_listening_event_id"
        const val EXTRA_TASTE_EXCLUDED = "taste_excluded"
        private val APP_COMMAND_ACTIONS = setOf(
            ACTION_OBSERVE_ONLINE,
            ACTION_TRANSFER_ONLINE,
            ACTION_START_QUEUE,
            ACTION_PREPARE_QUEUE,
            ACTION_REFRESH_QUEUE,
            ACTION_NEXT,
            ACTION_NEXT_IF_CURRENT,
            ACTION_PREVIOUS,
            ACTION_RESUME,
            ACTION_PAUSE,
            ACTION_STOP,
            ACTION_SEEK,
            ACTION_SET_SHUFFLE,
            ACTION_SET_REPEAT,
            ACTION_SCHEDULED_PLAY,
            ACTION_SYNCHRONIZE_WAVE,
            ACTION_SCHEDULE_SLEEP_TIMER,
            ACTION_STOP_AFTER_CURRENT_ITEM,
            ACTION_CANCEL_SLEEP_TIMER,
            ACTION_SET_SPEED,
            ACTION_SET_CURRENT_LISTEN_TASTE_EXCLUDED,
            ACTION_SET_SESSION_TASTE_EXCLUDED,
        )
        private const val PERIODIC_CHECKPOINT_MS = 15_000L
        private const val ARTIST_PREFETCH_TIMEOUT_MS = 8_000L
        private const val MAX_PREFETCH_ARTISTS = 3
        private const val TRANSITION_VOLUME_UPDATE_MS = 50L
        private const val MAX_CHECKPOINT_DELTA_MS = 300_000L
        private val ORDINARY_QUEUE_TYPES = setOf("USER", "SEARCH", "LIBRARY", "PLAYLIST")
    }
}

internal fun resolveCurrentTrackRefId(
    queueEntryId: String?,
    entries: List<Pair<String, String>>,
): String? = entries.firstOrNull { (entryId, _) -> entryId == queueEntryId }?.second

/** A guest queue needs a fresh process-local command and is never restored as ambient authority. */
internal object GuestQueueRestorePolicy {
    fun allows(queueType: String, requiredSnapshotId: String?): Boolean =
        queueType != "GUEST_WAVE" || !requiredSnapshotId.isNullOrBlank()
}

@UnstableApi
internal class AutPlaySessionCallback(
    private val applicationPackage: String,
    private val feedback: (String, String?) -> ListenableFuture<SessionResult> = { _, _ ->
        Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
    },
    private val canUseAccount: () -> Boolean = { true },
    private val interceptEndedPlay: () -> Boolean = { false },
    private val onPlayerCommand: (Int) -> Unit = {},
) : MediaSession.Callback {
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo, playerCommand: Int): Int {
        if (!canUseAccount() || !isControllerAllowed(controller.packageName, controller.isTrusted)) return SessionError.ERROR_PERMISSION_DENIED
        if (playerCommand == Player.COMMAND_PLAY_PAUSE && interceptEndedPlay()) return SessionResult.RESULT_INFO_SKIPPED
        onPlayerCommand(playerCommand)
        return SessionResult.RESULT_SUCCESS
    }

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult = if (isControllerAllowed(controller.packageName, controller.isTrusted)) {
        MediaSession.ConnectionResult.accept(
            PlaybackNotification.commands(),
            MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS,
        )
    } else {
        MediaSession.ConnectionResult.reject()
    }

    internal fun isControllerAllowed(packageName: String, trusted: Boolean): Boolean =
        packageName == applicationPackage || trusted

    override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
        if (!canUseAccount() || !isControllerAllowed(controller.packageName, controller.isTrusted)) {
            return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
        }
        if (customCommand.customAction !in setOf(PlaybackNotification.ACTION_LIKE, PlaybackNotification.ACTION_DISLIKE, PlaybackNotification.ACTION_LIBRARY_NEXT)) {
            return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
        }
        val entryId = args.getString(PlaybackNotification.EXTRA_QUEUE_ENTRY_ID)
            ?: customCommand.customExtras.getString(PlaybackNotification.EXTRA_QUEUE_ENTRY_ID)
        return feedback(customCommand.customAction, entryId)
    }
}
