package app.autplay.ui.player

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Button
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import app.autplay.ui.mistBackground
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.playback.presentation.PlaybackConnectionState
import app.autplay.playback.presentation.PlaybackControlGate
import app.autplay.playback.presentation.canNavigateQueue
import app.autplay.playback.presentation.PlaybackControlLockReason
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.playback.presentation.canTogglePlayPause
import app.autplay.playback.presentation.hasPlayIntent
import app.autplay.playback.presentation.PlaybackStatus
import app.autplay.playback.presentation.PlaybackSourcePresentation
import app.autplay.playback.presentation.RepeatModePresentation
import app.autplay.ui.AutPlayArtwork
import app.autplay.ui.AutPlayArtworkPlaceholder
import app.autplay.ui.trackPreferenceTint
import app.autplay.ui.rememberArtworkPainter
import app.autplay.ui.rememberTrackOrArtistArtworkBitmap
import app.autplay.ui.rememberTrackArtwork
import app.autplay.ui.rememberInterfaceAnimationsEnabled
import app.autplay.ui.PlaybackMotion
import app.autplay.ui.playbackPress
import app.autplay.ui.HomeSwipeTargets
import app.autplay.ui.homeCarouselGestures
import app.autplay.ui.rememberHomeCarouselMotion
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayIconButton
import app.autplay.ui.queue.QueueEditorPanel
import app.autplay.ui.queue.QueueEditorUiActions
import app.autplay.ui.queue.QueueEditorUiState
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.AutPlayStateKind
import app.autplay.ui.AutPlayStateSurface
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.TrackDisplayInfo
import app.autplay.ui.downloads.DownloadProgressRing
import app.autplay.ui.downloads.liveTransferProgress
import app.autplay.ui.downloads.progressPercent
import app.autplay.ui.downloads.pendingDownloadLabel
import app.autplay.ui.downloads.transferredSize

public enum class PlaybackPreferenceUiState {
    Neutral,
    Liked,
    Disliked,
}

