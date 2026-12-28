package app.autplay.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import app.autplay.ui.playlist.AddTrackToPlaylistDialog
import app.autplay.ui.playlist.ManualPlaylistActions
import app.autplay.ui.playlist.ManualPlaylistUi
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.application.sync.ClientEventBinding
import app.autplay.work.TrackAudioRecoveryWork
import androidx.work.WorkManager
import androidx.work.WorkInfo
import kotlinx.coroutines.flow.flowOf
import app.autplay.ui.HomeSwipeTargets
import app.autplay.ui.ShareTrackDialog
import app.autplay.ui.queue.QueueEditorUiActions
import app.autplay.ui.queue.QueueEditorUiState

internal data class NowPlayingRouteActions(
    val voiceControls: @Composable () -> Unit = {},
    val togglePlayPause: () -> Unit,
    val recoveryBinding: ClientEventBinding? = null,
    val toggleShuffle: () -> Unit,
    val cycleRepeat: () -> Unit,
    val previous: () -> Unit = {},
    val next: () -> Unit = {},
    val seekBegin: (PlaybackPresentationState, Long) -> Unit,
    val seekUpdate: (Long) -> Unit,
    val seekCommit: () -> Unit,
    val seekCancel: () -> Unit,
    val like: () -> Unit,
    val dislike: () -> Unit,
    val clearPreference: () -> Unit,
    val scheduleSleepTimer: (Long) -> Unit,
    val stopAfterCurrentTrack: () -> Unit,
    val cancelSleepTimer: () -> Unit,
    val observingChanged: (Boolean) -> Unit,
    val queue: QueueEditorUiActions = QueueEditorUiActions(),
    val download: () -> Unit = {},
    val artists: List<app.autplay.application.artist.ArtistSummary> = emptyList(),
    val playlists: List<ManualPlaylistUi> = emptyList(),
    val playlistActions: ManualPlaylistActions = ManualPlaylistActions(),
    val openArtist: (String) -> Unit = {},
    val chooseArtists: (() -> Unit)? = null,
    val openFallbackArtist: (() -> Unit)? = null,
    val toggleRoomPlayback: (() -> Unit)? = null,
    val openAlbum: (() -> Unit)? = null,
)

@Composable
internal fun NowPlayingRouteRenderer(
    state: PlaybackPresentationState,
    feedbackEnabled: Boolean,
    preference: PlaybackPreferenceUiState,
    sleepTimerRemainingMinutes: Int?,
    stopAfterCurrentTrackActive: Boolean,
    queueState: QueueEditorUiState,
    actions: NowPlayingRouteActions,
    modifier: Modifier = Modifier,
    downloadState: String? = null,
    swipeTargets: HomeSwipeTargets = HomeSwipeTargets(),
    onPrevious: () -> Unit = actions.previous,
    onNext: () -> Unit = actions.next,
    serverConnection: PlayerServerConnection = PlayerServerConnection.Offline,
    transferId: String? = null,
    onOpenHistory: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
) {
    val network = LocalContext.current.getSystemService(android.net.ConnectivityManager::class.java)
    val online by remember(network) { app.autplay.networkAvailability(network) }
        .collectAsState(initial = network.activeNetwork != null)
    var playlistTrack by rememberSaveable { mutableStateOf<String?>(null) }
    playlistTrack?.let { AddTrackToPlaylistDialog(it, actions.playlists, actions.playlistActions, { playlistTrack = null }) }
    var shareTrack by rememberSaveable { mutableStateOf<String?>(null) }
    shareTrack?.let { ShareTrackDialog(it) { shareTrack = null } }
    val context = LocalContext.current
    val trackId = state.localTrackRefId
    val binding = actions.recoveryBinding
    val recoveryName = if (state.audioMissing && binding != null && trackId != null) {
        TrackAudioRecoveryWork.name(binding, trackId)
    } else null
    val recoveryJobs by remember(context, recoveryName) {
        recoveryName?.let { WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(it) }
            ?: flowOf(emptyList())
    }.collectAsState(initial = emptyList())
    NowPlayingScreen(
        voiceControls = actions.voiceControls,
        state = state,
        onRecoverAudio = if (recoveryName != null && binding != null && trackId != null) ({
            TrackAudioRecoveryWork.enqueue(context, binding, trackId)
        }) else null,
        audioRecoveryFailed = recoveryJobs.any { it.state == WorkInfo.State.FAILED } &&
            recoveryJobs.all { it.state.isFinished } && downloadState == null,
        artists = actions.artists,
        onAddToPlaylist = state.localTrackRefId?.let { { playlistTrack = it } },
        onShareTrack = state.localTrackRefId?.let { { shareTrack = it } },
        onOpenArtist = actions.openArtist,
        onChooseArtists = actions.chooseArtists,
        onOpenFallbackArtist = actions.openFallbackArtist,
        onOpenAlbum = actions.openAlbum,
        onTogglePlayPause = actions.togglePlayPause,
        onToggleRoomPlayback = actions.toggleRoomPlayback,
        onOpenSettings = onOpenSettings,
        onToggleShuffle = actions.toggleShuffle,
        onCycleRepeat = actions.cycleRepeat,
        onPrevious = onPrevious,
        onNext = onNext,
        swipeTargets = swipeTargets,
        onSeekBegin = { target -> actions.seekBegin(state, target) },
        onSeekUpdate = actions.seekUpdate,
        onSeekCommit = actions.seekCommit,
        onSeekCancel = actions.seekCancel,
        onLike = actions.like,
        onDislike = actions.dislike,
        preference = preference,
        onClearPreference = actions.clearPreference,
        feedbackEnabled = feedbackEnabled,
        sleepTimerRemainingMinutes = sleepTimerRemainingMinutes,
        stopAfterCurrentTrackActive = stopAfterCurrentTrackActive,
        onSetSleepTimer = actions.scheduleSleepTimer,
        onStopAfterCurrentTrack = actions.stopAfterCurrentTrack,
        onCancelSleepTimer = actions.cancelSleepTimer,
        onObservingChanged = actions.observingChanged,
        queueState = queueState,
        queueActions = actions.queue,
        onOpenHistory = onOpenHistory,
        onDownload = actions.download,
        downloadState = if (recoveryJobs.any { !it.state.isFinished }) "REQUESTED" else downloadState,
        transferId = transferId,
        serverConnection = if (online) serverConnection else PlayerServerConnection.Offline,
        modifier = modifier,
    )
}
