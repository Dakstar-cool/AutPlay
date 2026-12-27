package app.autplay

import app.autplay.application.sync.PlaylistOrderChoice
import app.autplay.application.sync.PlaylistOrderConflict
import app.autplay.ui.profilepairing.AccountRecoveryActions
import app.autplay.ui.profilepairing.AccountDeletionActions

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.autplay.application.download.DownloadIntentRepository
import app.autplay.application.importing.LocalImportReviewRepository
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.library.CoreHomePlaylistSummary
import app.autplay.application.library.CoreLibraryEntrySummary
import app.autplay.application.recommendation.OfflineRecommendationRepository
import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.server.ServerFeatureStateRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncBindingInitializer
import app.autplay.data.local.entity.VaultUploadIntentEntity
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.domain.LocalId
import app.autplay.playback.presentation.PlaybackInteractionRouter
import app.autplay.playback.presentation.PlaybackPresentationAdapter
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.PlaybackSessionOwner
import app.autplay.ui.AppLanguage
import app.autplay.ui.DiscoveryAutomationActions
import app.autplay.ui.PendingDiscoveryOperation
import app.autplay.ui.ServerFeaturesActions
import app.autplay.ui.ServerFeaturesUiState
import app.autplay.ui.UiDestination
import app.autplay.ui.profilepairing.ExistingLocalDataChoice
import app.autplay.ui.profilepairing.ProfilePairingActions
import app.autplay.ui.profilepairing.SelfPairingActions
import app.autplay.ui.profilepairing.ProfileRemoteAction
import app.autplay.ui.social.SocialActions
import app.autplay.ui.playlist.ManualPlaylistActions
import app.autplay.application.profilepairing.ProfilePairingRuntime
import app.autplay.application.profilepairing.RuntimeLifecycleAction
import app.autplay.application.publicaccess.AccountInvitationParser
import app.autplay.application.publicaccess.PublicAccountRegistrationCoordinator
import app.autplay.application.publicaccess.AccountInvitation
import app.autplay.application.publicaccess.OwnerProvisioningCoordinator
import app.autplay.ui.player.NowPlayingRouteActions
import app.autplay.ui.downloads.DownloadsUiActions
import app.autplay.ui.downloads.controlArtistDownload
import app.autplay.ui.queue.QueueEditorUiActions
import androidx.media3.common.util.UnstableApi
import app.autplay.work.DeferredWorkKind
import app.autplay.work.DeferredWorkRequest
import app.autplay.work.DeferredWorkScheduler
import app.autplay.work.DeferredWorkSubject
import app.autplay.work.RemoteImportWorkScheduler
import app.autplay.work.VaultUploadWorkScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID
import app.autplay.ui.discoveryCandidateOperationKey
import app.autplay.ui.discoveryPolicyOperationKey
import app.autplay.ui.discoveryRunOperationKey

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun rememberDownloadsRouteActions(
    context: Context,
    binding: ClientEventBinding?,
    scope: CoroutineScope,
    settings: NonSecretSettingsStore,
    repository: DownloadIntentRepository,
    startTrack: (String, String, String, String?) -> Unit,
    downloadSelected: () -> Unit,
    reportError: (String) -> Unit,
): Pair<String?, DownloadsUiActions> {
    val profile = binding?.serverProfileId?.value
    var pendingIntent by remember { mutableStateOf<String?>(null) }
    var pendingArtists by remember(binding?.serverProfileId, binding?.userId) { mutableStateOf(emptySet<String>()) }
    var failedArtists by remember(binding?.serverProfileId, binding?.userId) { mutableStateOf(emptySet<String>()) }

    fun updateDownload(id: String, error: String, action: suspend () -> Unit) {
        if (pendingIntent != null) return
        pendingIntent = id
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                reportError(error)
            } finally {
                pendingIntent = null
            }
        }
    }

    return pendingIntent to DownloadsUiActions(
        allowMetered = { scope.launch { settings.mutate { it.copy(downloadOnMeteredNetwork = true) } } },
        pendingArtistCommands = pendingArtists,
        failedArtistCommands = failedArtists,
        controlArtist = { target, command ->
            if (binding != null && target.operationId !in pendingArtists) {
                pendingArtists += target.operationId
                failedArtists -= target.operationId
                scope.launch {
                    try {
                        controlArtistDownload(context, binding, target, command)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        failedArtists += target.operationId
                    } finally {
                        pendingArtists -= target.operationId
                    }
                }
            }
        },
        play = { download -> startTrack(download.localUserTrackRefId, "ORGANIC", "LIBRARY", download.stableId) },
        cancel = { download ->
            updateDownload(download.stableId, "DOWNLOAD_CANCEL_UNAVAILABLE") {
                repository.cancel(download.stableId, profile, System.currentTimeMillis())
            }
        },
        retry = { download ->
            updateDownload(download.stableId, "DOWNLOAD_RETRY_UNAVAILABLE") {
                repository.retry(download.stableId, profile, System.currentTimeMillis())
            }
        },
        downloadSelected = downloadSelected,
    )
}