@Composable
public fun PlaybackMiniPlayer(
    state: PlaybackPresentationState,
    onOpen: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onObservingChanged: (Boolean) -> Unit,
    liked: Boolean = false,
    likeEnabled: Boolean = false,
    onLike: () -> Unit = {},
    onDismiss: (() -> Unit)? = null,
    onPrevious: (() -> Unit)? = null,
    onNext: (() -> Unit)? = null,
    onOpenAlbum: (() -> Unit)? = null,
    artworkArtist: app.autplay.application.artist.ArtistSummary? = null,
    swipeTargets: HomeSwipeTargets = HomeSwipeTargets(),
) {
    DisposableEffect(Unit) {
        onObservingChanged(true)
        onDispose { onObservingChanged(false) }
    }
    val dismissMotion = rememberPlayerCollapseMotion()
    val animations = rememberInterfaceAnimationsEnabled()
    val trackMotion = rememberMiniPlayerTrackMotion(state, animations)
    val dismiss = onDismiss.takeIf { state.dismissEnabled }
    val miniColors = AutPlayTokens.colors.miniPlayerScheme
    Surface(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth()
            .onSizeChanged { dismissMotion.travel = it.height.toFloat() }
            .miniPlayerTrackSwipes(state, swipeTargets, trackMotion, animations, onPrevious, onNext)
            .playerCollapseGesture(dismiss, dismissMotion, animations)
            .graphicsLayer { translationY = dismissMotion.offset }
            .testTag("persistent-mini-player"),
        color = miniColors.secondaryContainer,
        contentColor = miniColors.onSecondaryContainer,
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MiniPlayerTrackAnimation(
                    motion = trackMotion,
                    track = TrackDisplayInfo(
                        state.mediaId,
                        state.title ?: stringResource(R.string.player_nothing_playing),
                        state.artist ?: stringResource(R.string.player_unknown_artist),
                    ),
                    modifier = Modifier.weight(1f).padding(end = 4.dp),
                ) { displayed, preview ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        val cover = if (preview == null) {
                            rememberArtworkPainter(rememberTrackOrArtistArtworkBitmap(state.localTrackRefId, state.artist, artworkArtist))
                        } else rememberTrackArtwork(preview.trackRefId)
                        val album = onOpenAlbum?.takeIf {
                            preview == null && displayed.id == state.mediaId && !trackMotion.awaitingPlayback
                        }
                        val albumLabel = stringResource(R.string.player_open_track_album)
                        val albumAction = if (album == null) Modifier else Modifier
                            .testTag("mini-player-open-album")
                            .clip(MaterialTheme.shapes.small)
                            .clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = album)
                            .semantics { contentDescription = albumLabel }
                        Box(Modifier.size(48.dp).then(albumAction), contentAlignment = Alignment.Center) {
                            AutPlayArtwork(displayed.title, size = 40.dp, painter = cover)
                        }
                        Column(Modifier.weight(1f)) {
                            MarqueeTrackTitle(
                                displayed.title,
                                animations = animations && preview == null,
                                style = MaterialTheme.typography.titleMedium,
                                color = miniColors.onSecondaryContainer,
                            )
                            Text(
                                displayed.artist,
                                modifier = Modifier.testTag("mini-player-artist"),
                                style = MaterialTheme.typography.bodySmall,
                                color = miniColors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                PreferenceIconButton(
                    if (liked) AutPlayIcon.FavoriteFilled else AutPlayIcon.Favorite,
                    if (liked) R.string.action_liked else R.string.action_like,
                    liked, likeEnabled && !trackMotion.awaitingPlayback, onLike,
                    modifier = Modifier.testTag("mini-player-like"),
                    background = miniColors.secondaryContainer,
                    unselectedTint = miniColors.onSecondaryContainer,
                )
                AutPlayIconButton(
                    icon = if (state.hasPlayIntent) AutPlayIcon.Pause else AutPlayIcon.Play,
                    labelRes = if (state.hasPlayIntent) R.string.action_pause else R.string.action_play,
                    onClick = onTogglePlayPause,
                    enabled = state.canTogglePlayPause,
                )
            }
            PlaybackProgressTrack(state, Modifier.fillMaxWidth().height(2.dp).testTag("mini-player-progress"), miniColors)
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
public fun NowPlayingScreen(
    state: PlaybackPresentationState,
    onTogglePlayPause: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onSeekBegin: (Long) -> Unit,
    onSeekUpdate: (Long) -> Unit,
    onSeekCommit: () -> Unit,
    onLike: () -> Unit,
    onDislike: () -> Unit,
    feedbackEnabled: Boolean,
    onObservingChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    voiceControls: @Composable () -> Unit = {},
    onPrevious: () -> Unit = {},
    onNext: () -> Unit = {},
    preference: PlaybackPreferenceUiState = PlaybackPreferenceUiState.Neutral,
    onClearPreference: () -> Unit = {},
    sleepTimerRemainingMinutes: Int? = null,
    stopAfterCurrentTrackActive: Boolean = false,
    onSetSleepTimer: (Long) -> Unit = {},
    onStopAfterCurrentTrack: () -> Unit = {},
    onCancelSleepTimer: () -> Unit = {},
    queueState: QueueEditorUiState = QueueEditorUiState(),
    queueActions: QueueEditorUiActions = QueueEditorUiActions(),
    onDownload: () -> Unit = {},
    downloadState: String? = null,
    swipeTargets: HomeSwipeTargets = HomeSwipeTargets(),
    artists: List<app.autplay.application.artist.ArtistSummary> = emptyList(),
    onOpenArtist: (String) -> Unit = {},
    onAddToPlaylist: (() -> Unit)? = null,
    onRecoverAudio: (() -> Unit)? = null,
    audioRecoveryFailed: Boolean = false,
    serverConnection: PlayerServerConnection = PlayerServerConnection.Offline,
    onChooseArtists: (() -> Unit)? = null,
    onOpenHistory: (() -> Unit)? = null,
    transferId: String? = null,
    onToggleRoomPlayback: (() -> Unit)? = null,
    onShareTrack: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
    onOpenFallbackArtist: (() -> Unit)? = null,
    onOpenAlbum: (() -> Unit)? = null,
    onSeekCancel: () -> Unit = {},
) {
    DisposableEffect(Unit) {
        onObservingChanged(true)
        onDispose { onObservingChanged(false) }
    }
    val collapse = LocalPlayerCollapse.current
    val mediaId = state.mediaId
    if (mediaId == null) {
        Box(modifier.fillMaxSize()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                val queueContext = state.context
                val kind = when {
                    queueContext == ActiveQueueContext.Loading || state.connection == PlaybackConnectionState.Connecting ->
                        AutPlayStateKind.Loading
                    queueContext == ActiveQueueContext.Absent -> AutPlayStateKind.Empty
                    queueContext is ActiveQueueContext.Loaded && queueContext.queueType != "GUEST_WAVE" &&
                        queueContext.currentEntryId != null && state.connection == PlaybackConnectionState.Connected ->
                        AutPlayStateKind.Loading
                    else -> AutPlayStateKind.PlaybackUnavailable
                }
                AutPlayStateSurface(kind, stringResource(if (kind == AutPlayStateKind.Loading)
                    R.string.player_preparing else R.string.player_nothing_playing))
            }
            PlayerTopBar(collapse, onOpenSettings, Modifier.align(Alignment.TopStart)) { voiceControls() }
        }
        return
    }
    val artwork = rememberTrackOrArtistArtworkBitmap(state.localTrackRefId, state.artist, artists.firstOrNull())
    val artworkPainter = rememberArtworkPainter(artwork)
    val backdrop = rememberArtworkPalette(artwork)
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.background.luminance() < .5f
    val accent by androidx.compose.animation.animateColorAsState(
        backdrop?.let { lerp(it.dominant, scheme.onSurface, if (dark) .62f else .52f) } ?: scheme.primary,
        androidx.compose.animation.core.tween(if (rememberInterfaceAnimationsEnabled()) PlaybackMotion.MistMs else 0),
        label = "player-accent",
    )
    val collapseMotion = rememberPlayerCollapseMotion()
    val animations = rememberInterfaceAnimationsEnabled()
    val contentScroll = rememberScrollState()
    var collapseInputCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var collapseHeaderBounds by remember { mutableStateOf(Rect.Zero) }
    var collapseCoverBounds by remember { mutableStateOf(Rect.Zero) }
    var coverOnScreen by remember { mutableStateOf(Rect.Zero) }
    var viewingArtwork by rememberSaveable { mutableStateOf(false) }
    val artworkProgress = remember { Animatable(0f) }
    val trackSwipe = rememberHomeCarouselMotion(mediaId, state.localTrackRefId)
    val previousAction by rememberUpdatedState(onPrevious)
    val nextAction by rememberUpdatedState(onNext)
    var localArtistPicker by rememberSaveable(mediaId) { mutableStateOf(false) }
    val openArtists: () -> Unit = {
        when (artists.size) {
            0 -> onOpenFallbackArtist?.invoke() ?: Unit
            1 -> onOpenArtist(artists.single().key.artistId.value)
            else -> if (onChooseArtists == null) localArtistPicker = true else onChooseArtists()
        }
    }
    val collapseTargetTop = LocalPlayerCollapseTargetTop.current
    var sheet by rememberSaveable { mutableStateOf<PlayerSheet?>(null) }
    val trackSwipeEnabled = state.canNavigateQueue && !viewingArtwork && sheet == null && !localArtistPicker
    LaunchedEffect(trackSwipe, trackSwipeEnabled, swipeTargets, animations) {
        if (!trackSwipeEnabled || trackSwipe.frozenTargets?.let { it != swipeTargets } == true) trackSwipe.cancel(animations)
    }
    val queueOpen = sheet == PlayerSheet.Queue
    if (queueOpen || sheet == PlayerSheet.Timer) {
        ModalBottomSheet(
            onDismissRequest = { sheet = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = AutPlayTokens.colors.raisedSurface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 0.dp,
        ) {
            if (queueOpen) {
                Column(Modifier.fillMaxWidth().mistBackground(backdrop).padding(20.dp)) {
                    if (onOpenHistory != null) androidx.compose.material3.TextButton(onClick = { sheet = null; onOpenHistory() }) {
                        Text(stringResource(R.string.nav_history))
                    }
                    if (artists.size > 1) androidx.compose.material3.TextButton(
                        onClick = openArtists, modifier = Modifier.testTag("queue-open-artists"),
                    ) { Text(stringResource(R.string.catalog_current_track_artists)) }
                    QueueEditorPanel(queueState, queueActions)
                }
            } else {
                SleepTimerSheet(
                    remainingMinutes = sleepTimerRemainingMinutes,
                    stopAfterCurrentTrackActive = stopAfterCurrentTrackActive,
                    onSelectMinutes = { minutes ->
                        onSetSleepTimer(minutes * 60_000L)
                        sheet = null
                    },
                    onStopAfterCurrentTrack = {
                        onStopAfterCurrentTrack()
                        sheet = null
                    },
                    onCancel = {
                        onCancelSleepTimer()
                        sheet = null
                    },
                )
            }
        }
    }
    Box(
        modifier.fillMaxSize()
            .onGloballyPositioned { collapseInputCoordinates = it }
            .playerCollapseGesture(collapse, collapseMotion, animations, PointerEventPass.Initial) { position ->
                val rootPosition = collapseInputCoordinates?.takeIf { it.isAttached }?.localToRoot(position)
                contentScroll.value == 0 && rootPosition != null &&
                    (collapseHeaderBounds.contains(rootPosition) || collapseCoverBounds.contains(rootPosition))
            },
    ) {
        BoxWithConstraints(
            Modifier.fillMaxSize()
                .graphicsLayer { translationY = collapseMotion.offset }
                .mistBackground(backdrop, prominent = true)
                .testTag("now-playing-panel"),
        ) {
            val density = LocalDensity.current
            val coverWidth = minOf(maxWidth * 0.77f, 440.dp)
            val rowGap = ((maxHeight - 660.dp) * .10f).coerceIn(0.dp, 24.dp)
            val collapseTravel = with(density) {
                (collapseTargetTop ?: (maxHeight - 88.dp)).coerceIn(0.dp, maxHeight).toPx()
            }
            SideEffect { collapseMotion.travel = collapseTravel }
            Column(Modifier.fillMaxSize()) {
                PlayerTopBar(
                    onCollapse = collapse?.let { action -> { collapseMotion.collapse(animations, action) } },
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier
                        .onGloballyPositioned { collapseHeaderBounds = it.boundsInRoot() },
                ) {
                    voiceControls()
                    IconButton(onClick = { sheet = PlayerSheet.Queue }, modifier = Modifier.testTag("player-open-queue")) {
                        AutPlayPlatformIcon(AutPlayIcon.Playlist, stringResource(R.string.queue_editor_title))
                    }
                }
                // The artwork, metadata and buttons share track gestures. The seek bar owns its drags.
                val trackGestures = Modifier.homeCarouselGestures(
                    motion = trackSwipe, enabled = trackSwipeEnabled, targets = swipeTargets,
                    animations = animations, onPrevious = { previousAction() }, onNext = { nextAction() },
                )
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterVertically),
                ) {
                    PlayerBody(
                        modifier = Modifier.weight(1f),
                        scroll = contentScroll,
                        artworkModifier = trackGestures,
                        artwork = {
                            NowPlayingArtworkCarousel(
                                title = state.title ?: stringResource(R.string.player_nothing_playing),
                                painter = artworkPainter,
                                targets = swipeTargets,
                                motion = trackSwipe,
                                animations = animations,
                                onOpen = { viewingArtwork = true },
                                modifier = Modifier.widthIn(max = coverWidth).onGloballyPositioned {
                                    collapseCoverBounds = it.boundsInRoot()
                                    val frame = Rect(it.positionOnScreen(), it.size.toSize())
                                    val ratio = artworkPainter.artworkAspectRatio()
                                    val width = minOf(frame.width, frame.height * ratio)
                                    val half = Offset(width / 2, width / ratio / 2)
                                    coverOnScreen = Rect(frame.center - half, frame.center + half)
                                }.graphicsLayer {
                                    // The dialog has its own layout pass. Keep the source until the image moves.
                                    alpha = if (animations && artworkProgress.value > 0f) 0f else 1f
                                }.testTag("player-cover"),
                            )
                        },
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PlaybackTrackMetadata(
                                title = state.title ?: stringResource(R.string.player_nothing_playing),
                                artist = state.artist,
                                artists = artists,
                                testTagPrefix = "player",
                                onOpenArtists = openArtists.takeIf { artists.isNotEmpty() || onOpenFallbackArtist != null },
                                trackId = state.localTrackRefId,
                                onOpenTitle = onOpenAlbum,
                                modifier = trackGestures,
                                actions = if (onShareTrack == null && onAddToPlaylist == null) null else ({
                                    Row {
                                        if (onShareTrack != null) {
                                            IconButton(onClick = onShareTrack, modifier = Modifier.testTag("player-share-track")) {
                                                Icon(painterResource(R.drawable.ic_autplay_share), stringResource(R.string.track_share))
                                            }
                                        }
                                        if (onAddToPlaylist != null) {
                                            IconButton(onClick = onAddToPlaylist, modifier = Modifier.testTag("player-add-to-playlist")) {
                                                Icon(painterResource(R.drawable.ic_autplay_add), stringResource(R.string.playlist_add_selected))
                                            }
                                        }
                                    }
                                }),
                            )
                            val message = directControlMessage(state)
                            val inlineBuffering = message == R.string.player_buffering && !state.isLive &&
                                (state.durationMs ?: 0) > 0
                            PlaybackTimeline(state, onSeekBegin, onSeekUpdate, accent, onSeekCancel, inlineBuffering) {
                                onSeekCommit()
                            }
                            if (message != null && !inlineBuffering) {
                                Text(stringResource(message), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    color = AutPlayTokens.colors.mutedText, textAlign = TextAlign.Center)
                            }
                            if (onToggleRoomPlayback == null) app.autplay.ui.playlist.MomentButton(state)
                            if (state.audioMissing && onRecoverAudio != null) {
                                val pending = pendingDownloadLabel(downloadState)
                                OutlinedButton(
                                    onClick = onRecoverAudio,
                                    enabled = pending == null && downloadState != "COMPLETED",
                                    modifier = Modifier.testTag("player-recover-audio"),
                                ) {
                                    Text(stringResource(when {
                                        pending != null -> pending
                                        downloadState == "COMPLETED" -> R.string.music_saved_offline
                                        downloadState == "FAILED" -> R.string.download_retry_inline
                                        else -> R.string.music_download_track
                                    }))
                                }
                                if (audioRecoveryFailed) {
                                    Text(stringResource(R.string.player_audio_recovery_failed), textAlign = TextAlign.Center)
                                }
                            }
                        }
                    }
                    PlayerTransportControls(state, swipeTargets, onPrevious, onNext, onTogglePlayPause,
                        preference, feedbackEnabled && !trackSwipe.busy, onLike, onDislike, onClearPreference, onToggleRoomPlayback,
                        accent = accent, modifier = trackGestures)
                    PlayerSecondaryControls(state, serverConnection, downloadState, transferId, onDownload, onToggleShuffle, onCycleRepeat,
                        sleepTimerRemainingMinutes, stopAfterCurrentTrackActive, onTimer = { sheet = PlayerSheet.Timer },
                        modifier = trackGestures)
                }
            }
        }
    }
    if (viewingArtwork) {
        FullscreenPlayerArtwork(
            title = state.title ?: stringResource(R.string.player_nothing_playing),
            painter = artworkPainter,
            coverOnScreen = coverOnScreen,
            animations = animations,
            progress = artworkProgress,
            onClosed = { viewingArtwork = false },
        )
    }
    if (localArtistPicker && onChooseArtists == null && artists.size > 1) {
        PlayerArtistPicker(artists, { localArtistPicker = false }, state.localTrackRefId) {
            localArtistPicker = false
            onOpenArtist(it)
        }
    }
}

