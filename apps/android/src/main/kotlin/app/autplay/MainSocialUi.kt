package app.autplay

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.application.social.ContactCard
import app.autplay.application.social.SocialRuntime
import app.autplay.application.social.SocialRuntimeState
import app.autplay.application.social.forDisplay
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.wave.WaveCoordinator
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.ui.AutPlayNavigationState
import app.autplay.ui.UiDestination
import app.autplay.ui.social.SocialActions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class MainSocialUi(val runtime: SocialRuntime?, val state: SocialRuntimeState)

@Composable
internal fun rememberMainSocialUi(
    binding: ClientEventBinding?,
    settings: NonSecretSettings,
    waveCoordinator: WaveCoordinator?,
    navigation: AutPlayNavigationState,
): MainSocialUi {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val socialScope = remember(binding, settings.serverBaseUrl, settings.accountSignedOut, waveCoordinator) {
        CoroutineScope(scope.coroutineContext + kotlinx.coroutines.SupervisorJob(scope.coroutineContext[kotlinx.coroutines.Job]))
    }
    DisposableEffect(socialScope) {
        onDispose { socialScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
    }
    var socialRuntime by remember(socialScope) {
        mutableStateOf<SocialRuntime?>(null)
    }
    LaunchedEffect(socialScope) {
        socialRuntime = if (binding == null || settings.serverBaseUrl == null || settings.accountSignedOut) null else runCatching {
            AutPlayRuntime.socialRuntime(context, binding, socialScope) { roomId ->
                socialScope.launch { waveCoordinator?.join(roomId) }
            }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
    }
    val socialState = rememberSocialState(socialRuntime, settings.pendingPublicId)
    ObserveSocialForeground(socialRuntime)
    LaunchedEffect(navigation, socialState.acceptedRoomId) {
        if (socialState.acceptedRoomId != null) navigation.navigate(UiDestination.WaveRooms)
    }
    return MainSocialUi(socialRuntime, socialState)
}

@Composable
internal fun ObserveSocialForeground(socialRuntime: SocialRuntime?) {
    val runtime = socialRuntime ?: return
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(runtime, lifecycleOwner) {
        val polling = lifecycleOwner.lifecycleScope.launch {
            runtime.loadPublicId()
            runtime.loadProfileStatisticsSettings()
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    runtime.resumeSnapshots()
                    while (true) {
                        runtime.heartbeatWhileActive()
                        delay(60_000L)
                        runtime.refreshSnapshot()
                    }
                } finally {
                    runtime.pauseSnapshots()
                }
            }
        }
        onDispose { polling.cancel() }
    }
}

/** Reset the collection before the first frame with a different server or account. */
@Composable
internal fun rememberSocialState(runtime: SocialRuntime?, pendingPublicId: String?): SocialRuntimeState = key(runtime) {
    val state = runtime?.state?.collectAsState()?.value ?: remember(pendingPublicId) {
        SocialRuntimeState(
            publicIdRegistration = pendingPublicId
                ?.let { app.autplay.application.social.normalizeSocialPublicId(it) }
                ?.let { app.autplay.application.social.PublicIdRegistrationState.Pending(it) }
                ?: app.autplay.application.social.PublicIdRegistrationState.Missing,
        )
    }
    var expiryTick by remember { mutableIntStateOf(0) }
    val display = remember(state.snapshot, state.snapshotLoaded, expiryTick) {
        state.snapshot.forDisplay(state.snapshotLoaded, System.currentTimeMillis())
    }
    LaunchedEffect(display.nextExpiryMs, expiryTick) {
        val deadline = display.nextExpiryMs ?: return@LaunchedEffect
        delay((deadline - System.currentTimeMillis()).coerceAtLeast(1L))
        expiryTick++
    }
    state.copy(snapshot = display.snapshot)
}

internal fun mainSocialActions(
    scope: CoroutineScope,
    context: Context,
    binding: ClientEventBinding?,
    settingsStore: NonSecretSettingsStore,
    socialRuntime: SocialRuntime?,
    waveCoordinator: WaveCoordinator?,
    sharedWaveControls: SharedWaveControls?,
    shareContactTitle: String,
    reportError: (String) -> Unit,
): SocialActions = SocialActions(
    refresh = {
        socialRuntime?.load()
        sharedWaveControls?.refresh()
    },
    refreshInvitations = { socialRuntime?.refreshSnapshot() },
    openPersonalWave = sharedWaveControls?.let { it::openFriend },
    personalWaveLabel = { friendId -> sharedWaveControls?.friendLabel(friendId) ?: R.string.shared_wave_title },
    submitPublicId = submit@{ value ->
        val normalized = app.autplay.application.social.normalizeSocialPublicId(value) ?: return@submit
        val runtime = socialRuntime
        if (runtime?.state?.value?.let {
                it.publicIdLoading || it.publicIdRegistration is app.autplay.application.social.PublicIdRegistrationState.Confirmed
            } == true
        ) return@submit
        val activeBinding = binding
        scope.launch {
            runCatching {
                settingsStore.mutate { latest ->
                    check(latest.activeServerProfileId == activeBinding?.serverProfileId &&
                        latest.activeUserId == activeBinding?.userId && latest.deviceId == activeBinding?.deviceId
                    ) { "PUBLIC_ID_CONTEXT_CHANGED" }
                    latest.copy(pendingPublicId = normalized)
                }
                runtime?.registerPublicId(normalized)
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                reportError("PUBLIC_ID_SAVE_UNAVAILABLE")
            }
        }
    },
    lookupPublicId = { socialRuntime?.lookupPublicId(it) },
    clearPublicIdLookup = { socialRuntime?.clearPublicIdLookup() },
    sendFoundFriendRequest = { socialRuntime?.sendFoundFriendRequest() },
    createContactCard = { socialRuntime?.loadContactCard() },
    shareContactCard = { card: ContactCard ->
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_TEXT, card.asJson().toString())
        }
        context.startActivity(Intent.createChooser(share, shareContactTitle))
    },
    importContactCard = { socialRuntime?.importContactCard(it) },
    acceptFriend = { socialRuntime?.acceptFriend(it) },
    declineFriend = { socialRuntime?.declineFriend(it) },
    cancelFriendRequest = { socialRuntime?.cancelFriendRequest(it) },
    removeFriend = { socialRuntime?.removeFriend(it) },
    block = { socialRuntime?.block(it) },
    unblock = { socialRuntime?.unblock(it) },
    setPresence = { socialRuntime?.setPresence(it) },
    setProfileStatisticsVisibility = { socialRuntime?.setProfileStatisticsVisibility(it) },
    viewFriendStatistics = { socialRuntime?.loadFriendProfileStatistics(it) },
    closeFriendStatistics = { socialRuntime?.clearFriendProfileStatistics() },
    inviteFriend = { accountId ->
        val roomId = waveCoordinator?.uiState?.value?.roomId
        if (roomId == null) reportError("WAVE_ROOM_REQUIRED")
        else socialRuntime?.createRoomInvitation(roomId, accountId)
    },
    acceptInvitation = { socialRuntime?.acceptRoomInvitation(it) },
    cancelInvitation = { socialRuntime?.cancelRoomInvitation(it) },
)
