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
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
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
import app.autplay.application.artist.ArtistExclusions
import app.autplay.application.artist.artistScope
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.playback.OnlinePlaybackCheckpoint
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.playback.PortablePlaybackEntry
import app.autplay.application.playback.RestoredPlaybackQueue
import app.autplay.application.recommendation.PersonalWaveFetch
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.data.settings.StreamQuality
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
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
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
    private val sessionArtwork by lazy { PlaybackArtwork(java.io.File(filesDir, "metadata-art")) }
    private val stateMutex = Mutex()
    private lateinit var player: ExoPlayer
    private lateinit var moments: MomentPlayer
    private val platformSession = lazy(LazyThreadSafetyMode.NONE) { createMediaSession() }
    private val mediaSession by platformSession
    private lateinit var persistence: PlaybackPersistenceRepository
    private lateinit var libraryRepository: LibraryVerticalSliceRepository
    private lateinit var sourceResolver: AndroidPlaybackSourceResolver
    private var restored: RestoredPlaybackQueue? = null
    private val seekBuffer = VaultSeekBuffer()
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
    private var queueSelectionJob: Job? = null
    private var queueCleanupJob: Job? = null
    private var waveAdvancePastMissingEntry: String? = null
    private var queueRestoreRequest = 0L
    private val resolutionJobs = mutableMapOf<String, Job>()
    private val resolvedQueueEntryIds = mutableSetOf<String>()
    private var queueEntryIndices: Map<String, Int> = emptyMap()
    private var lastPlayerMetrics: PlayerMetricsSnapshot? = null
    private var pendingTransitionMetrics: PlayerMetricsSnapshot? = null
    private val transitions = ListeningTransitions()
    private val metadataTarget = MutableStateFlow<Pair<String?, String?>>(null to null)
    private val metadataTrack = metadataTarget.map { it.second }.distinctUntilChanged()
    private val playbackRequested = MutableStateFlow(false)
    private val pausedOpusResume = PausedOpusResume(scope)
    private val queueHasSuccessor = MutableStateFlow(false)
    private var smoothTrackTransitions = false
    private var repeatOnceEntry: String? = null
    private var personalWavePreload = false
    private val sourceTimelines = mutableMapOf<String, PlaybackSourceTimeline>()
    private val recovery = PlaybackRecoveryPolicy()
    private val quality = StreamQualityPolicy()
    private val suppressWarmup = MutableStateFlow(false)
    private var activePlaybackProfileId: String? = null
    private val audioPreferences = PlaybackAudioPreferences()

    private var accountSignedOut: Boolean? = null
    private val onlineBinding = MutableStateFlow<ClientEventBinding?>(null)
    private val artistExclusions by lazy { ArtistExclusions(AutPlayRuntime.database(applicationContext)) }
    private val artistPlaybackChanges = MutableStateFlow(0L)
    private lateinit var onlinePlayback: OnlinePlaybackDevice

    override fun onCreate() {
        super.onCreate()
        val serviceContext = applicationContext
        val streamHttp = lazy {
            PlaybackMediaSourceFactory.streamHttp(
                early = app.autplay.BuildConfig.EARLY_STREAM_CONNECT,
                coldStart = app.autplay.BuildConfig.COLD_STREAM_CONNECT,
            )
        }
        scope.launch(Dispatchers.IO) {
            VaultPlaybackAdmission.prepareClient(serviceContext)
            streamHttp.value
        }
        val database = AutPlayRuntime.database(applicationContext)
        libraryRepository = LibraryVerticalSliceRepository(database, syncScheduler = AutPlayRuntime.syncScheduler(applicationContext))
        persistence = PlaybackPersistenceRepository(database, libraryRepository)
        sourceResolver = AndroidPlaybackSourceResolver.production(applicationContext, database)
        // create() initializes DownloadManager on the service looper before the
        // background factory can access the shared caches.
        val vaultFactory = lazy {
            PlaybackMediaSourceFactory.cachedVault(serviceContext, streamHttp.value, app.autplay.BuildConfig.STREAM_WINDOW)
        }
        val vaultSources = DataSource.Factory { vaultFactory.value.createDataSource() }
        val sources = PlaybackMediaSourceFactory.create(this, ::onSourceTimeline, vaultSources)
        scope.launch(Dispatchers.IO) { vaultFactory.value }
        player = ExoPlayer.Builder(this, PlaybackRenderersFactory(this, audioPreferences))
            .setMediaSourceFactory(sources)
            .setLoadControl(PlaybackTransitions.loadControl(seekBuffer))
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
                // A failed or delayed settings read must never expose an old mute at full gain.
                it.volume = 0f
                if (app.autplay.BuildConfig.DEBUG && packageName == "app.autplay.qa.musicshare") {
                    // Silence only the isolated instrumentation player, before prepare().
                    // PCM analysis runs upstream of the output gain.
                    if (qaSilentOutput) it.volume = 0f
                    qaPlayerObserver?.let { observer ->
                        it.addListener(observer)
                        if (observer is androidx.media3.exoplayer.analytics.AnalyticsListener) {
                            it.addAnalyticsListener(observer)
                        }
                    }
                }
            }
        PlayerGain.bind(scope, applicationNonSecretSettingsStore(applicationContext)) { gain ->
            if (!(app.autplay.BuildConfig.DEBUG && packageName == "app.autplay.qa.musicshare" && qaSilentOutput)) {
                player.volume = gain
            }
        }
        onlinePlayback = OnlinePlaybackDevice(
            scope = scope,
            binding = { onlineBinding.value },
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
            authorizationChanged = ::updateNetworkPriority,
        )
        moments = MomentPlayer(this, scope, player, { stopAfterQueueEntryId != null },
            authorize = { onlinePlayback.start(it) }, resume = ::resumeSelectedTrack,
            cancelResume = {
                pausedOpusResume.cancel()
                onlinePlayback.cancelStart()
            })
        scope.launch { onlinePlayback.monitor() }
        // A controller bind still gets the session synchronously in onGetSession.
        // On an explicit cold launch, let Room and the first source lookup start first.
        if (!overlapPlaybackStartup || PlaybackQueueLaunch.pending.get() == null) {
            platformSession.value
        }
        if (PlaybackQueueLaunch.pending.get() == null) {
            scope.launch { restoreQueue() }
        }
        val playbackSettings = applicationNonSecretSettingsStore(applicationContext).settings
        scope.launch {
            playbackSettings.map { it.activeServerProfileId?.value }.distinctUntilChanged().collectLatest { profile ->
                combine(artistExclusions.changes(profile), artistPlaybackChanges) { _, _ -> Unit }.collect {
                    try {
                        reconcileArtistRules(profile)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Keep the rule durable. Restore and every subsequent change retry reconciliation.
                        if (restored?.entries?.any { it.automatic } == true) player.pause()
                    }
                }
            }
        }
        // A veto can arrive after Media3 has already resolved the next two items.
        // Leave the audible item to the normal feedback/skip command.
        scope.launch {
            val changes = database.invalidationTracker.createFlow(
                "user_track_preference", "user_track_ref", "tombstone", "aggregate_redirect",
            )
            combine(changes, playbackSettings.map { it.accountSignedOut to it.activeServerProfileId }.distinctUntilChanged(),
                PlaybackRuntimeState.state.map { it.queueEntryId }.distinctUntilChanged()) { _, owner, _ -> owner }
                .collectLatest { (signedOut, profile) ->
                    val queue = restored ?: return@collectLatest
                    val generation = queueGeneration
                    for (index in upcomingQueueIndices(queue.entries.size, 3).drop(1)) {
                        if (!queue.requiresWaveCheck(index)) continue
                        val entry = queue.entries[index]
                        val allowed = !signedOut && profile?.value == queue.snapshot.serverProfileId &&
                            database.libraryDao().wavePlaybackAllowed(profile?.value ?: "legacy-unscoped", entry.localUserTrackRefId)
                        stateMutex.withLock {
                            if (generation != queueGeneration || index == player.currentMediaItemIndex ||
                                index >= player.mediaItemCount || player.getMediaItemAt(index).mediaId != entry.queueEntryId)
                                return@withLock
                            val blocked = player.getMediaItemAt(index).mediaMetadata.extras
                                ?.getString("unavailable_reason") == WAVE_EXCLUDED
                            if (blocked != allowed) return@withLock
                            resolutionJobs.remove(entry.queueEntryId)?.cancel()
                            if (allowed) {
                                resolvedQueueEntryIds.remove(entry.queueEntryId)
                                player.replaceMediaItem(index, placeholder(entry.queueEntryId))
                                scheduleResolveIndex(queue, index, generation)
                            } else {
                                resolvedQueueEntryIds.add(entry.queueEntryId)
                                player.replaceMediaItem(index, excludedWaveItem(queue, index))
                            }
                        }
                    }
                }
        }
        scope.launch {
            combine(metadataTarget, playbackRequested) { target, _ -> target }.collectLatest { (entry, track) ->
                if (entry != null && track != null) watchDownloadedAudio(entry, track)
            }
        }
        scope.launch {
            val catalog by lazy { RoomArtistCatalogPort(database) }
            val repository by lazy { CoreProductRepository(database) }
            val cache by lazy { AutPlayRuntime.artistPages(applicationContext) }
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
                            // The catalogue has a shared provider gate. Warm the playing artist first.
                            withContext(Dispatchers.IO) {
                                for (artist in artists) {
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
                    if (settings.accountSignedOut) {
                        // A pending restore can outlive the account, even for an entirely local queue.
                        queueAutoplay.pause(onlinePlayback)
                        recovery.cancel()
                        scheduledPlayJob?.cancel()
                        cancelWaveSynchronization()
                        player.pause()
                    }
                    val binding = if (settings.accountSignedOut) null else settings.activeServerProfileId?.let { profile ->
                        val user = settings.activeUserId ?: return@let null
                        val device = settings.deviceId ?: return@let null
                        ClientEventBinding(user, device, profile)
                    }
                    if (onlineBinding.value != binding) {
                        pausedOpusResume.cancel()
                        seekBuffer.clear()
                        PlaybackRangeSeek.clear()
                    }
                    onlineBinding.value = binding
                    val profileId = settings.activeServerProfileId?.value
                    if (activePlaybackProfileId != profileId || settings.accountSignedOut) {
                        pausedOpusResume.cancel()
                        moments.cancel()
                        if (restored?.snapshot?.listeningContext == "MOMENT") player.pause()
                        recovery.cancel()
                        quality.reset()
                        suppressWarmup.value = false
                    }
                    activePlaybackProfileId = profileId
                    audioPreferences.value = settings.playbackAudio
                    if (quality.preferred != settings.streamQuality) {
                        quality.reset(settings.streamQuality)
                        suppressWarmup.value = false
                        if (!settings.accountSignedOut) {
                            // Keep already resolved successors in sync as well as future resolutions.
                            for (index in 0 until player.mediaItemCount) {
                                if (index == player.currentMediaItemIndex) continue
                                val item = player.getMediaItemAt(index)
                                val updated = item.withEconomyStream(quality.economy(null))
                                if (updated !== item) player.replaceMediaItem(index, updated)
                            }
                            applyStreamQuality()
                        }
                    }
                    if (smoothTrackTransitions != settings.smoothTrackTransitions) {
                        smoothTrackTransitions = settings.smoothTrackTransitions
                        updatePreloadConfiguration()
                    }
                }
            }
        }
        // Both preload policies need the same network snapshot and callback.
        val connection = waveConnections(getSystemService(android.net.ConnectivityManager::class.java))
            .flowOn(Dispatchers.IO)
            .shareIn(scope, SharingStarted.Eagerly, replay = 1)
        scope.launch {
            combine(playbackSettings, connection) { settings, link ->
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
            combine(playingAlbum, playbackSettings, connection, suppressWarmup) { snapshotId, settings, link, suppressed ->
                snapshotId.takeIf { !suppressed && settings.streamQuality == StreamQuality.ORIGINAL &&
                    link.prefetch(settings.downloadOnMeteredNetwork) != WavePrefetchMode.OFF }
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
                            vault?.let { warmStreamPrefix(vaultSources, it.runtimeUri) }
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
            // Cancel both held and in-flight requests on a skip, sign-out or profile switch.
            combine(metadataTarget, onlineBinding) { target, owner -> target to owner }.collectLatest { (target, owner) ->
                val (entryId, id) = target
                val binding = owner ?: return@collectLatest
                val item = player.currentMediaItem ?: return@collectLatest
                val uri = item.localConfiguration?.uri ?: return@collectLatest
                if (id == null || item.mediaId != entryId || uri.scheme != AndroidPlaybackSourceResolver.VAULT_SCHEME ||
                    binding.serverProfileId.value != uri.authority ||
                    item.mediaMetadata.extras?.getString("local_user_track_ref_id") != id) return@collectLatest
                updateNetworkPriority()
                PlaybackNetworkPriority.current.awaitAudio()
                if (player.currentMediaItem?.mediaId != entryId || onlineBinding.value != binding) return@collectLatest
                try {
                    val api = AutPlayRuntime.serverFeatures(applicationContext, binding)
                    metadataRepository.loadForPlayback(binding.serverProfileId.value, id, api::trackMetadata, api::metadataArtwork)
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
                        val bytes = withContext(Dispatchers.IO) { sessionArtwork.thumbnail(art?.filePath) }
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
                updateNetworkPriority()
                stateMutex.withLock {
                    val position = sourcePositionMs()
                    val owner = streamOwner()
                    val buffering = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING
                    if (quality.delayed(owner, SystemClock.elapsedRealtime(), position, buffering)) {
                        applyStreamQuality()
                        return@withLock
                    }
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

    private fun createMediaSession(): MediaSession {
        // The system player and headset can use either Media3 command. Intercept the
        // actual player call, after controller authorization, instead of guessing from a seek.
        val sessionPlayer = object : ForwardingPlayer(player) {
            override fun prepare() {
                // Only play can re-resolve a failed lookup. Preparing its marker would buffer indefinitely.
                if (accountSignedOut == true || variantLookupFailed()) return
                if (playbackState == Player.STATE_IDLE && !playWhenReady &&
                    currentMediaItem?.isEconomyStream() == true && pausedOpusTarget(null) != null) {
                    pausedOpusResume.deferSystemPrepare({ pausedOpusTarget(null) }) {
                        settleCurrentSource(allowRetry = true)
                    }
                } else super.prepare()
            }

            // COMMAND_PLAY_PAUSE alone cannot distinguish a second pause from a new play.
            // Keep the command in Media3's queue and check the grant at the actual play call.
            override fun play() {
                moments.cancel()
                pausedOpusResume.cancel()
                if (accountSignedOut != false || !ownsMomentQueue()) return
                if (resumePausedOpus(ResumeOrigin.SYSTEM)) return
                if (variantLookupFailed() || onlinePlayback.needsPlaybackGrant() ||
                    (onlinePlayback.requiresAuthorization() && missingWaveAudio())) {
                    onlinePlayback.start()
                } else if (!resumeEndedWave()) {
                    super.play()
                }
            }

            override fun stop() {
                moments.cancel()
                pausedOpusResume.cancel()
                super.stop()
            }

            override fun pause() {
                moments.cancel()
                pausedOpusResume.cancel()
                queueAutoplay.pause(onlinePlayback)
                waveAdvancePastMissingEntry = null
                super.pause()
            }

            override fun setPlayWhenReady(playWhenReady: Boolean) {
                if (playWhenReady) play() else pause()
            }

            override fun seekTo(positionMs: Long) {
                prepareManualSeek(positionMs)
                super.seekTo(positionMs)
            }

            override fun seekToDefaultPosition() {
                // handlePlayButtonAction seeks to the beginning before play on an ended item.
                // A personal wave continues at the tail instead of replaying the last entry.
                if (playbackState == Player.STATE_ENDED &&
                    PersonalWaveSession.isPersonalQueue(restored?.snapshot?.sourceContextId)) return
                super.seekToDefaultPosition()
            }

            override fun seekToNextMediaItem() = seekManualNext()
            override fun seekToNext() = seekManualNext(allowLiveEdge = true)
        }
        val session = MediaSession.Builder(this, sessionPlayer)
            .setSessionActivity(PlaybackNotification.sessionActivity(this))
            .setMediaButtonPreferences(PlaybackNotification.buttons(this, null, null, false))
            .setCallback(AutPlaySessionCallback(packageName, ::handleNotificationFeedback, canUseAccount = { accountSignedOut == false }) { command ->
                if (command == Player.COMMAND_STOP) {
                    queueAutoplay.pause(onlinePlayback)
                    waveAdvancePastMissingEntry = null
                }
                val navigation = command == Player.COMMAND_SEEK_TO_MEDIA_ITEM ||
                    command == Player.COMMAND_SEEK_TO_NEXT || command == Player.COMMAND_SEEK_TO_PREVIOUS ||
                    command == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM || command == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
                if (navigation) PlaybackRuntimeState.selection.incrementAndGet()
                if (navigation || command == Player.COMMAND_STOP || command == Player.COMMAND_SET_MEDIA_ITEM ||
                    command == Player.COMMAND_CHANGE_MEDIA_ITEMS) pausedOpusResume.cancel()
                if (navigation || command == Player.COMMAND_STOP || command == Player.COMMAND_PLAY_PAUSE ||
                    command == Player.COMMAND_SET_MEDIA_ITEM || command == Player.COMMAND_CHANGE_MEDIA_ITEMS ||
                    command == Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) {
                    queueSelectionJob?.cancel()
                    recovery.cancel()
                }
            })
            .build()
        val database = AutPlayRuntime.database(applicationContext)
        scope.launch {
            metadataTarget.collectLatest { (entryId, id) ->
                session.setMediaButtonPreferences(PlaybackNotification.buttons(this@AutPlayPlaybackService, entryId, null, false))
                if (id == null) return@collectLatest
                val ref = withContext(Dispatchers.IO) { database.libraryDao().trackRef(id) } ?: return@collectLatest
                combine(database.libraryDao().observePreference(id), applicationNonSecretSettingsStore(applicationContext).settings, queueHasSuccessor) { preference, settings, hasNext ->
                    val owned = !settings.accountSignedOut && ref.deletedAtMs == null && ref.serverProfileId == (settings.activeServerProfileId?.value ?: "legacy-unscoped")
                    val libraryNext = owned && !hasNext &&
                        !app.autplay.application.recommendation.PersonalWaveSession.isPersonalQueue(restored?.snapshot?.sourceContextId) &&
                        restored?.snapshot?.queueType in ORDINARY_QUEUE_TYPES &&
                        nextLibraryCandidate(ref.serverProfileId, id, settings.activeServerProfileId != null) != null
                    Triple(preference?.preference, owned, libraryNext)
                }.collectLatest { (preference, owned, libraryNext) ->
                    stateMutex.withLock {
                        val item = player.currentMediaItem ?: return@withLock
                        if (item.mediaId != entryId || item.mediaMetadata.extras?.getString("local_user_track_ref_id") != id) return@withLock
                        session.setMediaButtonPreferences(PlaybackNotification.buttons(this@AutPlayPlaybackService, item.mediaId, preference, owned, libraryNext))
                    }
                }
            }
        }
        return session
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = mediaSession

    /** Capture the rated entry before any navigation or asynchronous Room work. */
    private suspend fun nextLibraryCandidate(profile: String, track: String, server: Boolean): String? {
        val candidates = AutPlayRuntime.database(applicationContext).libraryDao()
            .nextPlayableLibraryTracks(profile, track, server)
        val blocked = artistExclusions.blockedTracks(profile, candidates)
        return candidates.firstOrNull { it !in blocked }
    }

    private fun handleNotificationFeedback(action: String, expectedEntryId: String?): ListenableFuture<SessionResult> {
        val autoplayOrder = queueAutoplay.issue()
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
                        if (player.currentMediaItem?.mediaId != expectedEntryId ||
                            snapshot == null || snapshot.queueType !in ORDINARY_QUEUE_TYPES || settings.accountSignedOut ||
                            app.autplay.application.recommendation.PersonalWaveSession.isPersonalQueue(snapshot.sourceContextId)) {
                            result.set(SessionResult(SessionError.ERROR_INVALID_STATE))
                            return@withLock
                        }
                        if (hasDifferentSuccessor()) {
                            seekManualNext()
                            result.set(SessionResult(SessionResult.RESULT_SUCCESS))
                            return@withLock
                        }
                        val next = nextLibraryCandidate(ref.serverProfileId, trackId, binding != null)
                        if (next == null || player.currentMediaItem?.mediaId != expectedEntryId) {
                            result.set(SessionResult(SessionError.ERROR_INVALID_STATE))
                            return@withLock
                        }
                        val entries = listOf(trackId, next).map { id -> app.autplay.application.playback.NewPlaybackQueueEntry(
                            LocalId.random(), LocalId(id), "HOME", "LOCAL_THEN_VAULT", automatic = id == next) }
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
                    if (preference == "DISLIKED" && player.playWhenReady && restored?.snapshot?.queueType in ORDINARY_QUEUE_TYPES && player.currentMediaItem?.mediaId == expectedEntryId) {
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
                    restoreQueue(requiredSnapshotId = it.value, autoplayOrder = autoplayOrder)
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
        if (intent != null && intent.action in setOf(ACTION_START_QUEUE, ACTION_PAUSE, ACTION_STOP) &&
            !intent.hasExtra(EXTRA_AUTOPLAY_ORDER)) {
            intent.putExtra(EXTRA_AUTOPLAY_ORDER, queueAutoplay.issue())
        }
        if (intent?.action == ACTION_START_QUEUE || intent?.action == ACTION_PREPARE_QUEUE) {
            PlaybackQueueLaunch.delivered(intent.getStringExtra(EXTRA_QUEUE_SNAPSHOT_ID))
            // A controller bind may also have started an ambient read before dispatch.
            queueRestoreRequest++
        }
        if (accountSignedOut == true && intent?.action in APP_COMMAND_ACTIONS && intent?.action !in setOf(ACTION_PAUSE, ACTION_STOP)) return START_NOT_STICKY
        if (accountSignedOut == null && intent?.action in APP_COMMAND_ACTIONS) {
            scope.launch {
                val initial = applicationNonSecretSettingsStore(applicationContext).settings.first()
                if (accountSignedOut == null) {
                    activePlaybackProfileId = initial.activeServerProfileId?.value
                    accountSignedOut = initial.accountSignedOut
                }
                onStartCommand(intent, flags, startId)
            }
            return START_NOT_STICKY
        }
        val requestId = intent?.getStringExtra(PendingPlayback.EXTRA)
        if (requestId != null) {
            val request = PendingPlayback.active?.takeIf { it.id == requestId && it.claim() } ?: return START_NOT_STICKY
            scope.launch {
                try {
                    val target = request.target
                    val queue = target.queue as? app.autplay.application.playback.ActiveQueueContext.Loaded ?: return@launch
                    // Media3 can publish the successor before onMediaItemTransition has saved it.
                    // Read behind the pending transition, then recheck the original voice target.
                    val durable = stateMutex.withLock {
                        AutPlayRuntime.database(applicationContext).queueDao().activeSnapshotOnce()
                    } ?: return@launch
                    val settings = applicationNonSecretSettingsStore(applicationContext).settings.first()
                    if (!request.live() || settings.accountSignedOut || accountSignedOut != false ||
                        settings.activeServerProfileId != target.owner?.serverProfileId ||
                        settings.activeUserId != target.owner?.userId || onlineBinding.value != target.owner?.copy(journalEpoch = null) ||
                        durable.serverProfileId != target.owner?.serverProfileId?.value ||
                        queue.snapshotId != durable.queueSnapshotId || queue.currentEntryId != durable.currentEntryId ||
                        queue.queueType != durable.queueType || restored?.snapshot?.queueSnapshotId != queue.snapshotId ||
                        restored?.snapshot?.queueType !in ORDINARY_QUEUE_TYPES || !request.command.available(player, queue) ||
                        request.command is PlaybackCommand.NextIfCurrent && !player.playWhenReady ||
                        PlaybackRuntimeState.online.value.otherDevice != null || PlaybackRuntimeState.online.value.transferring
                    ) return@launch
                    handleAuthorizedCommand(intent, request)
                    request.delivered.complete(true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Fail closed on authority read errors. No retries for transient voice commands.
                } finally {
                    request.delivered.complete(false)
                }
            }
            return START_NOT_STICKY
        }
        handleAuthorizedCommand(intent, null)
        return super.onStartCommand(intent, flags, startId)
    }

    private fun handleAuthorizedCommand(intent: Intent?, request: PendingPlayback?) {
        when (intent?.action) {
            ACTION_PAUSE, ACTION_STOP, ACTION_SEEK, ACTION_NEXT, ACTION_NEXT_IF_CURRENT, ACTION_PREVIOUS,
            ACTION_START_QUEUE, ACTION_PREPARE_QUEUE, ACTION_SELECT_QUEUE_ENTRY -> {
                moments.cancel()
                // A seek within the same item keeps the pending play and its new position.
                if (intent.action != ACTION_SEEK) pausedOpusResume.cancel()
                queueSelectionJob?.cancel()
            }
            ACTION_RESUME, ACTION_REFRESH_QUEUE -> {
                pausedOpusResume.cancel()
                moments.cancel()
            }
        }
        // Revoke before asynchronous Room work can wait behind a recovery checkpoint.
        if (intent?.action in setOf(ACTION_START_QUEUE, ACTION_PREPARE_QUEUE, ACTION_REFRESH_QUEUE)) recovery.cancel()
        when (intent?.action) {
            ACTION_OBSERVE_ONLINE -> Unit
            ACTION_TRANSFER_ONLINE -> if (restored?.snapshot?.listeningContext != "MOMENT" &&
                (restored?.snapshot?.queueType in ORDINARY_QUEUE_TYPES || restored == null)) {
                pausedOpusResume.cancel()
                onlinePlayback.transfer()
            }
            ACTION_START_QUEUE -> scope.launch {
                onlinePlayback.cancelStart()
                val requested = intent.getStringExtra(EXTRA_QUEUE_SNAPSHOT_ID)
                restoreQueue(requiredSnapshotId = requested,
                    autoplayOrder = intent.getLongExtra(EXTRA_AUTOPLAY_ORDER, 0L))
            }
            ACTION_PREPARE_QUEUE -> scope.launch {
                val requested = intent.getStringExtra(EXTRA_QUEUE_SNAPSHOT_ID)
                restoreQueue(requiredSnapshotId = requested)
            }
            ACTION_REFRESH_QUEUE -> scope.launch {
                val requested = intent.getStringExtra(EXTRA_QUEUE_SNAPSHOT_ID)
                refreshQueue(requested)
            }
            ACTION_SELECT_QUEUE_ENTRY -> selectQueueEntry(
                intent.getStringExtra(EXTRA_QUEUE_SNAPSHOT_ID) ?: return,
                intent.getStringExtra(EXTRA_TARGET_QUEUE_ENTRY_ID) ?: return,
                intent.getLongExtra(EXTRA_SELECTION, -1L),
                intent.getStringExtra(EXTRA_EXPECTED_QUEUE_ENTRY_ID),
            )
            ACTION_NEXT -> moveWithinOrdinaryQueue(next = true, request = request)
            ACTION_NEXT_IF_CURRENT -> moveWithinOrdinaryQueue(
                next = true,
                expectedQueueEntryId = intent.getStringExtra(EXTRA_EXPECTED_QUEUE_ENTRY_ID),
                resume = true,
                request = request,
            )
            ACTION_PREVIOUS -> moveWithinOrdinaryQueue(next = false, request = request)
            ACTION_RESUME -> {
                if (request != null && player.playWhenReady && player.playbackState != Player.STATE_ENDED) return
                if (player.playbackState == Player.STATE_ENDED) {
                    onlinePlayback.start { if (request == null || request.live()) resumeSelectedTrack() }
                    return
                }
                recovery.cancel()
                if (resumePausedOpus(ResumeOrigin.ACTION_RESUME, request)) return
                if (!variantLookupFailed()) settleCurrentSource(allowRetry = true)
                onlinePlayback.start { if (request == null || request.live()) resumeSelectedTrack() }
            }
            ACTION_PAUSE -> {
                waveAdvancePastMissingEntry = null
                queueAutoplay.pause(onlinePlayback, intent.getLongExtra(EXTRA_AUTOPLAY_ORDER, 0L))
                cancelWaveSynchronization()
                scheduledPlayJob?.cancel()
                scheduledPlayJob = null
                player.pause()
            }
            ACTION_STOP -> scope.launch {
                waveAdvancePastMissingEntry = null
                queueAutoplay.pause(onlinePlayback, intent.getLongExtra(EXTRA_AUTOPLAY_ORDER, 0L))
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
                    val positionMs = intent.getLongExtra(EXTRA_POSITION_MS, 0).coerceAtLeast(0)
                    if (expected != null) {
                        recovery.cancel()
                        prepareManualSeek(positionMs)
                    } else seekBuffer.clear()
                    player.seekTo(positionMs)
                }
            }
            ACTION_SET_SHUFFLE -> player.shuffleModeEnabled = intent.getBooleanExtra(EXTRA_SHUFFLE_ENABLED, false)
            ACTION_SET_REPEAT -> {
                val entry = intent.getStringExtra(EXTRA_EXPECTED_QUEUE_ENTRY_ID)
                if (entry == null) {
                    repeatOnceEntry = if (intent.getStringExtra(EXTRA_REPEAT_MODE) == "ONCE") {
                        if (request == null) return
                        player.currentMediaItem?.mediaId ?: return
                    } else null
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
                } else return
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
    }

    override fun onDestroy() {
        PlayerGain.disconnect()
        PlaybackRangeSeek.clear()
        // Service callbacks and every player read run on the player looper. Persist this immutable
        // snapshot independently: lifecycle teardown must never block behind Room or stateMutex.
        val rest = moments.shutdownRest()
        val shutdownCheckpoint = logicalSession?.let { current ->
            val position = metricsFor(current)?.positionMs
            ShutdownCheckpoint(
                current = current,
                positionMs = position ?: sourcePositionMs(),
                observedPlaybackDeltaMs = collectObservedDelta(current, position, continueIfPlaying = false,
                    now = rest?.startedAt ?: SystemClock.elapsedRealtime()),
                shuffleMode = if (player.shuffleModeEnabled) "SEEDED" else "OFF",
                repeatMode = player.repeatMode.fromMedia3RepeatMode(),
                seed = shuffleSeed,
                nowMs = System.currentTimeMillis(),
            )
        }
        moments.close()
        val cancelledService = requireNotNull(scope.coroutineContext[Job])
        scope.cancel()
        cancelResolutionJobs(resolutionJobs)
        resolvedQueueEntryIds.clear()
        if (platformSession.isInitialized()) mediaSession.release()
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
        PlaybackNetworkPriority.current.update(false, false, 0, null)
        player.release()
        if (rest != null) {
            val stoppedAt = System.currentTimeMillis()
            PlaybackShutdownPersistence.enqueue(cancelledService) {
                persistence.finishMomentRest(rest.snapshot, rest.from, rest.next, shutdownCheckpoint?.current,
                    shutdownCheckpoint?.observedPlaybackDeltaMs ?: 0L, stoppedAt)
            }
        } else shutdownCheckpoint?.let { checkpoint ->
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

    private var reflectedEntries = emptyList<String>()
    private inline fun updatePlayerQueue(size: Int, change: () -> Unit) {
        val limit = PlaybackNotification.MAX_PLATFORM_QUEUE_SIZE
        val wasLarge = player.mediaItemCount > limit
        val large = size > limit
        // Disable the platform list before publishing a large timeline. Restore it only after
        // the player has replaced that timeline, otherwise Media3 sends the old list again.
        if (large && !wasLarge) updateNotificationCommands(size)
        change()
        reflectedEntries = List(player.mediaItemCount) { player.getMediaItemAt(it).mediaId }
        if (!large && wasLarge) updateNotificationCommands(size)
    }

    private fun updateNotificationCommands(size: Int) {
        val controller = mediaSession.mediaNotificationControllerInfo ?: return
        mediaSession.setAvailableCommands(controller, PlaybackNotification.commands(), PlaybackNotification.playerCommands(size))
    }

    private suspend fun restoreQueue(requiredSnapshotId: String? = null, autoplayOrder: Long? = null) {
        val request = ++queueRestoreRequest
        PlaybackShutdownPersistence.awaitPending()
        val plan = stateMutex.withLock {
            // An older ambient restore must never overwrite a later explicit play/prepare command.
            if (request != queueRestoreRequest) return@withLock null
            audioPreferences.value = applicationNonSecretSettingsStore(applicationContext).settings.first().playbackAudio
            var queue = persistence.restoreActive(liveListeningEventId = logicalSession?.listeningEventId) ?: return@withLock null
            if (!GuestQueueRestorePolicy.allows(queue.snapshot.queueType, requiredSnapshotId)) {
                return@withLock null
            }
            if (requiredSnapshotId != null && queue.snapshot.queueSnapshotId != requiredSnapshotId) {
                return@withLock null
            }
            val momentList = if (queue.snapshot.listeningContext == "MOMENT") {
                val id = queue.snapshot.sourceContextId?.removePrefix("moments:") ?: return@withLock null
                val profile = queue.snapshot.serverProfileId ?: "legacy-unscoped"
                val settings = applicationNonSecretSettingsStore(applicationContext).settings.first()
                if (settings.accountSignedOut || (settings.activeServerProfileId?.value ?: "legacy-unscoped") != profile)
                    return@withLock null
                AutPlayRuntime.database(applicationContext).momentDao().playlist(profile, id)?.takeUnless { it.deleted }
                    ?: return@withLock null
            } else null
            var retainedShuffle: ShuffleOrder? = null
            var suppressRepeat = false
            if (queue.snapshot.queueType in ORDINARY_QUEUE_TYPES && queue.entries.any { it.automatic }) {
                val snapshot = queue.snapshot
                val current = snapshot.currentEntryId ?: return@withLock null
                val entry = queue.entries.firstOrNull { it.queueEntryId == current } ?: return@withLock null
                suppressRepeat = entry.automatic && snapshot.repeatMode != "OFF" &&
                    artistExclusions.blockedTracks(snapshot.serverProfileId, listOf(entry.localUserTrackRefId)).isNotEmpty()
                val entries = queue.entries.map { it.queueEntryId }
                val seed = snapshot.seed ?: snapshot.queueSnapshotId.hashCode().toLong()
                val order = if (snapshot.shuffleMode == "OFF") null else ShuffleOrder.DefaultShuffleOrder(entries.size, seed)
                val playback = if (order == null) entries else ArtistQueueOrder.shuffled(entries, order.firstIndex, order::getNextIndex)
                val future = ArtistQueueOrder.upcoming(playback, current, snapshot.repeatMode == "ALL")
                val removed = artistExclusions.pruneUpcoming(snapshot.serverProfileId, snapshot.queueSnapshotId, current, future)
                if (removed.isNotEmpty()) {
                    queue = persistence.restoreActive(liveListeningEventId = logicalSession?.listeningEventId)
                        ?.takeIf { it.snapshot.queueSnapshotId == snapshot.queueSnapshotId &&
                            it.snapshot.currentEntryId == current } ?: return@withLock null
                    if (order != null) {
                        val indices = ArtistQueueOrder.afterRemoval(entries, playback, queue.entries.map { it.queueEntryId })
                            ?: return@withLock null
                        retainedShuffle = ShuffleOrder.DefaultShuffleOrder(indices, seed)
                    }
                }
            }
            val placeholders = withContext(Dispatchers.Default) {
                queue.entries.map { entry -> placeholder(entry.queueEntryId) }
            }
            if (request != queueRestoreRequest) return@withLock null
            val replacingQueue = restored?.snapshot?.queueSnapshotId?.let { it != queue.snapshot.queueSnapshotId } == true
            if (replacingQueue && logicalSession != null) finalizeCurrentLocked(capturePlayerMetrics())
            restored = queue
            moments.bind(queue, momentList)
            if (replacingQueue || !SleepTimerPolicy.allows(queue.snapshot.queueType)) {
                cancelSleepTimerLocked()
            }
            logicalSession = if (replacingQueue) persistence.recoverSession() else logicalSession ?: persistence.recoverSession()
            val generation = beginQueueGeneration()
            val index = queue.media.currentIndex.coerceIn(placeholders.indices)
            sourceTimelines.clear()
            updatePlayerQueue(placeholders.size) {
                player.setMediaItems(placeholders, index, queue.media.currentPositionMs)
            }
            player.seekTo(index, queue.media.currentPositionMs)
            player.playWhenReady = false
            repeatOnceEntry = queue.snapshot.currentEntryId?.takeIf {
                !suppressRepeat && queue.snapshot.repeatMode == "ONCE" && it == queue.entries[index].queueEntryId
            }
            player.repeatMode = if (suppressRepeat || queue.snapshot.repeatMode == "ONCE" && repeatOnceEntry == null) Player.REPEAT_MODE_OFF
                else queue.snapshot.repeatMode.toMedia3RepeatMode()
            shuffleSeed = queue.snapshot.seed
            if (queue.snapshot.shuffleMode != "OFF") {
                val seed = shuffleSeed ?: queue.snapshot.queueSnapshotId.hashCode().toLong().also { shuffleSeed = it }
                player.setShuffleOrder(retainedShuffle ?: ShuffleOrder.DefaultShuffleOrder(placeholders.size, seed))
            }
            player.shuffleModeEnabled = queue.snapshot.shuffleMode != "OFF"
            publishRuntimeState(unavailableReason = currentUnavailableReason())
            QueueResolutionPlan(queue, generation)
        }
        if (plan != null) {
            scheduleQueueResolution(plan.queue, plan.generation)
            scheduleQueueCleanup(plan.queue.snapshot.queueSnapshotId)
        }
        // The first resolution runs off the main looper. Build the session here on
        // main before playback, even when the requested queue has disappeared.
        if (scope.isActive && !platformSession.isInitialized()) platformSession.value
        if (autoplayOrder != null) queueAutoplay.afterRestore(autoplayOrder,
            accountSignedOut == false && request == queueRestoreRequest && plan != null &&
                plan.generation == queueGeneration, onlinePlayback)
    }

    /** Keep large cascading deletes off the selection transaction and yield the writer between queues. */
    private fun scheduleQueueCleanup(restoredId: String) {
        queueCleanupJob?.cancel()
        queueCleanupJob = scope.launch(Dispatchers.IO) {
            delay(3_000)
            try {
                val queues = AutPlayRuntime.database(applicationContext).queueDao()
                while (isActive && queues.deleteObsoleteQueue(restoredId) > 0) delay(500)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Retry on the next restore. Maintenance must never interrupt playback.
            }
        }
    }

    /** Use the actual Media3 successor order. ONE must not hide the rest of the queue. */
    private suspend fun reconcileArtistRules(profile: String?) {
        val changed = stateMutex.withLock {
            val queue = restored ?: return@withLock null
            val snapshot = queue.snapshot
            if (snapshot.serverProfileId != profile || snapshot.queueType !in ORDINARY_QUEUE_TYPES ||
                queue.entries.none { it.automatic }) return@withLock null
            val current = player.currentMediaItem?.mediaId ?: return@withLock null
            val entry = queue.entries.firstOrNull { it.queueEntryId == current } ?: return@withLock null
            val timeline = player.currentTimeline
            if (timeline.windowCount != reflectedEntries.size) return@withLock null
            val order = if (!player.shuffleModeEnabled) reflectedEntries else
                ArtistQueueOrder.shuffled(reflectedEntries, timeline.getFirstWindowIndex(true)) {
                    timeline.getNextWindowIndex(it, Player.REPEAT_MODE_OFF, true)
                }
            val upcoming = ArtistQueueOrder.upcoming(order, current, player.repeatMode == Player.REPEAT_MODE_ALL)
            val denied = entry.automatic &&
                artistExclusions.blockedTracks(profile, listOf(entry.localUserTrackRefId)).isNotEmpty()
            if (current != player.currentMediaItem?.mediaId) return@withLock null
            if (denied && player.repeatMode != Player.REPEAT_MODE_OFF) {
                repeatOnceEntry = null
                player.repeatMode = Player.REPEAT_MODE_OFF
            }
            val removed = artistExclusions.pruneUpcoming(profile, snapshot.queueSnapshotId, current, upcoming)
            if (removed.isEmpty()) return@withLock null
            removed.forEach { resolutionJobs.remove(it)?.cancel() }
            waveExtensionJob?.cancel()
            snapshot.queueSnapshotId
        }
        if (changed != null) refreshQueue(changed)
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
            val refreshedEntries = queue.entries.map { it.queueEntryId }
            val retainedIds = refreshedEntries.toSet()
            val onlyRemoved = reflectedEntries.filter { it in retainedIds } == refreshedEntries
            sourceTimelines.keys.retainAll(retainedIds)
            resolvedQueueEntryIds += retainedResolved.intersect(retainedIds)
            val index = queue.entries.indexOfFirst { it.queueEntryId == currentId }
            if (index < 0) return@withLock null
            // Media3 retains the current period for moves. Replacing the entire playlist
            // would reload its source and synthesize a seek/new listening session.
            updatePlayerQueue(queue.entries.size) {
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
            }
            player.repeatMode = preservedRepeatMode
            // Media3 applies ShuffleOrder.cloneAndRemove for each pure deletion. Re-seeding
            // here can move previously played, excluded entries into the unplayed tail.
            if (preservedShuffleEnabled && !onlyRemoved) {
                player.setShuffleOrder(
                    ShuffleOrder.DefaultShuffleOrder(queue.entries.size, requireNotNull(preservedShuffleSeed)),
                )
            }
            player.shuffleModeEnabled = preservedShuffleEnabled
            if (!onlyRemoved) artistPlaybackChanges.value++
            if (player.playWhenReady) player.playerError?.let { error ->
                recoveryOwner()?.let { recovery.error(it, SystemClock.elapsedRealtime(), isTransientPlaybackFailure(error)) }
            }
            publishRuntimeState(unavailableReason = currentUnavailableReason())
            QueueResolutionPlan(queue, generation)
        }
        plan ?: return
        scheduleQueueResolution(plan.queue, plan.generation)
    }

    private fun prepareManualSeek(positionMs: Long) {
        moments.cancel()
        seekBuffer.clear()
        val item = player.currentMediaItem ?: return
        if (player.playbackState != Player.STATE_READY || player.isPlayingAd ||
            !player.isCurrentMediaItemSeekable || player.isCurrentMediaItemLive ||
            restored?.snapshot?.queueType !in ORDINARY_QUEUE_TYPES) return
        if (positionMs < player.currentPosition || positionMs > player.bufferedPosition) {
            seekBuffer.arm(item, positionMs)
        }
    }

    private fun seekManualNext(allowLiveEdge: Boolean = false, requestedWhilePlaying: Boolean = player.isPlaying) {
        val target = player.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET }?.let { player.getMediaItemAt(it).mediaId }
        transitions.manualNext(player.currentMediaItem?.mediaId, target, requestedWhilePlaying && player.isPlaying) {
            if (allowLiveEdge) player.seekToNext() else player.seekToNextMediaItem()
        }
    }

    private fun selectQueueEntry(snapshotId: String, entryId: String, selection: Long, expectedCurrent: String?) {
        queueSelectionJob = scope.launch {
            stateMutex.withLock {
                val snapshot = restored?.snapshot ?: return@withLock
                if (snapshot.queueSnapshotId != snapshotId || snapshot.queueType !in ORDINARY_QUEUE_TYPES) return@withLock
                // A rendered row may have been removed or its queue replaced while refresh is pending.
                val dao = AutPlayRuntime.database(applicationContext).queueDao()
                val active = dao.activeSnapshotForEntry(entryId) ?: return@withLock
                if (expectedCurrent != null) {
                    val target = restored?.entries?.firstOrNull { it.queueEntryId == entryId } ?: return@withLock
                    if (active.currentEntryId != expectedCurrent ||
                        artistExclusions.blockedTracks(active.serverProfileId, listOf(target.localUserTrackRefId)).isNotEmpty() ||
                        player.currentMediaItem?.mediaId != expectedCurrent) return@withLock
                }
                if (selection != PlaybackRuntimeState.selection.get() || active.queueSnapshotId != snapshotId ||
                    active.serverProfileId != snapshot.serverProfileId || active.serverProfileId != activePlaybackProfileId ||
                    active.queueType !in ORDINARY_QUEUE_TYPES || accountSignedOut != false
                ) return@withLock
                val index = queueEntryIndices[entryId] ?: return@withLock
                if (index !in 0 until player.mediaItemCount || index == player.currentMediaItemIndex ||
                    player.getMediaItemAt(index).mediaId != entryId
                ) return@withLock
                waveAdvancePastMissingEntry = null
                retryMissingEntry(index)
                player.seekTo(index, 0L)
                settleCurrentSource(allowRetry = true)
                if (currentUnavailableReason() == null) onlinePlayback.start()
            }
        }
    }

    private fun retryMissingEntry(index: Int) {
        val target = player.getMediaItemAt(index)
        if (target.mediaMetadata.extras?.getString("unavailable_reason").isMissingPlaybackAudio()) {
            resolvedQueueEntryIds.remove(target.mediaId)
            player.replaceMediaItem(index, placeholder(target.mediaId))
        }
    }

    /** Wave movement is room-authoritative; only ordinary queues may invoke local navigation. */
    private fun moveWithinOrdinaryQueue(next: Boolean, expectedQueueEntryId: String? = null, resume: Boolean = false,
        request: PendingPlayback? = null) {
        val requestedEntry = player.currentMediaItem?.mediaId
        val requestedWhilePlaying = player.isPlaying
        scope.launch {
            stateMutex.withLock {
                if (request != null && (!request.live() || onlineBinding.value != request.target.owner?.copy(journalEpoch = null) ||
                        accountSignedOut != false)) return@withLock
                // A manual pause can race the voice request while it waits on the checkpoint.
                if (request != null && resume && !player.playWhenReady) return@withLock
                if (restored?.snapshot?.queueType !in ORDINARY_QUEUE_TYPES) return@withLock
                // An automatic transition can win while an earlier checkpoint holds the lock.
                if (requestedEntry != null && requestedEntry != player.currentMediaItem?.mediaId) return@withLock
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
                    retryMissingEntry(index)
                }
                when {
                    !next -> player.seekToPreviousMediaItem()
                    resume -> player.seekToNextMediaItem() // NextIfCurrent follows a dislike.
                    else -> seekManualNext(requestedWhilePlaying = requestedWhilePlaying)
                }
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
        pausedOpusResume.cancel()
        recovery.cancel()
        updatePreloadConfiguration()
        cancelWaveSynchronization()
        scheduledPlayJob?.cancel()
        scheduledPlayJob = null
        queueGeneration += 1
        quality.reset()
        suppressWarmup.value = false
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
                // Only an already started occurrence may finish after a veto and process restart.
                val resuming = index == player.currentMediaItemIndex && entry.queueEntryId == queue.snapshot.currentEntryId &&
                    queue.media.currentPositionMs > 0
                val prepared = resolveForPlayback(queue, index, generation, resuming)
                if (app.autplay.BuildConfig.DEBUG) android.util.Log.d("AutPlayPlayback",
                    "source_resolved elapsedMs=${SystemClock.elapsedRealtime() - startedAt} source=${prepared.source}")
                stateMutex.withLock {
                    if (generation != queueGeneration ||
                        restored?.snapshot?.queueSnapshotId != queue.snapshot.queueSnapshotId ||
                        index >= player.mediaItemCount ||
                        player.getMediaItemAt(index).mediaId != entry.queueEntryId
                    ) {
                        return@withLock
                    }
                    // A rule can arrive during source lookup. Never publish that audio to Media3.
                    val resolution = if (entry.automatic && queue.snapshot.queueType in ORDINARY_QUEUE_TYPES &&
                        prepared.unavailableReason == null && !(resuming && index == player.currentMediaItemIndex) &&
                        artistExclusions.blockedTracks(queue.snapshot.serverProfileId, listOf(entry.localUserTrackRefId)).isNotEmpty()
                    ) {
                        artistPlaybackChanges.value++
                        QueueItemResolution(excludedWaveItem(queue, index), null, WAVE_EXCLUDED, null)
                    } else prepared
                    // A failed speculative lookup must be tried again when its track becomes current.
                    if (index != player.currentMediaItemIndex &&
                        resolution.unavailableReason == PlaybackUnavailableReason.VAULT_NETWORK_UNAVAILABLE.name) return@withLock
                    val currentPositionMs = if (index == player.currentMediaItemIndex) {
                        sourcePositionMs()
                    } else null
                    player.replaceMediaItem(index, resolution.item.withEconomyStream(quality.economy(null)))
                    // Preserve explicit seek/restore; every new successor starts at its original head.
                    currentPositionMs?.let { player.seekTo(index, it) }
                    resolvedQueueEntryIds += entry.queueEntryId
                    if (index == player.currentMediaItemIndex) {
                        metadataTarget.value = entry.queueEntryId to entry.localUserTrackRefId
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

    private suspend fun resolveForPlayback(
        queue: RestoredPlaybackQueue, index: Int, generation: Long, resuming: Boolean,
    ): QueueItemResolution {
        val profile = activePlaybackProfileId
        val first = resolveQueueItem(queue, index, resuming)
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
        return if (stillWanted() && manager.activeNetwork != null) resolveQueueItem(queue, index, resuming) else first
    }

    private fun settleCurrentSource(allowRetry: Boolean = false) {
        val unavailable = currentUnavailableReason()
        if (unavailable != null) transitions.interrupted(player.currentMediaItem?.mediaId, ListeningEnd.ERROR)
        if (unavailable.isMissingPlaybackAudio() && player.playWhenReady && advancePastMissingWaveSource()) return
        if (unavailable != null) {
            moments.cancelRest()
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

    private fun RestoredPlaybackQueue.requiresWaveCheck(index: Int): Boolean =
        snapshot.queueType in ORDINARY_QUEUE_TYPES &&
            (entries[index].automatic || entries[index].sourceOrigin == "WAVE" || entries[index].sourceOrigin == "RECOMMENDED")

    private fun excludedWaveItem(queue: RestoredPlaybackQueue, index: Int): MediaItem {
        val entry = queue.entries[index]
        return unavailableItem(queue.snapshot.queueSnapshotId, entry.queueEntryId, entry.localUserTrackRefId,
            WAVE_EXCLUDED, null, null)
    }

    private suspend fun resolveQueueItem(queue: RestoredPlaybackQueue, index: Int, resuming: Boolean): QueueItemResolution =
        withContext(Dispatchers.IO) {
            val entry = queue.entries[index]
            val metadataDatabase = AutPlayRuntime.database(applicationContext)
            val library = metadataDatabase.libraryDao()
            if (queue.requiresWaveCheck(index)) {
                val settings = applicationNonSecretSettingsStore(applicationContext).settings.first()
                val owner = queue.snapshot.serverProfileId
                if (settings.accountSignedOut || settings.activeServerProfileId?.value != owner ||
                      !library.wavePlaybackAllowed(owner ?: "legacy-unscoped", entry.localUserTrackRefId) ||
                      entry.automatic && !resuming &&
                      artistExclusions.blockedTracks(owner, listOf(entry.localUserTrackRefId)).isNotEmpty()) {
                    return@withContext QueueItemResolution(excludedWaveItem(queue, index), null, WAVE_EXCLUDED, null)
                }
            }
            val originalTrack = library.trackRef(entry.localUserTrackRefId)
            val description = originalTrack?.let { metadataDatabase.trackMetadataDao().get(it.serverProfileId, it.localUserTrackRefId)?.decoded() }
            val names = description.names(originalTrack?.rawTitle, originalTrack?.rawArtist)
            val track = originalTrack?.copy(rawTitle = names.title, rawArtist = names.artist,
                rawAlbum = mediaText(description, "album", originalTrack.rawAlbum))
            val (artworkBytes, resolved) = preparePlaybackSource(
                overlap = overlapPlaybackStartup && description?.artworkSha256 != null,
                artwork = {
                    val artwork = if (track != null && description?.artworkSha256 != null) {
                        metadataDatabase.trackMetadataDao().artwork(track.serverProfileId, description.artworkSha256)
                    } else null
                    sessionArtwork.thumbnail(artwork?.filePath)
                },
                resolve = { sourceResolver.resolve(LocalId(entry.localUserTrackRefId), System.currentTimeMillis()) },
            )
            when (resolved) {
                is AndroidSourceResolution.Unavailable -> {
                    val reason = if (queue.snapshot.listeningContext == "MOMENT" &&
                        resolved.reason != PlaybackUnavailableReason.VAULT_NETWORK_UNAVAILABLE) "MOMENT_UNAVAILABLE"
                        else resolved.reason.name
                    QueueItemResolution(
                        item = unavailableItem(queue.snapshot.queueSnapshotId, entry.queueEntryId, entry.localUserTrackRefId,
                            reason, track?.rawTitle, track?.rawArtist),
                        source = null,
                        unavailableReason = reason,
                        title = track?.rawTitle,
                    )
                }
                is AndroidSourceResolution.Available -> {
                    var measurements = measurementsForSource(resolved.value, originalTrack, description)
                    if (queue.snapshot.listeningContext == "MOMENT" || entry.moment != null) {
                        val profile = queue.snapshot.serverProfileId ?: "legacy-unscoped"
                        val clip = MomentClip.decode(entry.moment)
                        val window = if (originalTrack?.serverProfileId == profile && originalTrack.deletedAtMs == null)
                            clip?.window(resolved.value.momentVersion(applicationContext, profile),
                                resolved.value.originalDuration(applicationContext, originalTrack.rawDurationMs), measurements?.window)
                        else null
                        if (window == null) {
                            val reason = "MOMENT_UNAVAILABLE"
                            return@withContext QueueItemResolution(unavailableItem(queue.snapshot.queueSnapshotId,
                                entry.queueEntryId, entry.localUserTrackRefId, reason, track?.rawTitle, track?.rawArtist),
                                null, reason, track?.rawTitle)
                        }
                        measurements = PlaybackMeasurements(measurements?.gain, window)
                    }
                    QueueItemResolution(
                    item = MediaItem.Builder()
                        .setMediaId(entry.queueEntryId)
                        .setUri(resolved.value.runtimeUri)
                        .setTag(measurements)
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
        }

    private suspend fun measurementsForSource(source: ResolvedPlaybackSource, track: UserTrackRefEntity?,
        description: TrackMetadata?): PlaybackMeasurements? {
        playbackMeasurements(description?.payload, source, track?.serverProfileId)?.let { return it }
        val reference = track?.serverUserTrackRefId ?: return null
        // A catalogue track may start streaming before its first metadata sync.
        if (source.source != SelectedAudioSource.VAULT_STREAM || (description?.revision ?: 0) > 0) return null
        val active = applicationNonSecretSettingsStore(applicationContext).settings.first()
        val profile = active.activeServerProfileId ?: return null
        if (active.accountSignedOut || profile.value != source.runtimeUri.authority || profile.value != track.serverProfileId) return null
        val binding = ClientEventBinding(active.activeUserId ?: return null, active.deviceId ?: return null, profile)
        return try {
            withDatabaseTimeoutOrNull(1_200) {
                val payload = AutPlayRuntime.serverFeatures(applicationContext, binding).playbackGainMetadata(reference)
                TrackMetadataRepository(applicationContext).project(profile.value, track.localUserTrackRefId, payload)
                playbackMeasurements(payload, source, profile.value)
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
        val end: ListeningEnd? = null,
        val departedAtMs: Long? = null,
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

    private fun variantLookupFailed(): Boolean =
        currentUnavailableReason() == PlaybackUnavailableReason.VAULT_NETWORK_UNAVAILABLE.name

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
        playedUntilMs: Long = positionMs,
    ): LogicalListeningCheckpoint {
        val delta = collectObservedDelta(current, playedUntilMs, continueIfPlaying = true)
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

    private suspend fun finalizeCurrentLocked(
        metrics: PlayerMetricsSnapshot? = null,
        fallback: ListeningEnd = ListeningEnd.EXIT,
    ) {
        val current = logicalSession ?: return
        val stableMetrics = metrics?.takeIf { it.queueEntryId == current.queueEntryId.value }
            ?: metricsFor(current)
        val end = stableMetrics?.end ?: transitions.finish(current.queueEntryId.value, fallback)
        val delta = collectObservedDelta(current, stableMetrics?.positionMs, continueIfPlaying = false,
            now = stableMetrics?.departedAtMs ?: SystemClock.elapsedRealtime())
        val duration = stableMetrics?.durationMs ?: withContext(Dispatchers.IO) {
            AutPlayRuntime.database(applicationContext).libraryDao()
                .trackRef(current.trackRefId.value)
                ?.rawDurationMs
                ?.takeIf { it > 0 }
        }
        persistence.finalizeSession(
            current = current,
            transitionReason = end.name,
            endPositionMs = stableMetrics?.positionMs ?: current.lastObservedPositionMs,
            durationMs = duration,
            observedPlaybackDeltaMs = delta,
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

    private fun collectObservedDelta(
        current: LogicalListeningCheckpoint,
        playedUntilMs: Long?,
        continueIfPlaying: Boolean,
        now: Long = SystemClock.elapsedRealtime(),
    ): Long {
        uncommittedPlaybackDeltaMs = (uncommittedPlaybackDeltaMs + consumeObservedDelta(continueIfPlaying, now))
            .coerceAtMost(MAX_CHECKPOINT_DELTA_MS)
        val queue = restored
        if (playedUntilMs != null && queue?.snapshot?.listeningContext == "MOMENT") {
            val id = current.queueEntryId.value
            val entry = queueEntryIndices[id]?.let { queue.entries.getOrNull(it) }?.takeIf { it.queueEntryId == id }
            val clip = MomentClip.decode(entry?.moment)
            if (clip != null) {
                return clip.observedInterval(uncommittedPlaybackDeltaMs, current.lastObservedPositionMs,
                    playedUntilMs, player.playbackParameters.speed)
            }
        }
        return uncommittedPlaybackDeltaMs
    }

    private fun consumeObservedDelta(continueIfPlaying: Boolean, now: Long): Long {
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

    private fun streamOwner(): PlaybackRecoveryOwner? {
        val item = player.currentMediaItem ?: return null
        if (accountSignedOut == true || !item.isNetworkTrack()) return null
        val profile = item.localConfiguration?.uri?.authority ?: return null
        if (profile != activePlaybackProfileId) return null
        return PlaybackRecoveryOwner(queueGeneration, item.mediaId, profile)
    }

    private fun resumePausedOpus(origin: ResumeOrigin, request: PendingPlayback? = null): Boolean {
        val snapshot = restored?.snapshot ?: return false
        val item = player.currentMediaItem ?: return false
        if (player.playWhenReady || player.playbackState == Player.STATE_ENDED ||
            snapshot.queueType !in ORDINARY_QUEUE_TYPES || snapshot.listeningContext == "MOMENT" ||
            snapshot.serverProfileId == null || !item.isEconomyStream() || currentUnavailableReason() != null) return false
        val track = item.mediaMetadata.extras?.getString("local_user_track_ref_id") ?: return false
        val uri = item.withEconomyStream(false).localConfiguration?.uri ?: return false
        pausedOpusResume.start(
            origin, onlinePlayback, target = { pausedOpusTarget(request) },
            hasOriginal = { sourceResolver.hasDownloadedOriginal(track, uri) },
            downloaded = { player.currentMediaItem?.mediaMetadata?.extras?.getString("selected_source") ==
                SelectedAudioSource.MEDIA3_DOWNLOAD.name },
            replace = { useDownloadedOriginal(requireNotNull(player.currentMediaItem)) },
            settle = { settleCurrentSource(allowRetry = true) },
            play = { if (request == null || request.live()) resumeSelectedTrack() },
            idle = { player.playbackState == Player.STATE_IDLE },
        )
        return true
    }

    private fun pausedOpusTarget(request: PendingPlayback?): PausedOpusTarget? {
        if (accountSignedOut != false || player.playWhenReady || player.playbackState == Player.STATE_ENDED ||
            currentUnavailableReason() != null || (request != null && !request.live())) return null
        val snapshot = restored?.snapshot ?: return null
        val profile = snapshot.serverProfileId ?: return null
        val item = player.currentMediaItem ?: return null
        val extras = item.mediaMetadata.extras ?: return null
        if (snapshot.queueType !in ORDINARY_QUEUE_TYPES || snapshot.listeningContext == "MOMENT" ||
            extras.getString("queue_snapshot_id") != snapshot.queueSnapshotId) return null
        val uri = item.withEconomyStream(false).localConfiguration?.uri ?: return null
        if (profile != activePlaybackProfileId || profile != uri.authority ||
            uri.scheme != AndroidPlaybackSourceResolver.VAULT_SCHEME ||
            (!item.isNetworkTrack() && extras.getString("selected_source") != SelectedAudioSource.MEDIA3_DOWNLOAD.name)) return null
        return PausedOpusTarget(
            PlaybackRecoveryOwner(queueGeneration, item.mediaId, profile), onlineBinding.value,
            snapshot.queueSnapshotId, extras.getString("local_user_track_ref_id") ?: return null,
            uri.toString(), PlaybackRuntimeState.selection.get(), queueRestoreRequest, queueAutoplay.lastPause,
        )
    }

    private fun useDownloadedOriginal(item: MediaItem) {
        replaceStreamSource(item.asDownloadedOriginal())
        publishRuntimeState(source = SelectedAudioSource.MEDIA3_DOWNLOAD.name)
    }

    private suspend fun watchDownloadedAudio(entry: String, track: String) {
        val snapshot = restored?.snapshot ?: return
        val profile = snapshot.serverProfileId ?: return
        val generation = queueGeneration
        val item = player.currentMediaItem?.takeIf { it.mediaId == entry } ?: return
        val unavailable = currentUnavailableReason()
        if (!refreshDownloadedAudio(unavailable, item.mediaMetadata.extras?.getString("selected_source"),
                paused = !player.playWhenReady, ordinary = snapshot.queueType in ORDINARY_QUEUE_TYPES &&
                    snapshot.listeningContext != "MOMENT")) return
        val missing = unavailable.isMissingPlaybackAudio()
        val uri = item.withEconomyStream(false).localConfiguration?.uri
        if (!missing && (!item.isNetworkTrack() || uri?.authority != profile)) return
        val dao = AutPlayRuntime.database(applicationContext).localAudioDao()
        dao.observeDownloadedTrack(track, profile).first { completed ->
            completed && (missing || sourceResolver.hasDownloadedOriginal(track, requireNotNull(uri)))
        }
        if (app.autplay.BuildConfig.DEBUG && !missing) qaBeforeDownloadedAudio?.invoke(entry)
        stateMutex.withLock {
            val queue = restored ?: return@withLock
            val current = player.currentMediaItem ?: return@withLock
            if (generation != queueGeneration || queue.snapshot.serverProfileId != profile ||
                current.mediaId != entry || current.mediaMetadata.extras?.getString("local_user_track_ref_id") != track ||
                currentUnavailableReason() != unavailable) return@withLock
            if (missing) {
                resolvedQueueEntryIds.remove(entry)
                player.replaceMediaItem(player.currentMediaItemIndex, placeholder(entry))
                scheduleQueueResolution(queue, queueGeneration)
            } else if (!player.playWhenReady && streamOwner()?.profileId == profile &&
                current.withEconomyStream(false).localConfiguration?.uri == uri) {
                useDownloadedOriginal(current)
            }
        }
    }

    private fun applyStreamQuality(): Boolean {
        val owner = streamOwner() ?: return false
        val item = player.currentMediaItem ?: return false
        val updated = item.withEconomyStream(quality.economy(owner))
        if (updated === item) return false
        replaceStreamSource(updated)
        return true
    }

    private fun replaceStreamSource(updated: MediaItem) {
        val index = player.currentMediaItemIndex
        val position = sourcePositionMs()
        val resume = player.playWhenReady
        recovery.cancel()
        seekBuffer.clear()
        PlaybackRangeSeek.clear()
        suppressWarmup.value = updated.isEconomyStream()
        player.replaceMediaItem(index, updated)
        player.seekTo(index, position)
        if (resume && player.playbackState == Player.STATE_IDLE) player.prepare()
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
                reflectedEntries = reflectedEntries,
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
            val leadMs = anchor.startElapsedRealtimeMs - SystemClock.elapsedRealtime()
            val seekTarget = WaveSeekTarget(scheduledInAdvance = leadMs > 0)
            delay(leadMs.coerceAtLeast(0))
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
                    val nowMs = SystemClock.elapsedRealtime()
                    val positionMs = sourcePositionMs()
                    val decision = monitor.sample(
                        nowMs, current.startElapsedRealtimeMs, current.validUntilElapsedRealtimeMs,
                        positionMs, player.isPlaying, player.playbackState == Player.STATE_BUFFERING,
                    )
                    val driftMs = positionMs - (nowMs - current.startElapsedRealtimeMs)
                    val targetMs = seekTarget.observe(decision, driftMs, player.duration)
                    when (decision) {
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
                                player.seekTo(checkNotNull(targetMs))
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
                moments.updatePause()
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
                        if (player.playWhenReady) transitions.interrupted(player.currentMediaItem?.mediaId, ListeningEnd.SLEEP_TIMER)
                        moments.cancel()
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
        moments.updatePause()
        if (changed) publishRuntimeState()
    }

    private fun missingWaveAudio(): Boolean =
        currentUnavailableReason().isMissingPlaybackAudio() &&
            PersonalWaveSession.isPersonalQueue(restored?.snapshot?.sourceContextId)

    private fun ownsMomentQueue(): Boolean {
        val snapshot = restored?.snapshot ?: return true
        return snapshot.listeningContext != "MOMENT" ||
            (accountSignedOut == false && snapshot.serverProfileId == activePlaybackProfileId)
    }

    private fun resumeSelectedTrack() {
        if (!ownsMomentQueue()) return
        // A lookup can fail while the play grant is pending. Media3 cannot reload
        // the unavailable marker itself, even on a new play from the system session.
        if (variantLookupFailed()) {
            val queue = restored ?: return
            if (queue.snapshot.queueType !in ORDINARY_QUEUE_TYPES) return
            val profile = queue.snapshot.serverProfileId
            if (profile != null && profile != activePlaybackProfileId) return
            val index = player.currentMediaItemIndex
            val entry = player.currentMediaItem?.mediaId ?: return
            val position = sourcePositionMs()
            resolvedQueueEntryIds.remove(entry)
            player.replaceMediaItem(index, placeholder(entry))
            player.seekTo(index, position)
            scheduleResolveIndex(queue, index, queueGeneration)
        }
        if (missingWaveAudio()) {
            if (advancePastMissingWaveSource()) player.playWhenReady = true
            return
        }
        if (!resumeEndedWave()) player.play()
    }

    private fun onlinePersonalQueueId(): String? {
        val owner = onlineBinding.value ?: return null
        return restored?.snapshot?.takeIf {
            it.queueType in ORDINARY_QUEUE_TYPES && it.serverProfileId == owner.serverProfileId.value
        }?.queueSnapshotId
    }

    private suspend fun onlineCheckpoint(): OnlinePlaybackCheckpoint? {
        if (restored?.snapshot?.listeningContext == "MOMENT") return null
        val queueId = onlinePersonalQueueId() ?: return null
        val owner = onlineBinding.value ?: return null
        val queue = restored?.takeIf { it.snapshot.queueSnapshotId == queueId } ?: return null
        val current = player.currentMediaItem?.mediaId ?: return null
        val position = sourcePositionMs()
        val mode = player.repeatMode.fromMedia3RepeatMode()
        val timeline = player.currentTimeline
        val playbackOrder = if (player.shuffleModeEnabled && timeline.windowCount == queue.entries.size) {
            generateSequence(timeline.getFirstWindowIndex(true)) { index ->
                timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true).takeIf { it != C.INDEX_UNSET }
            }.take(queue.entries.size).mapNotNull(queue.entries::getOrNull).toList()
        } else queue.entries
        val order = onlineCheckpointEntries(playbackOrder, current) ?: return null
        val library = AutPlayRuntime.database(applicationContext).libraryDao()
        val refs = order.map { it.localUserTrackRefId }.distinct().chunked(200)
            .flatMap { ids -> library.trackRefs(ids, ids.size) }.associateBy { it.localUserTrackRefId }
        val ctx = app.autplay.application.recommendation.WavePath.contextFor(
            queue.snapshot.sourceContextId, queue.entries.getOrNull(player.currentMediaItemIndex)?.takeIf {
                it.queueEntryId == current
            }?.wavePath,
        )
        val unfamiliar = PersonalWaveSession.isUnfamiliar(ctx)
        val waveMode = when {
            unfamiliar || !PersonalWaveSession.isPersonalQueue(ctx) -> null
            else -> PersonalWaveSession.restore(ctx, owner)?.mode ?: queue.snapshot.listeningContext
        }
        val album = PersonalWaveSession.albumOf(ctx)
        if (onlinePersonalQueueId() != queueId) return null
        return OnlinePlaybackCheckpoint(
            order.map { entry ->
                val ref = refs[entry.localUserTrackRefId]
                PortablePlaybackEntry(
                    entry.queueEntryId, ref?.serverUserTrackRefId, ref?.serverRecordingId,
                    ref?.rawTitle, ref?.rawArtist, album != null && entry.sourceOrigin == "LIBRARY",
                )
            },
            current, position, mode, waveMode,
            PersonalWaveSession.genreOf(ctx), album?.title, album?.artist,
            unfamiliarOnly = unfamiliar,
        )
    }

    private suspend fun applyOnlineCheckpoint(state: OnlinePlaybackCheckpoint, owner: ClientEventBinding): Boolean {
        val request = queueRestoreRequest
        val snapshot = persistence.activateOnlineCheckpoint(state, owner) { track ->
            sourceResolver.resolve(track, System.currentTimeMillis()) is AndroidSourceResolution.Available &&
                request == queueRestoreRequest && onlineBinding.value == owner
        } ?: return false
        restoreQueue(requiredSnapshotId = snapshot.value)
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
            val result = if (binding != null && app.autplay.waveVaultAvailable(applicationContext)) {
                persistence.prepareWaveContinuation(queue, binding)?.let { request ->
                    PersonalWaveFetch.load(continuation = true, unfamiliarOnly = request.session.unfamiliarOnly) {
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

                val appendCheck = app.autplay.data.local.ProfileUpgradeCheck.beginExtension()
                val additions = persistence.extendWave(
                    queue.snapshot.queueSnapshotId, queue.entries.last().queueEntryId, queue.entries.size, binding,
                    result?.useVault(app.autplay.waveVaultAvailable(applicationContext)) == true, result?.response, appendCheck,
                    playingEntryId = player.currentMediaItem?.mediaId,
                    allowRecycling = !player.shuffleModeEnabled && player.currentMediaItem.isResolvedPlaybackSource(),
                )
                val advanceFromMissing = waveAdvancePastMissingEntry != null &&
                    waveAdvancePastMissingEntry == player.currentMediaItem?.mediaId &&
                    currentUnavailableReason().isMissingPlaybackAudio() && !hasDifferentSuccessor()
                waveAdvancePastMissingEntry = null
                if (additions.isEmpty()) return@withLock
                if (appendCheck != null) {
                    app.autplay.data.local.ProfileUpgradeCheck.extended(AutPlayRuntime.database(applicationContext), latest, appendCheck)
                }
                val updated = active.copy(entries = active.entries + additions)
                restored = updated
                queueEntryIndices = updated.entries.mapIndexed { i, entry -> entry.queueEntryId to i }.toMap()
                val resume = player.playbackState == Player.STATE_ENDED && player.playWhenReady && stopAfterQueueEntryId == null
                updatePlayerQueue(updated.entries.size) {
                    player.addMediaItems(additions.map { placeholder(it.queueEntryId) })
                }
                if (resume || advanceFromMissing) player.seekTo(queue.entries.size, 0L)
                scheduleQueueResolution(updated, generation)
                if (advanceFromMissing) onlinePlayback.start()
                publishRuntimeState()
            }
        }
    }

    private fun hasDifferentSuccessor(activePlayer: Player = player) =
        activePlayer.hasNextMediaItem() && activePlayer.nextMediaItemIndex != activePlayer.currentMediaItemIndex

    private fun updateNetworkPriority() {
        // Variant resolution precedes the Vault URI. Do not release queued covers in that gap.
        val scheme = player.currentMediaItem?.localConfiguration?.uri?.scheme
        val resolving = scheme == "autplay-unresolved"
        // Media3 stays paused until Sona grants playback on this device.
        val wantsStream = (player.playWhenReady || onlinePlayback.awaitingAuthorization) &&
            (player.playerError == null || recovery.awaitingRetry(recoveryOwner())) &&
            player.playbackState != Player.STATE_ENDED &&
            (resolving || scheme == AndroidPlaybackSourceResolver.VAULT_SCHEME)
        val position = player.currentPosition
        PlaybackNetworkPriority.current.update(
            wantsStream, !resolving && player.playbackState == Player.STATE_READY,
            (player.bufferedPosition - position).coerceAtLeast(0),
            player.duration.takeIf { it > 0 }?.let { it - position },
        )
    }

    private inner class PlayerListener : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            updateNetworkPriority()
            queueHasSuccessor.value = hasDifferentSuccessor(player)
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val generation = queueGeneration
            val playingEntryId = player.currentMediaItem?.mediaId
            if (isPlaying) transitions.resumed(playingEntryId)
            scope.launch {
                stateMutex.withLock {
                    if (isPlaying) {
                        if (!player.isPlaying || generation != queueGeneration ||
                            playingEntryId != player.currentMediaItem?.mediaId) return@withLock
                        if (ensureSession() != null && observedPlaybackStartedAtMs == null) {
                            observedPlaybackStartedAtMs = SystemClock.elapsedRealtime()
                        }
                    } else if (generation == queueGeneration && playingEntryId == player.currentMediaItem?.mediaId) {
                        logicalSession?.takeIf { it.queueEntryId.value == playingEntryId }
                            ?.let { checkpointCurrent(it, sourcePositionMs()) }
                    }
                    publishRuntimeState()
                }
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (MomentStatus.waiting.value?.let { it.entry != mediaItem?.mediaId } == true) moments.cancelRest()
            seekBuffer.clear()
            PlaybackRangeSeek.clear()
            val armed = repeatOnceEntry
            if (armed != null && (mediaItem?.mediaId != armed || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)) {
                repeatOnceEntry = null
                player.repeatMode = Player.REPEAT_MODE_OFF
            }
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) recovery.cancel()
            metadataTarget.value = mediaItem?.mediaId to mediaItem?.mediaMetadata?.extras?.getString("local_user_track_ref_id")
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
                    if (current != null && !isSameRestore && (departingMetrics == null || transitionMetrics != null)) {
                        val natural = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                            reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                        finalizeCurrentLocked(transitionMetrics, if (natural) ListeningEnd.AUTO else ListeningEnd.EXIT)
                    }
                    val queue = restored ?: return@withLock
                    if (mediaItem?.mediaId == player.currentMediaItem?.mediaId) {
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) quality.reset()
                        quality.select(streamOwner())
                        suppressWarmup.value = quality.economy(streamOwner())
                        applyStreamQuality()
                    }
                    scheduleWaveExtension(queue)
                    scheduleQueueResolution(queue, queueGeneration)
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && player.currentMediaItem?.mediaId == mediaItem?.mediaId) {
                        // An explicit skip may leave a failed remote source for an already resolved local one.
                        settleCurrentSource(allowRetry = true)
                    }
                    // Multiple commands may have overtaken persistence. Start only the
                    // occurrence named by this callback, never a later track on its behalf.
                    if (player.isPlaying && mediaItem?.mediaId == player.currentMediaItem?.mediaId) {
                        if (ensureSession() != null && observedPlaybackStartedAtMs == null) {
                            observedPlaybackStartedAtMs = SystemClock.elapsedRealtime()
                        }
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
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) artistPlaybackChanges.value++
                    publishRuntimeState()
                }
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                recovery.cancel()
                val old = oldPosition.mediaItem
                val next = newPosition.mediaItem
                PlaybackRangeSeek.mark(next?.localConfiguration?.uri?.takeIf {
                    oldPosition.mediaItemIndex == newPosition.mediaItemIndex &&
                        old?.mediaId == next.mediaId && old.localConfiguration?.uri == it
                })
            }
            if (oldPosition.mediaItem?.mediaId != newPosition.mediaItem?.mediaId ||
                reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                val oldQueueEntryId = oldPosition.mediaItem?.mediaId
                if (oldQueueEntryId != null) {
                    pendingTransitionMetrics = PlayerMetricsSnapshot(
                        queueEntryId = oldQueueEntryId,
                        end = if (moments.finished(oldQueueEntryId, newPosition.mediaItem?.mediaId)) ListeningEnd.AUTO
                            else transitions.departure(oldQueueEntryId, newPosition.mediaItem?.mediaId, reason),
                        departedAtMs = SystemClock.elapsedRealtime(),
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
                    } else if (restored?.snapshot?.listeningContext == "MOMENT") {
                        // Persist the destination but charge listening only up to the seek origin.
                        if (current.queueEntryId.value != oldPosition.mediaItem?.mediaId) return@withLock
                        checkpointCurrent(current, positionMs, playedUntilMs = oldPosition.positionMs)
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
                    artistPlaybackChanges.value++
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
                    artistPlaybackChanges.value++
                    restored?.let { scheduleQueueResolution(it, queueGeneration) }
                    publishRuntimeState()
                }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != Player.STATE_BUFFERING) quality.clearDelay()
            if (playbackState != Player.STATE_BUFFERING) seekBuffer.clear()
            if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) PlaybackRangeSeek.clear()
            capturePlayerMetrics()?.let { lastPlayerMetrics = it }
            val endedEntry = player.currentMediaItem?.mediaId
            val generation = queueGeneration
            if (playbackState == Player.STATE_ENDED) scope.launch {
                stateMutex.withLock {
                    // Only finalize if no queued command has replaced the ended occurrence.
                    if (generation == queueGeneration && player.playbackState == Player.STATE_ENDED &&
                        player.currentMediaItem?.mediaId == endedEntry) {
                        val timerEnded = endedEntry != null && stopAfterQueueEntryId == endedEntry && !player.playWhenReady
                        finalizeCurrentLocked(capturePlayerMetrics(), if (timerEnded) ListeningEnd.SLEEP_TIMER else ListeningEnd.AUTO)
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
            playbackRequested.value = playWhenReady
            if (playWhenReady) moments.cancel()
            if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM &&
                stopAfterQueueEntryId == null) moments.end()
            if (!playWhenReady) quality.clearDelay()
            if (!playWhenReady) recovery.cancel()
            if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) return
            val armed = stopAfterQueueEntryId ?: return
            if (armed == player.currentMediaItem?.mediaId) transitions.interrupted(armed, ListeningEnd.SLEEP_TIMER)
            val timer = sleepTimerGeneration
            scope.launch {
                stateMutex.withLock {
                    if (timer == sleepTimerGeneration && stopAfterQueueEntryId == armed) cancelSleepTimerLocked()
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            moments.cancelRest()
            if (player.playerError !== error) return
            seekBuffer.clear()
            val failedEntry = player.currentMediaItem?.mediaId
            val generation = queueGeneration
            val transient = isTransientPlaybackFailure(error)
            val unsupported = generateSequence<Throwable>(error) { it.cause }.take(16).any { it is EconomyUnavailable }
            scope.launch {
                stateMutex.withLock {
                    if (generation != queueGeneration || failedEntry != player.currentMediaItem?.mediaId ||
                        player.playerError !== error) return@withLock
                    if ((player.playWhenReady || unsupported) &&
                        quality.failure(streamOwner(), transient, unsupported) && applyStreamQuality()) return@withLock
                    transitions.interrupted(failedEntry, ListeningEnd.ERROR)
                    recoveryOwner()?.let { recovery.error(it, SystemClock.elapsedRealtime(), transient) }
                    logicalSession?.takeIf { it.queueEntryId.value == failedEntry }
                        ?.let { checkpointCurrent(it, sourcePositionMs()) }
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
        // Tests need the live decoder position and transition reason, not the periodic Room checkpoint.
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var qaSilentOutput = false
        @androidx.annotation.VisibleForTesting
        internal var qaPlayerObserver: Player.Listener? = null
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var qaBeforeDownloadedAudio: (suspend (String) -> Unit)? = null

        const val ACTION_OBSERVE_ONLINE = "app.autplay.playback.OBSERVE_ONLINE"
        const val ACTION_TRANSFER_ONLINE = "app.autplay.playback.TRANSFER_ONLINE"
        const val ACTION_START_QUEUE = "app.autplay.playback.START_QUEUE"
        const val ACTION_PREPARE_QUEUE = "app.autplay.playback.PREPARE_QUEUE"
        const val ACTION_REFRESH_QUEUE = "app.autplay.playback.REFRESH_QUEUE"
        const val ACTION_SELECT_QUEUE_ENTRY = "app.autplay.playback.SELECT_QUEUE_ENTRY"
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
        internal const val EXTRA_AUTOPLAY_ORDER = "autoplay_order"
        const val EXTRA_POSITION_MS = "position_ms"
        const val EXTRA_SHUFFLE_ENABLED = "shuffle_enabled"
        const val EXTRA_REPEAT_MODE = "repeat_mode"
        const val EXTRA_SCHEDULED_AT_MS = "scheduled_at_ms"
        const val EXTRA_WAVE_SEQUENCE = "wave_sequence"
        const val EXTRA_WAVE_VALID_UNTIL_MS = "wave_valid_until_ms"
        const val EXTRA_WAVE_START_PLAYBACK = "wave_start_playback"
        const val EXTRA_SLEEP_TIMER_DURATION_MS = "sleep_timer_duration_ms"
        const val EXTRA_EXPECTED_QUEUE_ENTRY_ID = "expected_queue_entry_id"
        const val EXTRA_TARGET_QUEUE_ENTRY_ID = "target_queue_entry_id"
        const val EXTRA_SELECTION = "selection"
        const val EXTRA_SPEED = "speed"
        const val EXTRA_EXPECTED_LISTENING_EVENT_ID = "expected_listening_event_id"
        const val EXTRA_TASTE_EXCLUDED = "taste_excluded"
        private val APP_COMMAND_ACTIONS = setOf(
            ACTION_OBSERVE_ONLINE,
            ACTION_TRANSFER_ONLINE,
            ACTION_START_QUEUE,
            ACTION_PREPARE_QUEUE,
            ACTION_REFRESH_QUEUE,
            ACTION_SELECT_QUEUE_ENTRY,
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
    private val onPlayerCommand: (Int) -> Unit = {},
) : MediaSession.Callback {
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo, playerCommand: Int): Int {
        if (!canUseAccount() || !isControllerAllowed(controller.packageName, controller.isTrusted)) return SessionError.ERROR_PERMISSION_DENIED
        onPlayerCommand(playerCommand)
        return SessionResult.RESULT_SUCCESS
    }

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult = if (isControllerAllowed(controller.packageName, controller.isTrusted)) {
        MediaSession.ConnectionResult.accept(
            PlaybackNotification.commands(),
            if (session.isMediaNotificationController(controller)) PlaybackNotification.playerCommands(session.player.mediaItemCount)
            else MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS,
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