@Composable
private fun PlayerTopBar(
    onCollapse: (() -> Unit)?,
    onOpenSettings: (() -> Unit)?,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("player-collapse-header"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { onCollapse?.invoke() }, enabled = onCollapse != null) {
            Icon(painterResource(R.drawable.ic_autplay_expand), stringResource(R.string.player_collapse))
        }
        Text(
            stringResource(R.string.nav_now_playing), Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        actions()
        if (onOpenSettings != null) {
            AutPlayIconButton(AutPlayIcon.Settings, R.string.action_open_profile_settings, onOpenSettings)
        }
    }
}

private enum class PlayerSheet {
    Queue, Timer,
    // Older releases saved this enum value in the activity state.
    Recommendations,
}

@Composable
private fun PlayerBody(
    modifier: Modifier,
    scroll: ScrollState,
    artworkModifier: Modifier,
    artwork: @Composable () -> Unit,
    details: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val viewportHeight = constraints.maxHeight
        // Measure the text and timeline first so font size and optional actions determine the space for art.
        Layout(
            modifier = Modifier.fillMaxWidth().testTag("now-playing-scroll").verticalScroll(scroll),
            content = {
                Box(artworkModifier.fillMaxWidth(), contentAlignment = Alignment.Center) { artwork() }
                details()
            },
        ) { (art, info), bounds ->
            val controls = info.measure(bounds.copy(minHeight = 0))
            val maxCoverHeight = (viewportHeight - controls.height).coerceAtLeast(48.dp.roundToPx())
            val cover = art.measure(bounds.copy(minHeight = 0, maxHeight = maxCoverHeight))
            val slack = (viewportHeight - cover.height - controls.height).coerceAtLeast(0)
            layout(bounds.maxWidth, cover.height + controls.height + slack) {
                cover.placeRelative(0, slack / 2)
                controls.placeRelative(0, slack / 2 + cover.height)
            }
        }
    }
}

