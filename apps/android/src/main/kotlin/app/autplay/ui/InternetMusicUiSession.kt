package app.autplay.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.work.WorkManager
import app.autplay.AutPlayRuntime
import app.autplay.work.InternetMusicWork
import app.autplay.application.server.InternetMetadataDiscoveryPort
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import androidx.work.WorkInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class InternetMusicWorkStatus(val states: List<WorkInfo.State> = emptyList(), val downloadState: String? = null,
    val localTrackId: String? = null, val transferId: String? = null)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun observeInternetMusicWork(context: Context, profileId: String, searchId: String, candidateId: String): Flow<InternetMusicWorkStatus> =
    WorkManager.getInstance(context).getWorkInfosByTagFlow(InternetMusicWork.tag(searchId, candidateId)).flatMapLatest { infos ->
        val states = infos.map { it.state }
        val localTrackId = infos.firstNotNullOfOrNull { info ->
            info.outputData.getString("ref").takeIf { info.state == WorkInfo.State.SUCCEEDED }
        }
        val ids = infos.mapNotNull { it.outputData.getString("download_intent") }.distinct()
        if (ids.isEmpty()) flowOf(InternetMusicWorkStatus(states, localTrackId = localTrackId))
        else AutPlayRuntime.database(context).localAudioDao().observeLatestDownloadIntent(profileId, ids).map { intent ->
            InternetMusicWorkStatus(states, intent?.state, localTrackId, intent?.media3DownloadId ?: intent?.downloadIntentId)
        }
    }

/** Optional presentation dependency; the normal app resolves the active binding through its runtime. */
internal data class InternetMusicUiSession(val binding: ClientEventBinding?, val client: InternetMetadataDiscoveryPort,
    val work: InternetMusicUiWork? = null)

/** Allows a search screen to use a scoped session without replacing the active account. */
internal val LocalInternetMusicSession = staticCompositionLocalOf<InternetMusicUiSession?> { null }

/** A submit racing preparation joins it. Only a successfully constructed adapter is reused. */
internal class SearchBarClient(
    val binding: ClientEventBinding?,
    private val create: suspend () -> InternetMetadataDiscoveryPort,
) {
    private val mutex = Mutex()
    private var ready: InternetMetadataDiscoveryPort? = null

    suspend fun get(): InternetMetadataDiscoveryPort = mutex.withLock {
        ready ?: withContext(Dispatchers.IO) { create() }.also { ready = it }
    }
}

@Composable
internal fun rememberSearchBarClient(prepareConnection: Boolean): SearchBarClient {
    val app = LocalContext.current.applicationContext
    val settings by remember(app) { applicationNonSecretSettingsStore(app).settings }
        .collectAsState(initial = null, context = Dispatchers.IO)
    return rememberSearchBarClient(settings, prepareConnection) { binding, admitted ->
        AutPlayRuntime.prepareSearchClient(app, binding, admitted)
    }
}

@Composable
internal fun rememberSearchBarClient(
    settings: NonSecretSettings?,
    prepareConnection: Boolean = false,
    create: suspend (ClientEventBinding, NonSecretSettings) -> InternetMetadataDiscoveryPort,
): SearchBarClient {
    // Match the runtime's request guard. A token refresh or a keystroke must not restart a search.
    val client = remember(settings?.activeUserId, settings?.deviceId, settings?.activeServerProfileId,
        settings?.serverBaseUrl, settings?.streamBaseUrl, settings?.m5Binding?.bindingCommitId) {
        val binding = if (settings?.activeUserId != null && settings.deviceId != null &&
            settings.activeServerProfileId != null) {
            ClientEventBinding(settings.activeUserId, settings.deviceId, settings.activeServerProfileId)
        } else null
        SearchBarClient(binding) { create(requireNotNull(binding), requireNotNull(settings)) }
    }
    val stillPreparing by rememberUpdatedState(prepareConnection)
    LaunchedEffect(client) {
        if (client.binding != null) {
            try {
                // Release the adapter mutex before any network I/O. Submit never waits for the probe.
                val adapter = client.get()
                if (stillPreparing) (adapter as? ServerFeatureRepository)?.prepareSearchConnection()
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Submit retries through the normal error UI. */ }
        }
    }
    return client
}

/** Presentation boundary for observing and requesting the existing acquisition worker. */
internal interface InternetMusicUiWork {
    fun states(searchId: String, candidateId: String): Flow<InternetMusicWorkStatus>
    fun enqueue(profileId: String, searchId: String, candidateId: String, download: Boolean)
}
