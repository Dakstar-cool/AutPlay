package app.autplay

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.util.UnstableApi
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.library.WaveArtworkRequest
import app.autplay.application.library.waveArtworkGeneration
import app.autplay.application.library.warmWaveArtwork
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.settings.NonSecretSettings
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.wave.WavePrefetchMode
import app.autplay.domain.wave.WavePrefetchPlanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import app.autplay.playback.AndroidPlaybackSourceResolver
import app.autplay.playback.AndroidSourceResolution
import app.autplay.playback.PlaybackMediaSourceFactory
import app.autplay.playback.SelectedAudioSource
import app.autplay.playback.warmStreamPrefix

@Composable
@androidx.annotation.OptIn(UnstableApi::class)
internal fun rememberPreparedPersonalWaveQueue(
    context: Context,
    binding: ClientEventBinding?,
    settings: NonSecretSettings,
    roomId: String?,
    lifecycleOwner: LifecycleOwner,
    prepare: Boolean,
): PersonalWaveQueue {
    val personalWaveQueue = remember(context, binding, settings.m5Binding?.bindingCommitId,
        settings.serverBaseUrl, settings.streamBaseUrl, roomId) {
        PersonalWaveQueue(AutPlayRuntime.database(context)) { waveVaultAvailable(context) }
    }
    // Cover requests have a separate lifetime and budget. Never make the Play action,
    // the three audio prefixes or the artist page cache wait for the images.
    LaunchedEffect(personalWaveQueue, lifecycleOwner, settings.accountSignedOut) {
        if (binding == null || settings.accountSignedOut || roomId != null) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val links = waveConnections(context.getSystemService(ConnectivityManager::class.java))
            personalWaveQueue.artwork.availableWaveArtwork(binding, links).collectLatest { request ->
                if (request != null) try {
                    warmWaveArtwork(context.applicationContext, request)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* Artwork is optional. Playback and browsing can retry on demand. */ }
            }
        }
    }
    // A change in audio consent must not request another ranking or restart cleared artwork.
    val audioSettings = rememberUpdatedState(settings)
    LaunchedEffect(personalWaveQueue, prepare, lifecycleOwner) {
        if (!prepare || binding == null) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            networkAvailability(context.getSystemService(ConnectivityManager::class.java)).collectLatest { connected ->
                if (!connected || !waveVaultAvailable(context)) return@collectLatest
                try {
                    personalWaveQueue.prepare(binding, { owner, wave ->
                        AutPlayRuntime.serverFeatures(context, owner).startWave(wave)
                    }) { tracks ->
                        val links = waveConnections(context.getSystemService(ConnectivityManager::class.java))
                        val consent = snapshotFlow { audioSettings.value.downloadOnMeteredNetwork }
                        combine(links, consent) { link, allowed -> link.prefetch(allowed) }
                            .collectLatest { mode ->
                                if (mode != WavePrefetchMode.OFF) {
                                    warmPersonalWaveTracks(context, audioSettings.value, binding.serverProfileId, tracks)
                                }
                            }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The Play action can fetch afresh or select eligible offline entries.
                }
            }
        }
    }
    return personalWaveQueue
}

// Artwork uses any usable connection, including metered Wi-Fi and cellular data.
internal fun Flow<WaveArtworkRequest?>.availableWaveArtwork(
    binding: ClientEventBinding,
    links: Flow<WaveConnection>,
): Flow<WaveArtworkRequest?> = combine(this, links, waveArtworkGeneration) { request, link, generation ->
    request?.takeIf { link.vaultAvailable && it.owner == binding && it.generation == generation }
}.distinctUntilChanged()

internal fun canStartMyWave(context: ActiveQueueContext, roomActive: Boolean): Boolean =
    !roomActive && when (context) {
        ActiveQueueContext.Absent -> true
        is ActiveQueueContext.Loaded -> context.queueType in setOf("USER", "LIBRARY", "SEARCH", "PLAYLIST")
        ActiveQueueContext.Loading, ActiveQueueContext.Unavailable -> false
    }