/** Uses the existing artwork provider and placeholder, with a full-image player presentation. */
@Composable
internal fun PlayerArtwork(
    title: String,
    painter: Painter?,
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = MaterialTheme.shapes.small,
) {
    Box(
        modifier.fillMaxWidth().aspectRatio(painter.artworkAspectRatio()).clip(shape)
            .semantics { contentDescription = title },
        contentAlignment = Alignment.Center,
    ) {
        if (painter != null) {
            Image(painter, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        } else {
            AutPlayArtworkPlaceholder(title, Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun PlayerTransportControls(
    state: PlaybackPresentationState,
    swipeTargets: HomeSwipeTargets,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onTogglePlayPause: () -> Unit,
    preference: PlaybackPreferenceUiState,
    feedbackEnabled: Boolean,
    onLike: () -> Unit,
    onDislike: () -> Unit,
    onClearPreference: () -> Unit,
    onToggleRoomPlayback: (() -> Unit)?,
    accent: Color,
    modifier: Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 28.dp).testTag("player-transport-controls"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val disliked = preference == PlaybackPreferenceUiState.Disliked
        PreferenceIconButton(if (disliked) AutPlayIcon.HeartOffFilled else AutPlayIcon.HeartOff,
            R.string.action_dislike, disliked, feedbackEnabled,
            if (disliked) onClearPreference else onDislike)
        AutPlayIconButton(AutPlayIcon.Previous, R.string.action_previous, onPrevious,
            enabled = (swipeTargets.previous != null || state.previousMediaId != null) && state.canNavigateQueue)
        val pause = if (onToggleRoomPlayback != null) state.isPlaying else state.hasPlayIntent
        PrimaryTransportButton(
            accent = accent,
            icon = if (pause) AutPlayIcon.Pause else AutPlayIcon.Play,
            labelRes = if (pause) R.string.action_pause else R.string.action_play,
            onClick = onToggleRoomPlayback ?: onTogglePlayPause,
            enabled = onToggleRoomPlayback != null || state.canTogglePlayPause,
        )
        AutPlayIconButton(AutPlayIcon.Next, R.string.action_next, onNext,
            enabled = (swipeTargets.next != null || state.nextMediaId != null || state.canContinueWave) && state.canNavigateQueue)
        val liked = preference == PlaybackPreferenceUiState.Liked
        PreferenceIconButton(if (liked) AutPlayIcon.FavoriteFilled else AutPlayIcon.Favorite,
            R.string.action_like, liked, feedbackEnabled, if (liked) onClearPreference else onLike)
    }
}

@Composable
private fun PlayerSecondaryControls(
    state: PlaybackPresentationState,
    serverConnection: PlayerServerConnection,
    downloadState: String?,
    transferId: String?,
    onDownload: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    remainingMinutes: Int?,
    stopAfterTrack: Boolean,
    onTimer: () -> Unit,
    modifier: Modifier,
) {
    Row(modifier.fillMaxWidth().padding(start = 28.dp, end = 28.dp, bottom = 28.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        PlayerModeButton(
            icon = AutPlayIcon.Repeat,
            label = stringResource(if (state.repeatOnce) R.string.player_repeat_once else repeatLabel(state.repeatMode)),
            stateLabel = stringResource(if (state.repeatOnce) R.string.player_repeat_once else repeatLabel(state.repeatMode)),
            active = state.repeatMode != RepeatModePresentation.Off,
            enabled = state.repeatEnabled,
            onClick = onCycleRepeat,
            tag = "player-repeat",
            one = state.repeatOnce,
        )
        if (!state.audioMissing && serverConnection != PlayerServerConnection.Offline) {
            val saved = downloadState == "COMPLETED" || state.source == PlaybackSourcePresentation.Download
            val pendingLabel = pendingDownloadLabel(downloadState)
            val pending = pendingLabel != null
            val transfer = if (pending && !saved) liveTransferProgress(transferId) else null
            val description = stringResource(when {
                saved -> R.string.music_saved_offline
                pendingLabel != null -> pendingLabel
                downloadState == "FAILED" -> R.string.download_retry_inline
                else -> R.string.music_download_track
            })
            val progressLabel = transfer?.let { it.fraction?.let { fraction -> progressPercent(fraction) } ?: transferredSize(it) }
            PlayerModeButton(if (saved) AutPlayIcon.Downloaded else AutPlayIcon.Download, description,
                listOfNotNull(description, progressLabel).joinToString(" · "),
                active = saved || pending, enabled = serverConnection == PlayerServerConnection.Connected &&
                    !saved && !pending && state.source == PlaybackSourcePresentation.Vault,
                onClick = onDownload, tag = "player-download-track", iconContent = if (pending && !saved) ({
                    DownloadProgressRing(transfer?.fraction, Modifier.size(42.dp),
                        running = downloadState == "DOWNLOADING", paused = downloadState == "PAUSED")
                }) else null)
        } else if (!state.audioMissing) {
            PlayerModeButton(AutPlayIcon.Shuffle, stringResource(R.string.player_shuffle),
                stringResource(if (state.shuffleModeEnabled) R.string.player_surface_shuffle_on else R.string.player_surface_shuffle_off),
                state.shuffleModeEnabled, state.shuffleEnabled, onToggleShuffle, "player-shuffle")
        }
        val timerLabel = stringResource(R.string.player_sleep_timer)
        val timerState = when {
            stopAfterTrack -> stringResource(R.string.player_sleep_timer_after_track_active)
            remainingMinutes != null -> pluralStringResource(R.plurals.player_sleep_timer_active, remainingMinutes, remainingMinutes)
            else -> timerLabel
        }
        PlayerModeButton(AutPlayIcon.Timer, timerLabel, timerState, remainingMinutes != null || stopAfterTrack,
            state.controls is PlaybackControlGate.Allowed, onTimer, "player-sleep-timer")
    }
}

@Composable
private fun PlayerModeButton(
    icon: AutPlayIcon,
    label: String,
    stateLabel: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    tag: String,
    one: Boolean = false,
    iconContent: (@Composable () -> Unit)? = null,
) {
    val tint = when {
        active -> MaterialTheme.colorScheme.onPrimaryContainer
        !enabled -> AutPlayTokens.colors.mutedText.copy(alpha = 0.38f)
        else -> AutPlayTokens.colors.mutedText
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        border = if (active) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 0.75f else 0.25f)) else null,
    ) {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.size(AutPlayTokens.dimensions.minimumTouchTarget).testTag(tag).semantics {
                contentDescription = label
                stateDescription = stateLabel
                selected = active
            },
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (iconContent != null) iconContent() else AutPlayPlatformIcon(icon, null, Modifier.size(22.dp), tint = tint)
                if (one) Text("1", Modifier.background(MaterialTheme.colorScheme.primaryContainer),
                    style = MaterialTheme.typography.labelSmall, color = tint)
            }
        }
    }
}

@Composable
private fun PreferenceIconButton(
    icon: AutPlayIcon,
    @androidx.annotation.StringRes labelRes: Int,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    background: Color = MaterialTheme.colorScheme.background,
    unselectedTint: Color = MaterialTheme.colorScheme.onSurface,
) {
    AutPlayIconButton(
        icon = icon,
        labelRes = labelRes,
        onClick = onClick,
        modifier = modifier.semantics { this.selected = selected },
        enabled = enabled,
        tint = if (selected) trackPreferenceTint(background) else unselectedTint,
    )
}

@Composable
private fun SleepTimerSheet(
    remainingMinutes: Int?,
    stopAfterCurrentTrackActive: Boolean,
    onSelectMinutes: (Long) -> Unit,
    onStopAfterCurrentTrack: () -> Unit,
    onCancel: () -> Unit,
) {
    var selectedMinutes by rememberSaveable { mutableIntStateOf(remainingMinutes?.coerceIn(1, 60) ?: 30) }
    var endAfterCurrentTrack by rememberSaveable { mutableStateOf(stopAfterCurrentTrackActive) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.player_sleep_timer),
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                stringResource(R.string.player_sleep_timer_after_track),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
            )
            Switch(
                checked = endAfterCurrentTrack,
                onCheckedChange = { endAfterCurrentTrack = it },
                modifier = Modifier.testTag("sleep-timer-after-track"),
            )
        }
        SleepTimerDial(
            selectedMinutes = selectedMinutes,
            onMinutesChanged = { selectedMinutes = it },
            accessibilityLabel = stringResource(R.string.player_sleep_timer_dial_description),
            enabled = !endAfterCurrentTrack,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                if (endAfterCurrentTrack) onStopAfterCurrentTrack() else onSelectMinutes(selectedMinutes.toLong())
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("sleep-timer-confirm"),
        ) {
            Text(stringResource(R.string.player_sleep_timer_set))
        }
        if (remainingMinutes != null || stopAfterCurrentTrackActive) {
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.player_sleep_timer_cancel))
            }
        }
    }
}

