package app.autplay

import android.content.Context
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.sync.ClientEventBinding
import app.autplay.playback.PlaybackNetworkPriority
import app.autplay.ui.ArtistSubscriptionUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal val subscriptionsAvailable = BuildConfig.DEBUG && BuildConfig.APPLICATION_ID in
    setOf("app.autplay.qa", "app.autplay.qa.musicshare")

@Composable
internal fun rememberArtistSubscription(
    context: Context,
    binding: ClientEventBinding?,
    artist: String?,
): ArtistSubscriptionUi? {
    if (!subscriptionsAvailable || binding == null || artist == null) return null
    return key(binding, artist) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val scope = rememberCoroutineScope()
        var revision by remember { mutableStateOf<String?>(null) }
        var visible by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }

        suspend fun refresh(change: Boolean) {
            if (busy) return
            busy = true
            try {
                val server = AutPlayRuntime.serverFeatures(context, binding)
                revision = if (change) {
                    server.artistSubscription(artist, subscribe = revision == null, expected = revision)
                } else PlaybackNetworkPriority.current.afterAudio { server.artistSubscription(artist) }
                visible = true
                failed = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is ServerFeatureHttpException && error.status == 404) visible = false
                failed = true
            } finally {
                busy = false
            }
        }

        LaunchedEffect(lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { refresh(false) }
        }
        if (!visible) null else ArtistSubscriptionUi(revision != null, busy, failed) {
            // A lost response or a concurrent change requires a fresh read before another write.
            scope.launch { refresh(!failed) }
        }
    }
}
