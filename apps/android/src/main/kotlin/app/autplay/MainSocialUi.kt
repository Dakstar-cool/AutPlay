package app.autplay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.application.social.SocialRuntime
import app.autplay.application.social.SocialRuntimeState
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.wave.WaveCoordinator
import app.autplay.data.settings.NonSecretSettings
import app.autplay.ui.AutPlayNavigationState
import app.autplay.ui.UiDestination
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.unifiedpush.android.connector.UnifiedPush

internal data class MainSocialUi(val runtime: SocialRuntime?, val state: SocialRuntimeState)

@Composable
internal fun rememberMainSocialUi(
    binding: ClientEventBinding?,
    settings: NonSecretSettings,
    waveCoordinator: WaveCoordinator?,
    navigation: AutPlayNavigationState,
    pendingWaveOpen: MutableStateFlow<Boolean>?,
): MainSocialUi {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val socialScope = remember(binding, settings.serverBaseUrl, waveCoordinator) {
        CoroutineScope(scope.coroutineContext + kotlinx.coroutines.SupervisorJob(scope.coroutineContext[kotlinx.coroutines.Job]))
    }
    DisposableEffect(socialScope) {
        onDispose { socialScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
    }
    var socialRuntime by remember(socialScope) {
        mutableStateOf<SocialRuntime?>(null)
    }
    LaunchedEffect(socialScope) {
        socialRuntime = if (binding == null || settings.serverBaseUrl == null) null else runCatching {
            AutPlayRuntime.socialRuntime(context, binding, socialScope) { roomId ->
                socialScope.launch { waveCoordinator?.join(roomId) }
            }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
    }
    val emptySocialState = remember(settings.pendingPublicId) {
        flowOf(SocialRuntimeState(
            publicIdRegistration = settings.pendingPublicId
                ?.let { app.autplay.application.social.normalizeSocialPublicId(it) }
                ?.let { app.autplay.application.social.PublicIdRegistrationState.Pending(it) }
                ?: app.autplay.application.social.PublicIdRegistrationState.Missing,
        ))
    }
    val socialState by (socialRuntime?.state ?: emptySocialState).collectAsState(
        initial = SocialRuntimeState(),
    )
    LaunchedEffect(binding?.serverProfileId, settings.accountSignedOut) {
        val profile = binding?.serverProfileId?.value ?: return@LaunchedEffect
        if (!settings.accountSignedOut && WavePushRegistration(context, profile).enabled &&
            UnifiedPush.getAckDistributor(context) != null
        ) UnifiedPush.register(context, instance = profile)
    }
    LaunchedEffect(socialRuntime, lifecycleOwner) {
        val runtime = socialRuntime ?: return@LaunchedEffect
        runtime.load()
        runtime.loadProfileStatisticsSettings()
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                runtime.heartbeatWhileActive()
                runtime.refreshSnapshot()
                delay(60_000L)
            }
        }
    }
    LaunchedEffect(binding, socialRuntime, lifecycleOwner, context) {
        val profile = binding?.serverProfileId?.value ?: return@LaunchedEffect
        val runtime = socialRuntime ?: return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            runtime.state.collect { state ->
                if (state.snapshotLoaded) publishWaveInvitationNotification(context, profile, state.snapshot.receivedInvitations)
            }
        }
    }
    LaunchedEffect(navigation, pendingWaveOpen, socialRuntime) {
        val runtime = socialRuntime ?: return@LaunchedEffect
        pendingWaveOpen?.collect { requested ->
            if (requested && pendingWaveOpen.compareAndSet(true, false)) {
                navigation.navigate(UiDestination.WaveRooms)
                runtime.refreshSnapshot()
            }
        }
    }
    LaunchedEffect(navigation, socialState.acceptedRoomId) {
        if (socialState.acceptedRoomId != null) navigation.navigate(UiDestination.WaveRooms)
    }
    return MainSocialUi(socialRuntime, socialState)
}