@Composable
private fun PrimaryTransportButton(
    accent: Color,
    icon: AutPlayIcon,
    @androidx.annotation.StringRes labelRes: Int,
    onClick: () -> Unit,
    enabled: Boolean,
) {
    val label = stringResource(labelRes)
    val press = remember { MutableInteractionSource() }
    IconButton(
        interactionSource = press,
        onClick = onClick, enabled = enabled,
        modifier = Modifier.size(64.dp).semantics { contentDescription = label },
    ) {
        Surface(shape = CircleShape, color = accent,
            contentColor = MaterialTheme.colorScheme.background, shadowElevation = 6.dp) {
            Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                AutPlayPlatformIcon(icon = icon, contentDescription = null, modifier = Modifier.size(26.dp).playbackPress(press))
            }
        }
    }
}

@Composable
private fun PlaybackProgressTrack(
    state: PlaybackPresentationState,
    modifier: Modifier,
    colors: ColorScheme,
) {
    val duration = state.durationMs?.takeIf { it > 0 && !state.isLive }
    Canvas(modifier) {
        val height = size.height
        val radius = CornerRadius(height / 2f)
        val rtl = layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl
        fun segment(color: Color, fraction: Float) {
            val width = size.width * fraction
            drawRoundRect(color, Offset(if (rtl) size.width - width else 0f, 0f),
                androidx.compose.ui.geometry.Size(width, height), radius)
        }
        segment(colors.surfaceVariant, 1f)
        if (duration == null) return@Canvas
        val played = (state.seekPreviewPositionMs ?: state.positionMs).coerceIn(0, duration).toFloat() / duration
        if (state.source == PlaybackSourcePresentation.Vault) {
            val buffered = state.bufferedPositionMs.coerceIn(0, duration).toFloat() / duration
            if (buffered > played) segment(lerp(colors.surfaceVariant, colors.primary, .35f), buffered)
        }
        segment(colors.primary, played)
    }
}