@UnstableApi
internal fun buildNowPlayingRouteActions(
    playbackActions: PlaybackInteractionRouter,
    playerAdapter: PlaybackPresentationAdapter,
    playbackOwner: PlaybackSessionOwner,
    currentTrackRefId: () -> String?,
    currentQueueEntryId: () -> String?,
    scope: CoroutineScope,
    sliceRepository: LibraryVerticalSliceRepository,
    binding: () -> ClientEventBinding?,
    reportError: (String) -> Unit,
    queueActions: QueueEditorUiActions,
    downloadTrack: (String) -> Unit = {},
): NowPlayingRouteActions = NowPlayingRouteActions(
    togglePlayPause = playbackActions::toggleDirectPlayPause,
    toggleShuffle = playbackActions::toggleDirectShuffle,
    cycleRepeat = playbackActions::cycleDirectRepeatMode,
    recoveryBinding = binding(),
    previous = {
        scope.launch {
            runCatching { playbackOwner.dispatch(PlaybackCommand.Previous) }
                .onFailure { reportError("QUEUE_NAVIGATION_UNAVAILABLE") }
        }
    },
    next = {
        scope.launch {
            runCatching { playbackOwner.dispatch(PlaybackCommand.Next) }
                .onFailure { reportError("QUEUE_NAVIGATION_UNAVAILABLE") }
        }
    },
    seekBegin = playerAdapter::beginSeek,
    seekUpdate = playerAdapter::updateSeek,
    seekCommit = playbackActions::commitDirectSeek,
    seekCancel = playerAdapter::cancelSeek,
    like = { recordPlaybackPreference(currentTrackRefId, scope, sliceRepository, binding, "LIKED", reportError) },
    dislike = dislike@{
        val trackRefId = currentTrackRefId() ?: return@dislike
        val queueEntryId = currentQueueEntryId() ?: return@dislike
        val activeBinding = binding()
        scope.launch {
            applyPlaybackDislike(
                advance = { playbackOwner.dispatch(PlaybackCommand.NextIfCurrent(LocalId(queueEntryId))) },
                record = {
                    sliceRepository.setPlaybackPreference(
                        activeBinding, LocalId(trackRefId), LocalId.random(), "DISLIKED", null,
                        System.currentTimeMillis(),
                    )
                },
                reportError = reportError,
            )
        }
    },
    clearPreference = { recordPlaybackPreference(currentTrackRefId, scope, sliceRepository, binding, "NEUTRAL", reportError) },
    scheduleSleepTimer = { durationMs ->
        scope.launch {
            runCatching { playbackOwner.dispatch(PlaybackCommand.ScheduleSleepTimer(durationMs)) }
                .onFailure { reportError("SLEEP_TIMER_UNAVAILABLE") }
        }
    },
    stopAfterCurrentTrack = {
        val queueEntryId = currentQueueEntryId() ?: return@NowPlayingRouteActions
        scope.launch {
            runCatching { playbackOwner.dispatch(PlaybackCommand.StopAfterCurrentItem(LocalId(queueEntryId))) }
                .onFailure { reportError("SLEEP_TIMER_UNAVAILABLE") }
        }
    },
    cancelSleepTimer = {
        scope.launch {
            runCatching { playbackOwner.dispatch(PlaybackCommand.CancelSleepTimer) }
                .onFailure { reportError("SLEEP_TIMER_UNAVAILABLE") }
        }
    },
    observingChanged = { playerAdapter.setSurfaceObserving("full", it) },
    queue = queueActions,
    download = { currentTrackRefId()?.let(downloadTrack) },
)

