package app.autplay

import app.autplay.application.sync.PlaylistOrderChoice
import app.autplay.application.sync.PlaylistOrderConflict
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import app.autplay.application.sync.SyncWorkState
import app.autplay.ui.profilepairing.accountConnection
import app.autplay.ui.profilepairing.accountTransferMessage
import app.autplay.ui.profilepairing.canStartSync
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import app.autplay.application.download.DownloadIntentPresentation
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.library.CoreHomePlaylistSummary
import app.autplay.application.library.CoreLibraryEntrySummary
import app.autplay.application.sync.SyncStatus
import app.autplay.application.wave.WaveCoordinator
import app.autplay.data.settings.NonSecretSettings
import app.autplay.playback.presentation.WavePlaybackCommandOutcome
import app.autplay.ui.LegacyImportRoute
import app.autplay.ui.LegacyImportRouteActions
import app.autplay.ui.LegacyImportRouteState
import app.autplay.ui.AppLanguage
import app.autplay.ui.ServerFeaturesActions
import app.autplay.ui.ServerFeaturesScreen
import app.autplay.ui.ServerFeaturesUiState
import app.autplay.ui.UiDestination
import app.autplay.ui.profilepairing.ProfilePairingActions
import app.autplay.ui.profilepairing.ProfilePairingUiState
import app.autplay.ui.settings.settingsPageMotion
import app.autplay.application.social.SocialRuntimeState
import app.autplay.application.statistics.OwnerProfileStatisticsState
import app.autplay.ui.social.SocialActions
import app.autplay.ui.social.SocialPanel
import app.autplay.ui.statistics.OwnerProfileStatisticsCard
import app.autplay.ui.playlist.ManualPlaylistActions
import app.autplay.ui.playlist.ManualPlaylistHub
import app.autplay.ui.playlist.ManualPlaylistText
import app.autplay.ui.playlist.ManualPlaylistUi

internal data class LegacySecondaryRouteState(
    val destination: UiDestination,
    val view: String,
    val playlists: List<CoreHomePlaylistSummary>,
    val libraryEntries: List<CoreLibraryEntrySummary>,
    val artists: List<ArtistSummary>,
    val selectedTrackRefId: String?,
    val historyCount: Int,
    val importState: LegacyImportRouteState,
    val downloads: List<DownloadIntentPresentation>,
    val isProfileBound: Boolean,
    val syncStatus: SyncStatus,
    val playlistOrderConflicts: List<PlaylistOrderConflict> = emptyList(),
    val waveCoordinator: WaveCoordinator?,
    val roomPhotos: WaveRoomPhotosState? = null,
    val serverUiState: ServerFeaturesUiState,
    val selectedTrackLabel: String?,
    val selectedTrackUploadEligible: Boolean,
    val settings: NonSecretSettings,
    val profilePairing: ProfilePairingUiState,
    val ownerStatisticsState: OwnerProfileStatisticsState = OwnerProfileStatisticsState(),
    val social: SocialRuntimeState,
    val socialAvailable: Boolean,
    val stableError: String?,
    val trainingConsent: TrainingConsentUi = TrainingConsentUi(),
)

internal data class LegacySecondaryRouteActions(
    val manualPlaylists: ManualPlaylistActions = ManualPlaylistActions(),
    val refreshOwnerStatistics: () -> Unit = {},
    val openPlaylist: (String) -> Unit,
    val importActions: LegacyImportRouteActions,
    val downloadSelectedTrack: () -> Unit,
    val retrySync: () -> Unit,
    val repairSync: () -> Unit,
    val resolvePlaylistOrder: suspend (PlaylistOrderConflict, PlaylistOrderChoice) -> Boolean = { _, _ -> false },
    val resolveServerRecordingId: suspend (String) -> String?,
    val startWavePlayback: suspend () -> WavePlaybackCommandOutcome,
    val pauseWavePlayback: suspend () -> WavePlaybackCommandOutcome,
    val reportError: (String) -> Unit,
    val serverFeatures: ServerFeaturesActions,
    val openSettings: () -> Unit,
    val openSync: () -> Unit,
    val logout: () -> Unit,
    val logoutAll: () -> Unit,
    val revokeCurrentDevice: () -> Unit,
    val disconnectLocally: () -> Unit,
    val profilePairing: ProfilePairingActions,
    val updateSettings: ((NonSecretSettings) -> NonSecretSettings) -> Unit,
    val changeAppLanguage: (AppLanguage) -> Unit,
    val chooseLibraryRoot: () -> Unit,
    val rescanLibraryRoot: () -> Unit,
    val exportSettings: () -> Unit,
    val importSettings: () -> Unit,
    val refreshDeveloperMode: () -> Unit,
    val checkAccountConnection: suspend () -> Unit,
    val social: SocialActions,
    val navigate: (UiDestination) -> Unit,
    val editArtistChoices: (() -> Unit)? = null,
)

