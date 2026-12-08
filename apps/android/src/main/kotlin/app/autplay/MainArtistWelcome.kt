package app.autplay

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.settings.NonSecretSettings
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.ui.UiDestination
import app.autplay.ui.welcome.EditWelcomeArtistsDialog
import app.autplay.work.DeferredWorkKind
import app.autplay.work.DeferredWorkRequest
import app.autplay.work.DeferredWorkScheduler
import app.autplay.work.DeferredWorkSubject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class FirstWaveSetupUi(
    val showGuide: Boolean = false,
    val syncing: Boolean = false,
    val onPlayed: () -> Unit = {},
)

@Composable
internal fun ObserveFirstWavePlayback(setup: FirstWaveSetupUi, player: PlaybackPresentationState) {
    val queue = player.context as? ActiveQueueContext.Loaded
    val playing = player.isPlaying && PersonalWaveSession.isPersonalQueue(queue?.sourceContextId)
    LaunchedEffect(setup.showGuide, playing) {
        if (setup.showGuide && playing) setup.onPlayed()
    }
}

@Composable
internal fun rememberArtistChoicesEditorAction(
    context: Context,
    binding: ClientEventBinding?,
    settings: NonSecretSettings,
    destination: UiDestination,
    syncScheduler: DeferredWorkScheduler,
    refreshHome: () -> Unit,
): (() -> Unit)? {
    if (binding == null || settings.m5Binding == null || settings.accountSignedOut) return null
    var open by rememberSaveable(binding, destination) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (open) EditWelcomeArtistsDialog(
        ru = settings.appLanguage == "RU",
        load = { AutPlayRuntime.serverFeatures(context, binding).savedWelcomeArtists() },
        browse = { parent, query, seen ->
            AutPlayRuntime.serverFeatures(context, binding).welcomeArtists(parent, query, seen)
        },
        save = { selected ->
            AutPlayRuntime.serverFeatures(context, binding).updateWelcomeArtists(selected)
            refreshHome()
            scope.launch {
                try {
                    syncScheduler.enqueue(DeferredWorkRequest(
                        DeferredWorkKind.SYNC, DeferredWorkSubject.Device(binding.deviceId), binding.serverProfileId,
                    ))
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* The regular sync scheduler can recover on its next run. */ }
            }
        },
        close = { open = false },
    )
    return { open = true }
}