private fun recordPlaybackPreference(
    currentTrackRefId: () -> String?,
    scope: CoroutineScope,
    repository: LibraryVerticalSliceRepository,
    binding: () -> ClientEventBinding?,
    preference: String,
    reportError: (String) -> Unit,
) {
    currentTrackRefId()?.let { trackRefId ->
        scope.launch {
            runCatching {
                repository.setPlaybackPreference(
                    binding(),
                    LocalId(trackRefId),
                    LocalId.random(),
                    preference,
                    null,
                    System.currentTimeMillis(),
                )
            }.onFailure { reportError("PREFERENCE_UNAVAILABLE") }
        }
    }
}

internal fun buildServerFeaturesActions(
    launchServerAction: (String, suspend (ServerFeatureRepository) -> Unit) -> Unit,
    binding: () -> ClientEventBinding?,
    state: () -> ServerFeaturesUiState,
    setState: (ServerFeaturesUiState) -> Unit,
    remoteImportJobId: () -> String?,
    setRemoteImportJobId: (String?) -> Unit,
    stateRepository: ServerFeatureStateRepository,
    context: Context,
    selectedUploadCandidate: () -> VaultUploadCandidate?,
    durableVaultUploads: () -> List<VaultUploadIntentEntity>,
    scope: CoroutineScope,
    chooseServerImport: () -> Unit,
): ServerFeaturesActions = ServerFeaturesActions(
    refreshHealth = {
        launchServerAction("SERVER_HEALTH") { server ->
            setState(state().copy(health = server.health()))
        }
    },
    refreshLibrary = {
        launchServerAction("SERVER_LIBRARY") { server ->
            setState(state().copy(library = server.librarySnapshot()))
        }
    },
    search = { query ->
        val expectedProfile = binding()?.serverProfileId?.value
        setState(state().copy(searchAttempted = true, searchError = false))
        launchServerAction("SERVER_SEARCH") { server ->
            val rows = server.searchLibrary(query)
            if (binding()?.serverProfileId?.value == expectedProfile) {
                setState(state().copy(searchResults = rows, searchAttempted = true, searchError = false))
            }
        }
    },
    chooseServerImport = chooseServerImport,
    refreshImport = {
        remoteImportJobId()?.let { jobId ->
            launchServerAction("SERVER_IMPORT_REFRESH") { server ->
                val report = server.importReport(jobId)
                stateRepository.recordImportReport(checkNotNull(binding()).serverProfileId, report, System.currentTimeMillis())
                setState(state().copy(importReport = report))
            }
        }
    },
    loadNextImport = {
        val current = state().importReport
        val cursor = current?.nextAfter
        if (current != null && cursor != null) {
            launchServerAction("SERVER_IMPORT_NEXT") { server ->
                val page = server.importReport(current.importJobId, cursor)
                setState(
                    state().copy(
                        importReport = page.copy(
                            entries = (current.entries + page.entries).distinctBy { it.importEntryId },
                        ),
                    ),
                )
            }
        }
    },
    cancelImport = {
        remoteImportJobId()?.let { jobId ->
            launchServerAction("SERVER_IMPORT_CANCEL") { server ->
                server.cancelImport(jobId)
                val report = server.importReport(jobId)
                stateRepository.recordImportReport(checkNotNull(binding()).serverProfileId, report, System.currentTimeMillis())
                setState(state().copy(importReport = report))
            }
        }
    },
    resumeImport = {
        remoteImportJobId()?.let { jobId ->
            launchServerAction("SERVER_IMPORT_RESUME") { server ->
                val activeBinding = checkNotNull(binding())
                val resumed = server.resumeImport(jobId)
                setRemoteImportJobId(resumed.importJobId)
                stateRepository.recordImportStart(activeBinding.serverProfileId, resumed, System.currentTimeMillis())
                val report = server.importReport(resumed.importJobId)
                stateRepository.recordImportReport(activeBinding.serverProfileId, report, System.currentTimeMillis())
                RemoteImportWorkScheduler.enqueue(context, resumed.importJobId)
                setState(state().copy(importReport = report))
            }
        }
    },
    reviewImport = { entry, action ->
        remoteImportJobId()?.let { jobId ->
            launchServerAction("SERVER_IMPORT_REVIEW") { server ->
                server.reviewImport(jobId, entry, action)
                val report = server.importReport(jobId)
                stateRepository.recordImportReport(checkNotNull(binding()).serverProfileId, report, System.currentTimeMillis())
                setState(state().copy(importReport = report))
            }
        }
    },
    uploadSelectedTrack = {
        val candidate = selectedUploadCandidate()
        val activeBinding = binding()
        if (candidate != null && activeBinding != null) scope.launch {
            val intent = stateRepository.enqueueVaultUpload(
                activeBinding.serverProfileId,
                candidate.localAudioStateId,
                candidate.serverRecordingId,
                candidate.knownSha256,
                candidate.knownSize,
                System.currentTimeMillis(),
            )
            VaultUploadWorkScheduler.enqueue(context, intent.uploadIntentId)
        }
    },
    cancelUpload = {
        durableVaultUploads().firstOrNull {
            it.state !in setOf(
                "COMMITTED", "REUSED", "QUARANTINED", "FAILED", "CANCELLED", "EXPIRED",
                "INGEST_POLLING_PAUSED",
            )
        }?.let { upload ->
            scope.launch {
                stateRepository.cancelVaultUpload(upload.uploadIntentId, System.currentTimeMillis())
                VaultUploadWorkScheduler.enqueue(context, upload.uploadIntentId)
            }
        }
    },
    recommendations = { home ->
        val expectedBinding = binding()
        val expectedProfile = expectedBinding?.serverProfileId?.value
        setState(state().copy(recommendationAttempted = true, recommendationError = false))
        launchServerAction("SERVER_RECOMMENDATIONS") { server ->
            val result = if (home) server.homeRecommendations() else server.recommendations()
            expectedBinding?.let {
                stateRepository.recordRecommendation(it.serverProfileId, result, System.currentTimeMillis())
            }
            if (binding()?.serverProfileId?.value == expectedProfile) {
                setState(state().copy(recommendation = result, recommendationAttempted = true, recommendationError = false))
            }
        }
    },
    exactReplay = {
        state().recommendation?.requestId?.let { requestId ->
            val expectedBinding = binding()
            val expectedProfile = expectedBinding?.serverProfileId?.value
            setState(state().copy(recommendationAttempted = true, recommendationError = false))
            launchServerAction("SERVER_REPLAY_EXACT") { server ->
                val result = server.exactRecommendationReplay(requestId)
                expectedBinding?.let {
                    stateRepository.recordRecommendation(it.serverProfileId, result, System.currentTimeMillis())
                }
                if (binding()?.serverProfileId?.value == expectedProfile) {
                    setState(state().copy(recommendation = result, recommendationAttempted = true, recommendationError = false))
                }
            }
        }
    },
    algorithmicReplay = {
        state().recommendation?.requestId?.let { requestId ->
            val expectedBinding = binding()
            val expectedProfile = expectedBinding?.serverProfileId?.value
            setState(state().copy(recommendationAttempted = true, recommendationError = false))
            launchServerAction("SERVER_REPLAY_ALGORITHMIC") { server ->
                val result = server.algorithmicRecommendationReplay(requestId)
                expectedBinding?.let {
                    stateRepository.recordRecommendation(it.serverProfileId, result, System.currentTimeMillis())
                }
                if (binding()?.serverProfileId?.value == expectedProfile) {
                    setState(state().copy(recommendation = result, recommendationAttempted = true, recommendationError = false))
                }
            }
        }
    },
    discovery = DiscoveryAutomationActions(
        refresh = {
            launchServerAction("DISCOVERY_AUTOMATION_REFRESH") { server ->
                setState(
                    state().copy(
                        discovery = state().discovery.copy(
                            snapshot = server.discoveryAutomationSnapshot(),
                            pendingOperation = null,
                        ),
                    ),
                )
            }
        },
        savePolicy = { command ->
            val key = discoveryPolicyOperationKey(command)
            resolvePendingDiscoveryOperation(
                state().discovery.pendingOperation,
                key,
                UUID.randomUUID().toString(),
            )?.let { operation ->
                setState(state().copy(discovery = state().discovery.copy(pendingOperation = operation)))
                launchServerAction("DISCOVERY_AUTOMATION_POLICY") { server ->
                    server.setDiscoveryPolicy(command, operation.operationId)
                    setState(
                        state().copy(
                            discovery = state().discovery.copy(
                                snapshot = server.discoveryAutomationSnapshot(),
                                pendingOperation = null,
                            ),
                        ),
                    )
                }
            }
        },
        runNow = { policy ->
            val key = discoveryRunOperationKey(policy.policyId)
            resolvePendingDiscoveryOperation(
                state().discovery.pendingOperation,
                key,
                UUID.randomUUID().toString(),
            )?.let { operation ->
                setState(state().copy(discovery = state().discovery.copy(pendingOperation = operation)))
                launchServerAction("DISCOVERY_AUTOMATION_RUN") { server ->
                    server.startDiscovery(policy.policyId, operation.operationId)
                    setState(
                        state().copy(
                            discovery = state().discovery.copy(
                                snapshot = server.discoveryAutomationSnapshot(),
                                pendingOperation = null,
                            ),
                        ),
                    )
                }
            }
        },
        openRun = { run ->
            launchServerAction("DISCOVERY_AUTOMATION_CANDIDATES") { server ->
                setState(
                    state().copy(
                        discovery = state().discovery.copy(
                            selectedRunId = run.runId,
                            candidates = server.discoveryCandidates(run.runId),
                        ),
                    ),
                )
            }
        },
        candidateAction = { candidate, action ->
            val key = discoveryCandidateOperationKey(candidate.candidateId, action)
            resolvePendingDiscoveryOperation(
                state().discovery.pendingOperation,
                key,
                UUID.randomUUID().toString(),
            )?.let { operation ->
                setState(state().copy(discovery = state().discovery.copy(pendingOperation = operation)))
                launchServerAction("DISCOVERY_AUTOMATION_CANDIDATE_ACTION") { server ->
                    server.actOnDiscoveryCandidate(candidate.candidateId, action, operation.operationId)
                    setState(
                        state().copy(
                            discovery = state().discovery.copy(
                                selectedRunId = candidate.runId,
                                candidates = server.discoveryCandidates(candidate.runId),
                                pendingOperation = null,
                            ),
                        ),
                    )
                }
            }
        },
    ),
)

