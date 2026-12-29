package app.autplay.ui.downloads

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import app.autplay.AutPlayRuntime
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.sync.ClientEventBinding
import app.autplay.download.ArtistDownloadTarget
import app.autplay.download.CollectionDownloadStore
import app.autplay.work.CatalogDownloadProgress
import app.autplay.work.CatalogDownloadWorker
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.jsonPrimitive

internal data class ActiveArtistDownload(
    val target: ArtistDownloadTarget,
    val running: Boolean,
    val progress: CatalogDownloadProgress?,
    val waitReason: String? = null,
    val failed: Boolean = false,
)

internal enum class ArtistDownloadCommand(val wire: String) {
    Pause("pause"), Resume("resume"), Cancel("cancel"),
}

internal suspend fun controlArtistDownload(
    context: Context, binding: ClientEventBinding, target: ArtistDownloadTarget, command: ArtistDownloadCommand,
) {
    val operation = target.operationId
    val manager = WorkManager.getInstance(context)
    val work = CatalogDownloadWorker.workName(operation, start = true)
    val store = CollectionDownloadStore(context)
    val server = AutPlayRuntime.serverFeatures(context, binding)
    if (command == ArtistDownloadCommand.Resume) manager.cancelUniqueWork(work).await()
    suspend fun send(): String {
        val response = server.catalogDownload(operation, command.wire)
        val phase = response.getValue("phase").jsonPrimitive.content
        CatalogDownloadProgress.from(response)?.takeIf { it.total > 0 && phase != "cancelled" }?.let {
            store.rememberProgress(operation, it.checkpoint())
        }
        return phase
    }
    val phase = try {
        send()
    } catch (error: ServerFeatureHttpException) {
        if (command != ArtistDownloadCommand.Cancel || error.errorCode != "catalog_download_missing") throw error
        manager.cancelUniqueWork(work).await()
        try {
            send()
        } catch (missing: ServerFeatureHttpException) {
            if (missing.errorCode != "catalog_download_missing") throw missing
            "cancelled"
        }
    }
    when (phase) {
        "paused", "cancelled" -> {
            store.setArtistPhase(operation, phase)
            manager.cancelUniqueWork(work).await()
        }
        "cancelling" -> {
            store.setArtistPhase(operation, phase)
            CatalogDownloadWorker.observeCancellation(context, binding.serverProfileId.value, binding.userId.value,
                operation, target.artistId).await()
        }
        else -> if (command == ArtistDownloadCommand.Resume) {
            CatalogDownloadWorker.enqueue(context, binding.serverProfileId.value, binding.userId.value,
                operation, "artist", target.artistId, alternatives = false, start = true).await()
            store.setArtistPhase(operation, null)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
internal fun rememberActiveArtistDownloads(
    context: Context, profile: String?, user: String?, artists: List<ArtistSummary>,
): List<ActiveArtistDownload> {
    if (profile == null || user == null) return emptyList()
    val app = context.applicationContext
    return key(app, profile, user) {
        val flow = remember {
            val work = WorkManager.getInstance(app)
            val store = CollectionDownloadStore(app)
            store.pendingArtists(profile, user).flatMapLatest { targets ->
                if (targets.isEmpty()) return@flatMapLatest flowOf(emptyList())
                combine(targets.map { target ->
                    work.getWorkInfosForUniqueWorkFlow(CatalogDownloadWorker.workName(target.operationId, start = true)).map { workers ->
                        val active = workers.firstOrNull { it.state == WorkInfo.State.RUNNING }
                            ?: workers.firstOrNull { !it.state.isFinished }
                        val progress = active?.progress?.let(CatalogDownloadProgress::from)
                        val failed = active == null && workers.any { it.state == WorkInfo.State.FAILED }
                        if (active == null && !failed && !target.paused && !target.cancelling) null else ActiveArtistDownload(
                            target, active?.state == WorkInfo.State.RUNNING,
                            progress ?: CatalogDownloadProgress.restore(store.progress(target.operationId))
                                ?: workers.firstNotNullOfOrNull { CatalogDownloadProgress.from(it.outputData) },
                            CatalogDownloadProgress.currentWait(active, progress),
                            failed = failed && !target.paused && !target.cancelling,
                        )
                    }
                }) { downloads -> downloads.filterNotNull() }
            }
        }
        val active = flow.collectAsStateWithLifecycle(initialValue = emptyList()).value
        remember(active, artists) {
            val artistsById = artists.associateBy { it.key.artistId.value }
            active.map { item ->
                val target = item.target
                val artist = artistsById[target.artistId]
                item.copy(target = target.copy(
                    title = target.title ?: artist?.name,
                    fromCatalog = target.fromCatalog ?: (artist == null),
                ))
            }
        }
    }
}
