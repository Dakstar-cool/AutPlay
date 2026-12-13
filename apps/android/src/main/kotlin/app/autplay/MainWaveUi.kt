package app.autplay

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.Alignment
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.search.VaultSearchProjector
import app.autplay.application.search.VaultSearchResult
import app.autplay.application.server.InternetMusicSearch
import app.autplay.application.sync.ClientEventBinding
import app.autplay.ui.AutPlayArtwork
import app.autplay.ui.rememberTrackArtwork
import app.autplay.ui.observeInternetMusicWork
import app.autplay.work.InternetMusicWork
import androidx.work.WorkInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.autplay.application.guestroom.GUEST_DOCUMENT_MIME_TYPE
import app.autplay.application.guestroom.GuestRoomDocumentCodec
import app.autplay.application.library.CoreLibraryEntrySummary
import app.autplay.application.wave.WaveCoordinator
import app.autplay.application.social.FriendshipStatus
import app.autplay.application.social.RoomInvitationStatus
import app.autplay.application.social.SocialRuntimeState
import app.autplay.ui.social.SocialActions
import app.autplay.ui.social.socialErrorText
import app.autplay.application.wave.WaveUiState
import app.autplay.data.settings.NonSecretSettings
import app.autplay.domain.wave.WaveRuntimeState
import app.autplay.playback.presentation.WavePlaybackCommandOutcome
import app.autplay.ui.AutPlayDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

internal data class WaveRoomActions(
    val create: (List<String>) -> Unit = {},
    val join: (String) -> Unit = {},
    val shareCode: () -> Unit = {},
    val inviteGuest: () -> Unit = {},
    val addTrack: (String) -> Unit = {},
    val findVaultTracks: (suspend (String) -> List<VaultSearchResult>)? = null,
    val findInternetTracks: (suspend (String) -> InternetMusicSearch)? = null,
    val addVaultTrack: (VaultSearchResult) -> Unit = {},
    val addInternetTrack: (String, String) -> Unit = { _, _ -> },
    val start: () -> Unit = {},
    val pause: () -> Unit = {},
    val next: () -> Unit = {},
    val refresh: () -> Unit = {},
    val leave: () -> Unit = {},
    val close: () -> Unit = {},
    val disconnect: () -> Unit = {},
    val openProfile: () -> Unit = {},
)