@Composable
private fun SyncAttemptStatus(
    profile: ProfilePairingUiState,
    status: SyncStatus,
    retry: () -> Unit,
    repair: () -> Unit,
) {
    val enabled = status.canStartSync(profile.accountConnection(firstBindReserved = false))
    status.lastAttemptAtMs?.let {
        Text(stringResource(R.string.sync_last_attempt_time, DateFormat.getDateTimeInstance().format(Date(it))))
    }
    val result = when {
        status.enqueueFailed -> R.string.account_sync_enqueue_failed
        status.work == SyncWorkState.RUNNING -> R.string.sync_attempt_running
        status.work == SyncWorkState.QUEUED -> R.string.sync_attempt_queued
        status.sessionRequired -> R.string.sync_failure_session
        status.accessDenied -> R.string.account_sync_permission
        status.trustError -> R.string.account_sync_untrusted
        status.journalMismatch -> R.string.account_sync_journal_mismatch
        status.work == SyncWorkState.RETRY && !status.networkAvailable -> R.string.account_sync_waiting_network
        status.work == SyncWorkState.RETRY && status.serverUnavailable -> R.string.account_sync_server_retry
        status.work == SyncWorkState.RETRY -> R.string.account_sync_retry
        status.lastErrorCode == "SYNC_PAGE_STALLED" -> R.string.account_sync_stalled
        status.timedOut || status.lastErrorCode == "NETWORK_INTERRUPTED" -> R.string.account_sync_delay
        status.serverUnavailable -> R.string.sync_failure_network
        status.lastErrorCode == "UPGRADE_REQUIRED" -> R.string.sync_failure_upgrade
        status.lastErrorCode == "PUSH_DRAIN_PENDING" -> R.string.sync_pending_changes
        status.lastErrorCode == "SNAPSHOT_RESTART_PENDING" -> R.string.sync_snapshot_retry
        status.lastErrorCode?.removePrefix("SYNC_HTTP_")?.toIntOrNull() in 500..599 -> R.string.sync_failure_server
        status.lastErrorCode != null -> R.string.sync_last_attempt_failed
        status.lastAttemptAtMs != null && (status.lastSuccessAtMs ?: 0) >= status.lastAttemptAtMs -> R.string.sync_attempt_success
        else -> null
    }
    result?.let { Text(stringResource(it)) }
    status.accountWork.accountTransferMessage()?.let { Text(stringResource(it)) }
    Button(onClick = retry, enabled = enabled) { Text(stringResource(R.string.sync_retry)) }
    Button(onClick = repair, enabled = enabled && status.networkAvailable && !status.journalMismatch) {
        Text(stringResource(R.string.sync_repair_queue))
    }
}