internal fun resolvePendingDiscoveryOperation(
    existing: PendingDiscoveryOperation?,
    key: String,
    newOperationId: String,
): PendingDiscoveryOperation? = when {
    existing == null -> PendingDiscoveryOperation(key, newOperationId)
    existing.key == key -> existing
    else -> null
}

internal fun buildManualPlaylistActions(
    scope: CoroutineScope,
    binding: () -> ClientEventBinding?,
    sliceRepository: LibraryVerticalSliceRepository,
    playlistProfileId: String?,
    trackTitle: suspend (String) -> String?,
    reportError: (String) -> Unit,
    playEntry: (String) -> Unit = {},
): ManualPlaylistActions = ManualPlaylistActions(
    containingPlaylists = { trackId -> sliceRepository.containingPlaylists(playlistProfileId, trackId) },
    trackTitle = trackTitle,
    create = { name, description ->
        scope.launch {
            runCatching {
                sliceRepository.createPlaylist(
                    binding(), LocalId.random(), LocalId.random(), name, description, System.currentTimeMillis(),
                )
            }.onFailure { reportError("PLAYLIST_CREATE_UNAVAILABLE") }
        }
    },
    createWithTrack = { operationId, name, description, trackId ->
        val owner = binding()
        scope.launch {
            runCatching {
                sliceRepository.createPlaylistWithTrack(owner, LocalId(operationId), name, description, LocalId(trackId), System.currentTimeMillis())
            }.onFailure { reportError("PLAYLIST_CREATE_UNAVAILABLE") }
        }
    },
    rename = { playlistId, name, description ->
        scope.launch {
            runCatching {
                sliceRepository.updatePlaylistMetadata(
                    binding(), LocalId(playlistId), LocalId.random(), name, description, System.currentTimeMillis(),
                )
            }.onFailure { reportError("PLAYLIST_UPDATE_UNAVAILABLE") }
        }
    },
    delete = { playlistId ->
        scope.launch {
            runCatching {
                sliceRepository.deletePlaylist(binding(), LocalId(playlistId), LocalId.random(), System.currentTimeMillis())
            }.onFailure { reportError("PLAYLIST_DELETE_UNAVAILABLE") }
        }
    },
    addTrack = { playlistId, trackRefId ->
        scope.launch {
            runCatching {
                sliceRepository.addPlaylistEntry(
                    binding(), LocalId(playlistId), LocalId.random(), LocalId(trackRefId), LocalId.random(), null, null,
                    System.currentTimeMillis(), prepend = true,
                )
            }.onFailure { reportError("PLAYLIST_ENTRY_UNAVAILABLE") }
        }
    },
    moveEntryBefore = { entryId, beforeEntryId ->
        scope.launch {
            runCatching {
                sliceRepository.reorderPlaylistEntry(
                    binding(), LocalId(entryId), beforeEntryId?.let(::LocalId), LocalId.random(), System.currentTimeMillis(),
                )
            }.onFailure { reportError("PLAYLIST_ENTRY_UNAVAILABLE") }
        }
    },
    playEntry = playEntry,
)