@Composable
internal fun WaveFrontendScreen(
    coordinator: WaveCoordinator?,
    isProfileBound: Boolean,
    localTrackRefId: String?,
    resolveServerRecordingId: suspend (String) -> String?,
    onStartPlayback: suspend () -> WavePlaybackCommandOutcome,
    onPausePlayback: suspend () -> WavePlaybackCommandOutcome,
    onError: (String) -> Unit,
    settings: NonSecretSettings,
    roomPhotos: WaveRoomPhotosState? = null,
    libraryEntries: List<CoreLibraryEntrySummary> = emptyList(),
    onOpenProfile: () -> Unit = {},
    social: SocialRuntimeState? = null,
    socialActions: SocialActions = SocialActions(),
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val state by (coordinator?.uiState ?: flowOf(WaveUiState())).collectAsState(WaveUiState())
    var pending by remember(coordinator) { mutableStateOf(false) }
    var message by remember(coordinator, state.roomId) { mutableStateOf<Int?>(null) }
    val shareTitle = stringResource(R.string.wave_share_title)
    val shareText = state.roomCode?.let { stringResource(R.string.wave_share_text, it) }
    val guestShareTitle = stringResource(R.string.guest_share_title)
    val profile = settings.activeServerProfileId
    val owner = if (profile != null && settings.activeUserId != null && settings.deviceId != null) {
        ClientEventBinding(settings.activeUserId, settings.deviceId, profile)
    } else null
    fun launchAction(errorCode: String, operation: suspend () -> Unit) {
        if (pending) return
        pending = true
        message = null
        scope.launch {
            try { operation() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                message = when (error) {
                    is app.autplay.application.wave.WaveJoinDeniedException -> R.string.wave_join_denied
                    is app.autplay.application.wave.WaveRoomUnavailableException -> R.string.wave_join_expired
                    is app.autplay.application.wave.WaveRoomConflictException ->
                        if (errorCode == "WAVE_JOIN_UNAVAILABLE") R.string.wave_join_full else R.string.wave_room_retry_state
                    is app.autplay.data.security.SessionRequiredException, is SecurityException -> R.string.wave_reconnect_account
                    is java.io.IOException -> R.string.wave_room_retry_connection
                    else -> R.string.wave_room_action_failed
                }
                onError(errorCode)
            }
            finally { pending = false }
        }
    }
    WaveRoomScreen(
        state = state,
        available = isProfileBound && coordinator != null,
        pending = pending,
        message = message,
        libraryEntries = libraryEntries,
        selectedTrackRefId = localTrackRefId,
        guestInvitesAvailable = settings.serverBaseUrl != null && settings.m5Binding != null,
        social = social,
        socialActions = socialActions,
        participantPhotos = { roomPhotos?.let { WaveRoomPhotoPanel(it) } },
        roomAvatar = {
            app.autplay.ui.settings.RoomProfileAvatar(settings, Modifier.size(36.dp).testTag("room-self-avatar"))
        },
        actions = WaveRoomActions(
            create = { ids ->
                launchAction("WAVE_CREATE_UNAVAILABLE") {
                    val initial = owner?.let { active ->
                        try {
                            withTimeoutOrNull(4_000) {
                                AutPlayRuntime.serverFeatures(context, active)
                                    .startWave(PersonalWaveSession.start("GENERAL")).items.map { it.recordingId }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                    }.orEmpty()
                    checkNotNull(coordinator).create(ids, shareByCode = ids.isEmpty(), initialRecordings = initial)
                }
            },
            join = { code -> launchAction("WAVE_JOIN_UNAVAILABLE") { checkNotNull(coordinator).joinByCode(code) } },
            shareCode = {
                launchAction("WAVE_SHARE_UNAVAILABLE") {
                    val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shareText)
                    context.startActivity(Intent.createChooser(share, shareTitle))
                }
            },
            inviteGuest = {
                launchAction("GUEST_INVITATION_UNAVAILABLE") {
                    val document = checkNotNull(coordinator).issueGuestDocument().use { receipt ->
                        val binding = checkNotNull(settings.m5Binding)
                        GuestRoomDocumentCodec.encode(receipt, checkNotNull(settings.serverBaseUrl), binding.serverInstanceId, binding.identityEpoch)
                    }
                    val share = Intent(Intent.ACTION_SEND).setType(GUEST_DOCUMENT_MIME_TYPE).putExtra(Intent.EXTRA_TEXT, document)
                    context.startActivity(Intent.createChooser(share, guestShareTitle))
                }
            },
            addTrack = { id -> coordinator?.requestTrack { resolveServerRecordingId(id) } },
            findVaultTracks = owner?.let { active ->
                { query ->
                    val server = AutPlayRuntime.serverFeatures(context, active)
                    val matches = server.searchLibrary(query, 25, LibrarySearchKind.Track, includeCatalog = true)
                    VaultSearchProjector(AutPlayRuntime.database(context)).project(active.serverProfileId.value, matches)
                        .filter { it.playable && it.recordingId != null }
                }
            },
            findInternetTracks = owner?.let { active ->
                { query -> AutPlayRuntime.serverFeatures(context, active).searchInternetMusic(query, UUID.randomUUID().toString()) }
            },
            addVaultTrack = { result -> coordinator?.requestTrack { result.recordingId } },
            addInternetTrack = { search, candidate ->
                if (owner != null) coordinator?.requestTrack {
                    val profileId = owner.serverProfileId.value
                    InternetMusicWork.enqueue(context, profileId, search, candidate, download = false)
                    val status = observeInternetMusicWork(context, profileId, search, candidate).first {
                        it.localTrackId != null || (it.states.isNotEmpty() && it.states.all(WorkInfo.State::isFinished))
                    }
                    status.localTrackId?.let { resolveServerRecordingId(it) }
                }
            },
            start = {
                launchAction("WAVE_START_UNAVAILABLE") {
                    message = when (onStartPlayback()) {
                        WavePlaybackCommandOutcome.Started -> R.string.wave_start_scheduled
                        WavePlaybackCommandOutcome.WaitingForReadyDevices -> {
                            val current = coordinator?.uiState?.value
                            val track = current?.queue?.firstOrNull { it.queueEntryId == current.currentQueueEntryId }
                            if (track?.checked == true && !track.available) R.string.wave_room_retry_track
                            else R.string.wave_waiting_devices
                        }
                        else -> R.string.wave_room_retry_state
                    }
                }
            },
            pause = {
                launchAction("WAVE_PAUSE_UNAVAILABLE") {
                    message = if (onPausePlayback() == WavePlaybackCommandOutcome.Paused) R.string.wave_room_paused else R.string.wave_room_action_failed
                }
            },
            next = { launchAction("WAVE_SKIP_UNAVAILABLE") { checkNotNull(coordinator).prepareNextQueued(); message = R.string.wave_room_next_prepared } },
            refresh = { state.roomId?.let { id -> launchAction("WAVE_REFRESH_UNAVAILABLE") { checkNotNull(coordinator).join(id) } } },
            disconnect = { launchAction("WAVE_LEAVE_UNAVAILABLE") { checkNotNull(coordinator).disconnectLocally() } },
            leave = { launchAction("WAVE_LEAVE_UNAVAILABLE") { checkNotNull(coordinator).leave() } },
            close = { launchAction("WAVE_CLOSE_UNAVAILABLE") { checkNotNull(coordinator).closeRoom() } },
            openProfile = onOpenProfile,
        ),
        hostTransfer = {
            WaveHostTransferControls(state, {
                pending = true
                try { checkNotNull(coordinator).transferHost(it.deviceId) }
                finally { pending = false }
            }, onError, enabled = !pending)
        },
    )
}

@Composable
internal fun WaveRoomScreen(
    state: WaveUiState,
    available: Boolean,
    pending: Boolean = false,
    message: Int? = null,
    libraryEntries: List<CoreLibraryEntrySummary> = emptyList(),
    selectedTrackRefId: String? = null,
    guestInvitesAvailable: Boolean = false,
    actions: WaveRoomActions = WaveRoomActions(),
    hostTransfer: @Composable () -> Unit = {},
    social: SocialRuntimeState? = null,
    socialActions: SocialActions = SocialActions(),
    roomAvatar: @Composable () -> Unit = {},
    participantPhotos: @Composable () -> Unit = {},
) {
    var inviteIds by remember { mutableStateOf("") }
    var showAccountCodes by remember(state.roomId) { mutableStateOf(false) }
    var showFriends by remember(state.roomId) { mutableStateOf(false) }
    var confirmDisconnect by remember(state.roomId) { mutableStateOf(false) }
    var roomCode by remember { mutableStateOf("") }
    var chooseTrack by remember(state.roomId) { mutableStateOf(false) }
    var confirmClose by remember(state.roomId) { mutableStateOf(false) }
    val ids = parseWaveInviteIds(inviteIds)
    Column(Modifier.fillMaxWidth().testTag("wave-room-screen"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (!available) {
            WaveRoomCard {
                Text(stringResource(R.string.wave_requires_server))
                Button(onClick = actions.openProfile, modifier = Modifier.fillMaxWidth().testTag("wave-connect")) {
                    Text(stringResource(R.string.wave_room_connect))
                }
            }
        } else if (state.roomId == null) {
            if (state.state == WaveRuntimeState.CLOSED) Text(stringResource(R.string.wave_state_closed))
            if (social != null) {
                TextButton(
                    onClick = socialActions.refreshInvitations,
                    enabled = !pending && !social.loading,
                    modifier = Modifier.testTag("wave-refresh-invitations"),
                ) { Text(stringResource(R.string.wave_refresh_invitations)) }
            }
            val invitations = social?.snapshot?.receivedInvitations.orEmpty()
                .filter { it.status == RoomInvitationStatus.PENDING }
            if (invitations.isNotEmpty()) WaveRoomCard {
                Text(stringResource(R.string.wave_pending_invites), style = MaterialTheme.typography.titleLarge)
                invitations.forEach { invite ->
                    Button(onClick = { socialActions.acceptInvitation(invite.invitationId) },
                        enabled = !pending && social?.loading != true,
                        modifier = Modifier.fillMaxWidth().testTag("wave-accept-${invite.invitationId}")) {
                        Text(stringResource(R.string.social_join))
                    }
                }
            }
            WaveRoomCard {
                Text(stringResource(R.string.wave_intro), style = MaterialTheme.typography.bodyLarge)
                TextButton(onClick = { showAccountCodes = !showAccountCodes }) {
                    Text(stringResource(if (showAccountCodes) R.string.wave_hide_account_codes else R.string.wave_show_account_codes))
                }
                if (showAccountCodes) OutlinedTextField(
                    value = inviteIds, onValueChange = { inviteIds = it.take(300) },
                    label = { Text(stringResource(R.string.wave_invite_codes)) },
                    supportingText = { Text(stringResource(R.string.wave_room_invite_help)) },
                    isError = ids == null, enabled = !pending,
                    modifier = Modifier.fillMaxWidth().testTag("wave-invite-ids"),
                )
                Button(
                    onClick = { ids?.let(actions.create) }, enabled = !pending && ids != null,
                    modifier = Modifier.fillMaxWidth().testTag("wave-create"),
                ) { Text(stringResource(R.string.wave_create_room)) }
            }
            WaveRoomCard {
                OutlinedTextField(
                    value = roomCode, onValueChange = { roomCode = normalizeWaveRoomCode(it) },
                    label = { Text(stringResource(R.string.wave_room_code_label)) }, singleLine = true,
                    enabled = !pending, modifier = Modifier.fillMaxWidth().testTag("wave-code-input"),
                )
                Button(onClick = { actions.join(roomCode) }, enabled = !pending && isValidWaveRoomCode(roomCode),
                    modifier = Modifier.fillMaxWidth().testTag("wave-join")) { Text(stringResource(R.string.wave_join_room)) }
            }
        } else {
            WaveRoomCard {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    roomAvatar()
                    Text(if (state.message == "WAVE_PAUSED") stringResource(R.string.wave_room_paused) else waveRoomStateText(state.state),
                        style = MaterialTheme.typography.titleLarge)
                }
                if (state.state != WaveRuntimeState.REJOINING) {
                    Text(stringResource(if (state.isHost) R.string.wave_you_control else R.string.wave_host_controls))
                }
                participantPhotos()
                state.roomCode?.let { code ->
                    Text(stringResource(R.string.wave_room_code, code), modifier = Modifier.testTag("wave-room-code"))
                    OutlinedButton(onClick = actions.shareCode, enabled = !pending, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.wave_share_code))
                    }
                }
                if (state.isHost && social != null) {
                    OutlinedButton(onClick = { showFriends = true }, enabled = !pending,
                        modifier = Modifier.fillMaxWidth().testTag("wave-invite-friends")) {
                        Text(stringResource(R.string.wave_invite_friends))
                    }
                }
                if (state.isHost && social?.snapshot?.sentInvitations?.any {
                        it.roomId == state.roomId && it.status == RoomInvitationStatus.PENDING
                    } == true) {
                    Text(stringResource(R.string.wave_invite_sent))
                }
                if (state.isHost && guestInvitesAvailable) {
                    OutlinedButton(onClick = actions.inviteGuest, enabled = !pending, modifier = Modifier.fillMaxWidth().testTag("wave-invite-guest")) {
                        Text(stringResource(R.string.guest_invite_without_account))
                    }
                }
                if (state.state in setOf(WaveRuntimeState.DEGRADED, WaveRuntimeState.REJOINING)) {
                    Text(stringResource(when (state.message) {
                        "WAVE_AUTH_REQUIRED" -> R.string.wave_reconnect_account
                        "WAVE_TRACK_UNAVAILABLE" -> R.string.wave_room_retry_track
                        else -> R.string.wave_connection_problem_body
                    }))
                    OutlinedButton(onClick = actions.refresh, enabled = !pending, modifier = Modifier.testTag("wave-refresh")) {
                        Text(stringResource(R.string.wave_room_retry))
                    }
                    TextButton(onClick = { confirmDisconnect = true }, enabled = !pending) {
                        Text(stringResource(R.string.wave_disconnect_this_device))
                    }
                }
            }
            WaveRoomCard {
                Text(stringResource(R.string.wave_room_queue_count, state.queue.size), style = MaterialTheme.typography.titleLarge)
                if (state.queue.isEmpty()) Text(stringResource(R.string.wave_room_queue_empty))
                state.queue.forEachIndexed { index, item ->
                    Column(Modifier.fillMaxWidth().testTag("wave-queue-${item.queueEntryId}")) {
                        Text(item.title?.takeIf(String::isNotBlank) ?: stringResource(R.string.wave_room_track_number, index + 1), style = MaterialTheme.typography.titleMedium)
                        item.artist?.takeIf(String::isNotBlank)?.let { Text(it) }
                        if (item.queueEntryId == state.currentQueueEntryId) Text(stringResource(R.string.wave_room_current_track), style = MaterialTheme.typography.labelLarge)
                        Text(stringResource(if (!item.checked) R.string.wave_room_track_pending else if (item.available) R.string.wave_room_track_available else R.string.wave_room_track_unavailable), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (state.isHost) {
                    OutlinedButton(onClick = { chooseTrack = true }, enabled = !pending && state.queue.size < 100,
                        modifier = Modifier.fillMaxWidth().testTag("wave-add-track")) { Text(stringResource(R.string.wave_room_choose_track)) }
                    Button(onClick = actions.start, enabled = !pending && state.queue.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth().testTag("wave-start")) { Text(stringResource(R.string.wave_start_playback)) }
                    OutlinedButton(onClick = actions.pause, enabled = !pending && state.queue.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth().testTag("wave-pause")) { Text(stringResource(R.string.wave_pause_playback)) }
                    val currentIndex = state.queue.indexOfFirst { it.queueEntryId == state.currentQueueEntryId }.coerceAtLeast(0)
                    OutlinedButton(onClick = actions.next, enabled = !pending && currentIndex + 1 < state.queue.size,
                        modifier = Modifier.fillMaxWidth().testTag("wave-next")) { Text(stringResource(R.string.wave_room_next_track)) }
                }
            }
            if (state.isHost) {
                hostTransfer()
                OutlinedButton(onClick = { confirmClose = true }, enabled = !pending,
                    modifier = Modifier.fillMaxWidth().testTag("wave-close")) { Text(stringResource(R.string.wave_close_room)) }
            } else if (state.state != WaveRuntimeState.REJOINING) {
                OutlinedButton(onClick = actions.leave, enabled = !pending,
                    modifier = Modifier.fillMaxWidth().testTag("wave-leave")) { Text(stringResource(R.string.wave_leave_room)) }
            }
        }
        if (!showFriends) social?.errorCode?.let { Text(socialErrorText(it), color = MaterialTheme.colorScheme.error) }
        if (state.preparingTracks > 0) Text(stringResource(R.string.wave_room_preparing_requested, state.preparingTracks))
        if (state.trackPreparationFailed) Text(stringResource(R.string.wave_room_requested_unavailable), color = MaterialTheme.colorScheme.error)
        if (pending) Text(stringResource(R.string.wave_room_working), modifier = Modifier.testTag("wave-pending"))
        message?.let { Text(stringResource(it), modifier = Modifier.testTag("wave-action-message")) }
    }
    if (showFriends && social != null) {
        val friends = social.snapshot.friends.filter { it.status == FriendshipStatus.FRIEND }
        AutPlayDialog(
            onDismissRequest = { showFriends = false },
            title = { Text(stringResource(R.string.wave_invite_friends)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (friends.isEmpty()) Text(stringResource(
                        if (social.loading) R.string.wave_room_working else R.string.wave_invite_no_friends,
                    ))
                    friends.forEach { friend ->
                        TextButton(onClick = { socialActions.inviteFriend(friend.accountId); showFriends = false },
                            enabled = !social.loading,
                            modifier = Modifier.fillMaxWidth().testTag("wave-invite-friend-" + friend.accountId)) {
                            Text(stringResource(R.string.wave_invite_friend,
                                friend.displayNameHint ?: stringResource(R.string.wave_friend_fallback)))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showFriends = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
    if (confirmDisconnect) AutPlayDialog(
        onDismissRequest = { confirmDisconnect = false },
        title = { Text(stringResource(R.string.wave_disconnect_this_device)) },
        text = { Text(stringResource(R.string.wave_disconnect_this_device_body)) },
        confirmButton = {
            TextButton(onClick = { confirmDisconnect = false; actions.disconnect() }) {
                Text(stringResource(R.string.wave_disconnect_this_device))
            }
        },
        dismissButton = { TextButton(onClick = { confirmDisconnect = false }) { Text(stringResource(R.string.action_cancel)) } },
    )
    if (confirmClose) AutPlayDialog(
        onDismissRequest = { confirmClose = false },
        title = { Text(stringResource(R.string.wave_close_room)) },
        text = { Text(stringResource(R.string.wave_room_confirm_close)) },
        confirmButton = { TextButton(onClick = { confirmClose = false; actions.close() }, modifier = Modifier.testTag("wave-close-confirm")) { Text(stringResource(R.string.wave_close_room)) } },
        dismissButton = { TextButton(onClick = { confirmClose = false }) { Text(stringResource(R.string.action_cancel)) } },
    )
    if (chooseTrack) WaveTrackPicker(
        entries = libraryEntries.filterNot { it.removed }.sortedByDescending { it.localUserTrackRefId == selectedTrackRefId },
        onDismiss = { chooseTrack = false },
        actions = actions,
    )
}

@Composable
private fun WaveRoomCard(content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
    }
}

@Composable
private fun WaveTrackPicker(entries: List<CoreLibraryEntrySummary>, onDismiss: () -> Unit, actions: WaveRoomActions) {
    var query by remember { mutableStateOf("") }
    val term = query.trim()
    val matches = remember(entries, term) {
        entries.filter { term.isBlank() || "${it.title.orEmpty()} ${it.artistName.orEmpty()}".contains(term, ignoreCase = true) }.take(30)
    }
    var vault by remember(term) { mutableStateOf<List<VaultSearchResult>>(emptyList()) }
    var internet by remember(term) { mutableStateOf<InternetMusicSearch?>(null) }
    var searching by remember(term) { mutableStateOf(false) }
    var failed by remember(term) { mutableStateOf(false) }
    var attempt by remember(term) { mutableIntStateOf(0) }
    LaunchedEffect(term, attempt) {
        if (term.length < 2) return@LaunchedEffect
        searching = true
        delay(300)
        try {
            vault = actions.findVaultTracks?.invoke(term).orEmpty()
            if (vault.none { it.playable } && matches.none { it.availabilityStatus == "VAULT" }) {
                internet = actions.findInternetTracks?.invoke(term)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            searching = false
        }
    }
    AutPlayDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.wave_room_choose_track)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = query, onValueChange = { query = it.take(200) }, label = { Text(stringResource(R.string.nav_search)) }, modifier = Modifier.testTag("wave-track-search"))
                Column(Modifier.verticalScroll(rememberScrollState()).weight(1f, fill = false)) {
                    if (searching) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (failed) TextButton(onClick = { failed = false; attempt++ }) {
                        Text(stringResource(R.string.music_retry))
                    }
                    if (!searching && !failed && matches.isEmpty() && vault.isEmpty() && internet?.candidates.isNullOrEmpty()) {
                        Text(stringResource(R.string.wave_room_library_empty))
                    }
                    val renderedIds = matches.mapTo(hashSetOf()) { it.localUserTrackRefId }
                    matches.forEachIndexed { index, entry ->
                        WavePickerRow(
                            entry.title?.takeIf(String::isNotBlank) ?: stringResource(R.string.wave_room_track_number, index + 1),
                            entry.artistName, entry.localUserTrackRefId,
                            if (entry.availabilityStatus == "VAULT") stringResource(R.string.wave_room_vault_source)
                            else stringResource(R.string.wave_room_library_source),
                            Modifier.testTag("wave-pick-track-row-$index"), actionTag = "wave-pick-track-$index",
                        ) {
                            actions.addTrack(entry.localUserTrackRefId)
                            onDismiss()
                        }
                    }
                    vault.filterNot { it.localUserTrackRefId in renderedIds }.forEach { entry ->
                        WavePickerRow(entry.title.orEmpty(), entry.artist, entry.localUserTrackRefId,
                            stringResource(R.string.wave_room_vault_source)) {
                            actions.addVaultTrack(entry)
                            onDismiss()
                        }
                    }
                    internet?.let { result ->
                        result.candidates.forEach { candidate ->
                            WavePickerRow(candidate.title, candidate.artist, null, candidate.provider) {
                                actions.addInternetTrack(result.id, candidate.id)
                                onDismiss()
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun WavePickerRow(title: String, artist: String?, trackId: String?, source: String, modifier: Modifier = Modifier,
    actionTag: String? = null, onAdd: () -> Unit) {
    var selected by remember(title, trackId) { mutableStateOf(false) }
    Row(modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        AutPlayArtwork(title, size = 40.dp, painter = rememberTrackArtwork(trackId))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(listOfNotNull(artist, source).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        }
        TextButton(
            enabled = !selected,
            onClick = { selected = true; onAdd() },
            modifier = actionTag?.let { Modifier.testTag(it) } ?: Modifier,
        ) {
            Text(stringResource(if (selected) R.string.wave_room_requested else R.string.wave_room_play_next))
        }
    }
}

@Composable
private fun waveRoomStateText(state: WaveRuntimeState): String = stringResource(when (state) {
    WaveRuntimeState.IDLE -> R.string.wave_state_ready
    WaveRuntimeState.PREFLIGHT -> R.string.wave_state_preparing
    WaveRuntimeState.SCHEDULED -> R.string.wave_state_scheduled
    WaveRuntimeState.PLAYING -> R.string.wave_state_playing
    WaveRuntimeState.DEGRADED -> R.string.wave_state_connection_problem
    WaveRuntimeState.REJOINING -> R.string.wave_state_reconnecting
    WaveRuntimeState.CLOSED -> R.string.wave_state_closed
})

internal fun parseWaveInviteIds(value: String): List<String>? {
    val ids = value.split(Regex("[,;\\s]+")).filter(String::isNotBlank)
    if (ids.size > 7 || ids.any { !it.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) }) return null
    val normalized = ids.map { UUID.fromString(it).toString() }
    return normalized.takeIf { it.distinct().size == it.size }
}

internal fun normalizeWaveRoomCode(value: String): String = value.trim().uppercase(Locale.ROOT).filter { it in 'A'..'Z' || it in '0'..'9' }.take(10)
internal fun isValidWaveRoomCode(value: String): Boolean = value.matches(Regex("[0-9A-HJKMNP-TV-Z]{10}"))

@Composable
internal fun rememberRoomPlaybackToggle(
    waveCoordinator: WaveCoordinator?,
    personalWaveRoomState: WaveUiState,
    playerState: app.autplay.playback.presentation.PlaybackPresentationState,
    playbackActions: app.autplay.playback.presentation.PlaybackInteractionRouter,
    openRoom: () -> Unit,
): (() -> Unit)? {
    val scope = rememberCoroutineScope()
    val waveQueue = (playerState.context as? app.autplay.application.playback.ActiveQueueContext.Loaded)?.takeIf { it.queueType == "WAVE" }
    var roomPlaybackPending by remember(waveCoordinator, personalWaveRoomState.roomId) { mutableStateOf(false) }
    return waveCoordinator?.let { coordinator ->
        val room = personalWaveRoomState
        if (roomPlaybackPending || waveQueue?.sourceContextId == null || waveQueue.sourceContextId != room.roomId ||
            !room.isHost || room.queue.isEmpty() ||
            room.state in setOf(app.autplay.domain.wave.WaveRuntimeState.DEGRADED,
                app.autplay.domain.wave.WaveRuntimeState.REJOINING, app.autplay.domain.wave.WaveRuntimeState.CLOSED)) null
        else ({
            roomPlaybackPending = true
            scope.launch {
                try {
                    val current = coordinator.uiState.value
                    if (current.roomId != room.roomId || !current.isHost) return@launch
                    val outcome = if (current.state == app.autplay.domain.wave.WaveRuntimeState.PLAYING ||
                        current.state == app.autplay.domain.wave.WaveRuntimeState.SCHEDULED) playbackActions.pauseWavePlayback()
                        else playbackActions.startWavePlayback()
                    if (outcome !in setOf(WavePlaybackCommandOutcome.Started, WavePlaybackCommandOutcome.Paused)) {
                        openRoom()
                    }
                } finally { roomPlaybackPending = false }
            }
        })
    }
}