@Composable
internal fun LegacySecondaryRouteRenderer(
    state: LegacySecondaryRouteState,
    actions: LegacySecondaryRouteActions,
    contentPadding: PaddingValues,
) {
    val accountPages = app.autplay.ui.profilepairing.LocalAccountNavigationHost.current
        .takeIf { state.destination == UiDestination.SettingsAccount }
    val scroll = accountPages?.scroll ?: androidx.compose.runtime.key(state.destination.route) { rememberScrollState() }
    val settingsPage = state.destination.isSettingsDestination || state.destination == UiDestination.Profile
    val motion = if (settingsPage) Modifier.settingsPageMotion(state.destination) else Modifier
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .then(motion)
            .then(if (state.destination == UiDestination.SettingsExclusions) Modifier else Modifier.verticalScroll(scroll))
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (state.destination != UiDestination.Profile && state.destination != UiDestination.Statistics &&
            state.destination != UiDestination.WaveRooms &&
            !state.destination.isSettingsDestination) {
            Text(text = stringResource(state.destination.labelRes), style = MaterialTheme.typography.headlineSmall)
        }
        when (state.view) {
            "Playlists" -> {
                Text(stringResource(R.string.playlists_count, state.playlists.size))
                ManualPlaylistHub(
                    playlists = state.playlists.map { ManualPlaylistUi(it.stableId, it.title, it.description, it.artworkTrackId) },
                    selectedTrackRefId = state.selectedTrackRefId,
                    actions = actions.manualPlaylists,
                    onOpenPlaylist = actions.openPlaylist,
                    text = ManualPlaylistText(
                        create = stringResource(R.string.playlist_create),
                        add = stringResource(R.string.playlist_add_selected),
                        cancel = stringResource(R.string.action_cancel),
                        remove = stringResource(R.string.action_remove),
                        save = stringResource(R.string.action_save),
                        rename = stringResource(R.string.playlist_rename),
                        delete = stringResource(R.string.playlist_delete),
                        name = stringResource(R.string.playlist_name),
                        description = stringResource(R.string.playlist_description),
                        selectPlaylist = stringResource(R.string.playlist_select_target),
                        moveUp = stringResource(R.string.playlist_move_up),
                        moveDown = stringResource(R.string.playlist_move_down),
                        confirmDelete = stringResource(R.string.playlist_confirm_delete),
                        empty = stringResource(R.string.playlist_empty),
                        play = stringResource(R.string.action_play),
                    ),
                )
            }
            "History" -> Text(stringResource(R.string.history_count, state.historyCount))
            "Import" -> LegacyImportRoute(state.importState, actions.importActions)
            "Downloads" -> {
                Text(stringResource(R.string.downloads_count, state.downloads.size))
                state.downloads.firstOrNull()?.let { Text(downloadStateLabel(it.state)) }
                val canDownload = state.isProfileBound && state.libraryEntries.any {
                    it.localUserTrackRefId == state.selectedTrackRefId
                }
                Button(enabled = canDownload, onClick = actions.downloadSelectedTrack) {
                    Text(stringResource(R.string.download_selected_track))
                }
            }
            "Sync" -> {
                if (!state.isProfileBound) {
                    Text(stringResource(R.string.sync_requires_server))
                } else {
                    Text(stringResource(R.string.sync_pending_count, state.syncStatus.pending))
                    Text(stringResource(R.string.sync_attention_count, state.syncStatus.deadLetters + state.syncStatus.conflicts))
                    Text(
                        state.syncStatus.lastSuccessAtMs?.let {
                            stringResource(R.string.sync_last_success, DateFormat.getDateTimeInstance().format(Date(it)))
                        } ?: stringResource(R.string.sync_not_run_yet),
                    )
                    SyncAttemptStatus(state.profilePairing, state.syncStatus, actions.retrySync, actions.repairSync)
                    app.autplay.ui.sync.PlaylistOrderConflicts(
                        state.playlistOrderConflicts, actions.resolvePlaylistOrder,
                    )
                }
            }
            "Wave" -> WaveFrontendScreen(
                coordinator = state.waveCoordinator,
                roomPhotos = state.roomPhotos,
                isProfileBound = state.isProfileBound,
                localTrackRefId = state.selectedTrackRefId,
                resolveServerRecordingId = actions.resolveServerRecordingId,
                onStartPlayback = actions.startWavePlayback,
                onPausePlayback = actions.pauseWavePlayback,
                onError = actions.reportError,
                settings = state.settings,
                libraryEntries = state.libraryEntries,
                onOpenProfile = { actions.navigate(UiDestination.SettingsAccount) },
                social = state.social.takeIf { state.socialAvailable },
                socialActions = actions.social,
            )
            "Server" -> ServerFeaturesScreen(
                isBound = state.isProfileBound,
                selectedTrackLabel = state.selectedTrackLabel,
                selectedTrackUploadEligible = state.selectedTrackUploadEligible,
                localArtists = state.artists,
                state = state.serverUiState,
                actions = actions.serverFeatures,
            )
            "Profile" -> UserProfileScreen(state, actions)
            "Statistics" -> app.autplay.ui.statistics.OwnerProfileStatisticsCard(state.ownerStatisticsState, actions.refreshOwnerStatistics)
            "SettingsAccount" -> ProfileFrontendScreen(state.profilePairing, actions.profilePairing, showHero = false)
            "Settings" -> SettingsFrontendScreen(
                page = state.destination,
                profileName = state.profileDisplayName(),
                accountSummary = stringResource(settingsAccountSummary(state.profilePairing,
                    linked = state.isProfileBound && !state.settings.accountSignedOut)),
                onChooseAudio = actions.importActions.chooseAudio,
                settings = state.settings,
                onUpdate = actions.updateSettings,
                onAppLanguageChange = actions.changeAppLanguage,
                onChooseLibraryRoot = actions.chooseLibraryRoot,
                onRescanLibraryRoot = actions.rescanLibraryRoot,
                onExportSettings = actions.exportSettings,
                onImportSettings = actions.importSettings,
                statisticsSettings = state.social.statisticsSettings,
                statisticsSettingsErrorCode = state.social.statisticsSettingsErrorCode,
                onStatisticsVisibilityChange = actions.social.setProfileStatisticsVisibility,
                trainingConsent = state.trainingConsent,
                onRefreshDeveloperMode = actions.refreshDeveloperMode,
                checkConnection = actions.checkAccountConnection.takeIf { state.isProfileBound && !state.settings.accountSignedOut },
                lastSyncAtMs = state.syncStatus.lastSuccessAtMs,
                editArtistChoices = actions.editArtistChoices,
                onNavigate = actions.navigate,
            )
            else -> Text(stringResource(R.string.state_unavailable_body))
        }
    }
}

@Composable
private fun downloadStateLabel(state: String): String = stringResource(
    when (state) {
        "COMPLETED" -> R.string.download_state_completed
        "FAILED" -> R.string.download_state_failed
        "CANCELLED" -> R.string.download_state_cancelled
        else -> R.string.download_state_in_progress
    },
)