@UnstableApi
internal fun buildLegacySecondaryRouteActions(
    scope: CoroutineScope,
    binding: () -> ClientEventBinding?,
    playlists: () -> List<CoreHomePlaylistSummary>,
    libraryEntries: () -> List<CoreLibraryEntrySummary>,
    selectedTrackRefId: () -> String?,
    sliceRepository: LibraryVerticalSliceRepository,
    chooseTrackDownload: (String) -> Unit,
    syncScheduler: DeferredWorkScheduler,
    resolvePlaylistOrder: suspend (PlaylistOrderConflict, PlaylistOrderChoice) -> Boolean,
    resolveServerRecordingId: suspend (String) -> String?,
    playbackActions: PlaybackInteractionRouter,
    reportError: (String) -> Unit,
    serverFeaturesActions: ServerFeaturesActions,
    navigate: (UiDestination) -> Unit,
    launchServerAction: (String, suspend (ServerFeatureRepository) -> Unit) -> Unit,
    settings: NonSecretSettings,
    settingsStore: NonSecretSettingsStore,
    context: Context,
    profilePairingRuntime: ProfilePairingRuntime,
    publicRegistrationCoordinator: PublicAccountRegistrationCoordinator,
    ownerProvisioningCoordinator: OwnerProvisioningCoordinator?,
    pickPublicAccountInvitation: () -> Unit,
    scanPublicAccountInvitation: () -> Unit,
    scanServerQr: () -> Unit,
    scanEnrollmentInvitation: () -> Unit,
    shareOwnerAccountInvitation: (AccountInvitation) -> Unit,
    admissionRuntime: app.autplay.application.profilepairing.AdmissionRuntime,
    admissionSnapshot: app.autplay.application.profilepairing.PairingFlowSnapshot?,
    importProfileId: String,
    importRepository: LocalImportReviewRepository,
    importActions: app.autplay.ui.LegacyImportRouteActions,
    chooseLibraryRoot: () -> Unit,
    exportSettings: () -> Unit,
    importSettings: () -> Unit,
    refreshDeveloperMode: () -> Unit,
    social: SocialActions,
    manualPlaylists: ManualPlaylistActions,
    openPlaylist: (String) -> Unit,
    selfPairingActions: SelfPairingActions = SelfPairingActions(),
    portableAccountActions: app.autplay.ui.profilepairing.PortableAccountActions = app.autplay.ui.profilepairing.PortableAccountActions(),
    confirmProfileAction: suspend (ProfileRemoteAction, String, CharArray) -> Boolean = { _, _, password -> password.fill('\u0000'); false },
    accountRecoveryActions: AccountRecoveryActions = AccountRecoveryActions(),
    accountDeletionActions: AccountDeletionActions = AccountDeletionActions(),
    refreshOwnerStatistics: () -> Unit = {},
    editArtistChoices: (() -> Unit)? = null,
): LegacySecondaryRouteActions = LegacySecondaryRouteActions(
    editArtistChoices = editArtistChoices,
    checkAccountConnection = {
        val owner = checkNotNull(binding())
        AutPlayRuntime.serverFeatures(context, owner).checkAccountConnection()
    },
    manualPlaylists = manualPlaylists,
    refreshOwnerStatistics = refreshOwnerStatistics,
    openPlaylist = openPlaylist,
    importActions = importActions,
    downloadSelectedTrack = {
        val entry = libraryEntries().firstOrNull { it.localUserTrackRefId == selectedTrackRefId() }
        entry?.let { chooseTrackDownload(it.localUserTrackRefId) }
    },
    resolvePlaylistOrder = resolvePlaylistOrder,
    retrySync = {
        binding()?.let { activeBinding ->
            scope.launch {
                try {
                    // A manual retry must replace a worker waiting in exponential backoff.
                    val database = AutPlayRuntime.database(context)
                    val initializer = SyncBindingInitializer(database)
                    initializer.retryInterruptedEvents(activeBinding)
                    if (database.syncDao().hasLegacyPlaylistOrderConflict(activeBinding.serverProfileId.value)) {
                        val cursor = database.syncDao().cursor(activeBinding.serverProfileId.value)
                        if (cursor?.bootstrapState == "READY") initializer.requestFullSnapshot(activeBinding)
                    }
                    syncScheduler.reconcile(syncWorkRequest(activeBinding))
                    AutPlayRuntime.reconcileListeningSync(context, activeBinding)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    reportError("SYNC_RETRY_UNAVAILABLE")
                }
            }
        }
    },
    resolveServerRecordingId = resolveServerRecordingId,
    startWavePlayback = playbackActions::startWavePlayback,
    pauseWavePlayback = playbackActions::pauseWavePlayback,
    reportError = reportError,
    serverFeatures = serverFeaturesActions,
    openSettings = { navigate(UiDestination.Settings) },
    openSync = { navigate(UiDestination.SyncStatus) },
    logout = {
        launchServerAction("SERVER_LOGOUT") { server ->
            server.logout()
            BindingAuthorityWriteGate.serialized {
                settings.activeServerProfileId?.let { profile ->
                    OfflineRecommendationRepository(AutPlayRuntime.database(context))
                        .purgeLocalRecommendationContext(profile.value)
                    AndroidKeystoreCredentialStore(context.applicationContext).clear(profile)
                }
                settingsStore.mutate(::deactivateServerBinding)
            }
        }
    },
    logoutAll = {
        launchServerAction("SERVER_LOGOUT_ALL") { server ->
            server.logoutAll()
            BindingAuthorityWriteGate.serialized {
                settings.activeServerProfileId?.let { profile ->
                    OfflineRecommendationRepository(AutPlayRuntime.database(context))
                        .purgeLocalRecommendationContext(profile.value)
                    AndroidKeystoreCredentialStore(context.applicationContext).clear(profile)
                }
                settingsStore.mutate(::deactivateServerBinding)
            }
        }
    },
    revokeCurrentDevice = {
        settings.deviceId?.value?.let { deviceId ->
            launchServerAction("SERVER_DEVICE_REVOKE") { server ->
                server.revokeDevice(deviceId)
                BindingAuthorityWriteGate.serialized {
                    settings.activeServerProfileId?.let { profile ->
                        OfflineRecommendationRepository(AutPlayRuntime.database(context))
                            .purgeLocalRecommendationContext(profile.value)
                        AndroidKeystoreCredentialStore(context.applicationContext).clear(profile)
                    }
                    settingsStore.mutate(::deactivateServerBinding)
                }
            }
        }
    },
    disconnectLocally = {
        reportError("ACCOUNT_REAUTHENTICATION_REQUIRED")
    },
    profilePairing = ProfilePairingActions(
        portableAccount = portableAccountActions,
        confirmRemoteAction = confirmProfileAction,
        selfPairing = selfPairingActions,
        accountRecovery = accountRecoveryActions,
        accountDeletion = accountDeletionActions,
        startDiscovery = { origin -> scope.launch { profilePairingRuntime.connectToServer(origin) } },
        scanServerQr = scanServerQr,
        confirmTrust = profilePairingRuntime::confirmTrust,
        cancelPairing = {
            admissionRuntime.cancel()
            profilePairingRuntime.cancel()
        },
        exchangeInvitation = profilePairingRuntime::exchangeInvitation,
        scanEnrollmentInvitation = scanEnrollmentInvitation,
        chooseLocalData = { choice ->
            when (choice) {
                ExistingLocalDataChoice.KEEP_ON_PHONE -> profilePairingRuntime.chooseLocalData(false)
                ExistingLocalDataChoice.REVIEW_AND_CONNECT -> profilePairingRuntime.chooseLocalData(true)
                ExistingLocalDataChoice.CANCEL -> profilePairingRuntime.cancelFirstBinding()
            }
        },
        reviewLocalData = profilePairingRuntime::reviewLocalData,
        cancelLocalDataReview = profilePairingRuntime::cancelLocalDataReview,
        applyLocalDataSelection = profilePairingRuntime::applyLocalDataSelection,
        createInvitation = profilePairingRuntime::createInvitation,
        cancelCreatedInvitation = profilePairingRuntime::cancelCreatedInvitation,
        dismissCreatedInvitation = profilePairingRuntime::dismissCreatedInvitation,
        retry = profilePairingRuntime::retry,
        openSync = { navigate(UiDestination.SyncStatus) },
        performRemoteAction = { action -> profilePairingRuntime.performLifecycle(
            when (action) {
                ProfileRemoteAction.LOGOUT_CURRENT -> RuntimeLifecycleAction.LOGOUT_CURRENT
                ProfileRemoteAction.LOGOUT_ALL -> RuntimeLifecycleAction.LOGOUT_ALL
                ProfileRemoteAction.REVOKE_CURRENT_DEVICE -> RuntimeLifecycleAction.REVOKE_CURRENT_DEVICE
                ProfileRemoteAction.DISCONNECT_LOCAL -> RuntimeLifecycleAction.DISCONNECT_LOCAL
            },
        ) },
        reenrollTrustedDevice = { admissionSnapshot?.let(admissionRuntime::reenrollTrusted) },
        redeemPublicAccountInvitation = { document ->
            publicRegistrationCoordinator.importDocument(
                AccountInvitationParser.MIME_TYPE,
                document.toByteArray(Charsets.UTF_8),
            )
        },
        pickPublicAccountInvitation = pickPublicAccountInvitation,
        scanPublicAccountInvitation = scanPublicAccountInvitation,
        confirmPublicAccountTrust = publicRegistrationCoordinator::confirmTrust,
        confirmPublicAccountRegistration = publicRegistrationCoordinator::confirmAndRedeem,
        cancelPublicAccountRegistration = publicRegistrationCoordinator::cancel,
        refreshOwnerProvisioning = { ownerProvisioningCoordinator?.refresh() },
        createOwnerAccountInvitation = { displayName, expiresInSeconds ->
            ownerProvisioningCoordinator?.create(displayName, expiresInSeconds)
        },
        cancelOwnerAccountInvitation = { invitationId ->
            ownerProvisioningCoordinator?.cancelInvitation(invitationId)
        },
        disableProvisionedAccount = { userId ->
            ownerProvisioningCoordinator?.disableAccount(userId)
        },
        dismissOwnerAccountInvitation = { ownerProvisioningCoordinator?.dismissShownInvitation() },
        shareOwnerAccountInvitation = shareOwnerAccountInvitation,
        admission = app.autplay.ui.profilepairing.AdmissionActions(
            request = { admissionSnapshot?.let(admissionRuntime::request) },
            confirmComparison = admissionRuntime::confirmComparison,
            poll = admissionRuntime::poll,
            confirmAccount = admissionRuntime::confirmAccount,
            cancel = {
                admissionRuntime.cancel()
                profilePairingRuntime.cancel()
            },
            retry = { admissionSnapshot?.let(admissionRuntime::retry) },
        ),
    ),
    updateSettings = { transform ->
        scope.launch {
            val error = updateFrontendSettings(settingsStore, transform)
            if (error != null) {
                reportError(error)
            }
        }
    },
    changeAppLanguage = { language ->
        scope.launch {
            val error = updateFrontendSettings(settingsStore) { current ->
                current.copy(appLanguage = language.storedValue)
            }
            if (error == null) {
                synchronizeFrameworkAppLanguage(context, language)
            } else {
                reportError(error)
            }
        }
    },
    chooseLibraryRoot = chooseLibraryRoot,
    rescanLibraryRoot = {
        settings.libraryRootTreeUri?.let { treeUri ->
            scope.launch {
                runCatching {
                    scanLibraryRoot(context, treeUri, importProfileId, importRepository)
                }.onSuccess { outcome ->
                    navigate(UiDestination.ImportReview)
                    if (outcome.truncated) reportError("LIBRARY_ROOT_SCAN_LIMIT_REACHED")
                }.onFailure { reportError("LIBRARY_ROOT_SCAN_UNAVAILABLE") }
            }
        }
    },
    exportSettings = exportSettings,
    importSettings = importSettings,
    refreshDeveloperMode = refreshDeveloperMode,
    social = social,
    navigate = navigate,
)

internal fun syncWorkRequest(binding: ClientEventBinding): DeferredWorkRequest =
    DeferredWorkRequest(
        DeferredWorkKind.SYNC,
        DeferredWorkSubject.Device(binding.deviceId),
        binding.serverProfileId,
    )
