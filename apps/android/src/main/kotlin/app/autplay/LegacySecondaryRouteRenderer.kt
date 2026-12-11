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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.autplay.application.sync.ClientEventBinding
import app.autplay.work.uniqueName
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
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
    val retrySync: () -> Job?,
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
private fun SyncAttemptStatus(settings: NonSecretSettings, status: SyncStatus, retry: () -> Job?) {
    val context = LocalContext.current.applicationContext
    val binding = settings.activeServerProfileId?.let { profile ->
        val user = settings.activeUserId ?: return@let null
        val device = settings.deviceId ?: return@let null
        ClientEventBinding(user, device, profile)
    }
    val work = remember(context, binding) {
        if (binding == null) flowOf(emptyList())
        else WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(syncWorkRequest(binding).uniqueName())
    }
    val jobs by work.collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var submitting by remember(binding) { mutableStateOf(false) }
    val running = jobs.any { it.state == WorkInfo.State.RUNNING }
    val queued = submitting || jobs.any {
        it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 0
    }

    status.lastAttemptAtMs?.let {
        Text(stringResource(R.string.sync_last_attempt_time, DateFormat.getDateTimeInstance().format(Date(it))))
    }
    val result = when {
        running -> R.string.sync_attempt_running
        queued -> R.string.sync_attempt_queued
        status.lastErrorCode == "NETWORK_UNAVAILABLE" -> R.string.sync_failure_network
        status.lastErrorCode in setOf("SESSION_REQUIRED", "SYNC_HTTP_401", "SYNC_HTTP_403") -> R.string.sync_failure_session
        status.lastErrorCode == "UPGRADE_REQUIRED" -> R.string.sync_failure_upgrade
        status.lastErrorCode == "PUSH_DRAIN_PENDING" -> R.string.sync_pending_changes
        status.lastErrorCode == "SNAPSHOT_RESTART_PENDING" -> R.string.sync_snapshot_retry
        status.lastErrorCode?.removePrefix("SYNC_HTTP_")?.toIntOrNull() in 500..599 -> R.string.sync_failure_server
        status.lastErrorCode != null -> R.string.sync_last_attempt_failed
        status.lastAttemptAtMs != null && (status.lastSuccessAtMs ?: 0) >= status.lastAttemptAtMs -> R.string.sync_attempt_success
        else -> null
    }
    result?.let { Text(stringResource(it)) }
    Button(onClick = {
        submitting = true
        val job = retry()
        scope.launch {
            job?.join()
            submitting = false
        }
    }, enabled = !running && !queued) { Text(stringResource(R.string.sync_retry)) }
}

@Composable
internal fun LegacySecondaryRouteRenderer(
    state: LegacySecondaryRouteState,
    actions: LegacySecondaryRouteActions,
    contentPadding: PaddingValues,
) {
    val scroll = androidx.compose.runtime.key(state.destination.route) { rememberScrollState() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .verticalScroll(scroll)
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
                    SyncAttemptStatus(state.settings, state.syncStatus, actions.retrySync)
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
                profileName = state.profilePairing.accountLabel ?: state.profilePairing.portableAccount?.status?.publicId
                    ?: state.settings.pendingPublicId,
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