/** A local connectivity hint only; Vault access is still authorized lazily by the playback owner. */
internal fun myWaveNetworkAvailable(context: Context): Boolean = runCatching {
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val network = connectivity.activeNetwork ?: return@runCatching false
    connectivity.getNetworkCapabilities(network)
        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
}.getOrDefault(false)

internal enum class WaveConnection {
    OFFLINE, METERED, LIMITED, FAST;

    val vaultAvailable: Boolean get() = this != OFFLINE

    fun prefetch(allowMetered: Boolean): WavePrefetchMode = when (this) {
        OFFLINE -> WavePrefetchMode.OFF
        METERED -> if (allowMetered) WavePrefetchMode.NEXT else WavePrefetchMode.OFF
        LIMITED -> WavePrefetchMode.NEXT
        FAST -> WavePrefetchMode.NEXT_3
    }
}

// A captive portal and a lost connection both emit OFFLINE. Re-reading INTERNET
// here would treat the portal as online and miss the subsequent disconnect.
internal fun Flow<WaveConnection>.waveVaultAvailability(): Flow<Boolean> =
    map { it.vaultAvailable }.distinctUntilChanged()

internal fun waveVaultAvailable(context: Context): Boolean = runCatching {
    context.getSystemService(ConnectivityManager::class.java).waveConnection().vaultAvailable
}.getOrDefault(false)

internal fun ConnectivityManager.waveConnection(): WaveConnection {
    val caps = getNetworkCapabilities(activeNetwork) ?: return WaveConnection.OFFLINE
    return when {
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> WaveConnection.OFFLINE
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> WaveConnection.METERED
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && caps.linkDownstreamBandwidthKbps >= 3_000 ->
            WaveConnection.FAST
        else -> WaveConnection.LIMITED
    }
}

internal fun waveConnections(manager: ConnectivityManager) = callbackFlow<WaveConnection> {
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { trySend(manager.waveConnection()) }
        override fun onLost(network: Network) { trySend(manager.waveConnection()) }
    }
    manager.registerDefaultNetworkCallback(callback)
    trySend(manager.waveConnection())
    awaitClose { manager.unregisterNetworkCallback(callback) }
}.distinctUntilChanged()

@UnstableApi
internal suspend fun warmPersonalWaveTracks(
    context: Context, settings: NonSecretSettings, profile: ServerProfileId, tracks: List<LocalId>,
) {
    if (settings.streamQuality == app.autplay.data.settings.StreamQuality.ECONOMY) return
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    fun prefixCount(): Int {
        val link = connectivity.waveConnection()
        return WavePrefetchPlanner.count(link.prefetch(settings.downloadOnMeteredNetwork), link != WaveConnection.METERED)
    }
    val resolver = AndroidPlaybackSourceResolver.production(context.applicationContext, AutPlayRuntime.database(context))
    val factory by lazy { PlaybackMediaSourceFactory.cachedVault(context.applicationContext) }
    for ((index, track) in tracks.withIndex()) {
        if (index >= prefixCount()) break
        val resolved = resolver.resolve(track, System.currentTimeMillis()) as? AndroidSourceResolution.Available ?: continue
        if (index >= prefixCount()) break
        if (resolved.value.source == SelectedAudioSource.VAULT_STREAM && resolved.value.runtimeUri.authority == profile.value) {
            try {
                val started = SystemClock.elapsedRealtime()
                warmStreamPrefix(factory, resolved.value.runtimeUri)
                // A slow first range is better evidence than the link bandwidth reported by Android.
                if (SystemClock.elapsedRealtime() - started >= 2_000L) break
            } catch (_: java.io.IOException) {
                // Playback retains its own retry budget when a speculative range cannot finish.
                break
            }
        }
    }
}