private fun directControlMessage(state: PlaybackPresentationState): Int? {
    val reason = (state.controls as? PlaybackControlGate.Locked)?.reason
    return when {
        reason == PlaybackControlLockReason.WAVE_QUEUE -> R.string.player_timeline_locked_wave
        state.vaultNetworkUnavailable -> R.string.player_vault_network_unavailable
        state.audioMissing -> R.string.player_audio_missing
        reason == PlaybackControlLockReason.SOURCE_UNAVAILABLE -> R.string.player_source_unavailable
        reason in setOf(
            PlaybackControlLockReason.CONTEXT_LOADING,
            PlaybackControlLockReason.CONTEXT_UNAVAILABLE,
            PlaybackControlLockReason.QUEUE_MEDIA_MISMATCH,
        ) -> R.string.player_timeline_recovering
        reason != null -> R.string.player_controls_unavailable
        state.playbackStatus == PlaybackStatus.Buffering -> R.string.player_buffering
        else -> null
    }
}

private fun repeatLabel(mode: RepeatModePresentation): Int = when (mode) {
    RepeatModePresentation.Off -> R.string.player_repeat_off
    RepeatModePresentation.One -> R.string.player_repeat_one
    RepeatModePresentation.All -> R.string.player_repeat_all
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerArtistPicker(
    artists: List<app.autplay.application.artist.ArtistSummary>,
    onDismiss: () -> Unit,
    trackId: String?,
    onSelect: (String) -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = AutPlayTokens.colors.raisedSurface,
        modifier = Modifier.testTag("player-artist-picker"),
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Text(stringResource(R.string.library_section_artists), style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() })
            artists.forEach { artist ->
                val id = artist.key.artistId.value
                Row(
                    Modifier.fillMaxWidth().testTag("player-artist-$id")
                        .clickable(role = androidx.compose.ui.semantics.Role.Button,
                            onClickLabel = stringResource(R.string.detail_open_artist)) { onSelect(id) }.padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ArtistCreditAvatar(artist, Modifier.testTag("player-artist-avatar-$id").clearAndSetSemantics {}, trackId)
                    Column {
                        Text(artist.name)
                        artist.disambiguation?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
    }
}
