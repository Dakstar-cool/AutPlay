package app.autplay.ui.downloads

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.autplay.application.artist.ArtistSummary
import app.autplay.download.ArtistDownloadTarget
import app.autplay.download.CollectionDownloadStore
import app.autplay.work.CatalogDownloadProgress
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

internal data class ActiveArtistDownload(
    val target: ArtistDownloadTarget,
    val running: Boolean,
    val progress: CatalogDownloadProgress?,
)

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
            CollectionDownloadStore(app).pendingArtists(profile, user).flatMapLatest { targets ->
                if (targets.isEmpty()) return@flatMapLatest flowOf(emptyList())
                combine(targets.map { target ->
                    work.getWorkInfosForUniqueWorkFlow("catalog-download:" + target.operationId + ":true").map { workers ->
                        val active = workers.firstOrNull { it.state == WorkInfo.State.RUNNING }
                            ?: workers.firstOrNull { !it.state.isFinished }
                        active?.let { ActiveArtistDownload(target, it.state == WorkInfo.State.RUNNING,
                            CatalogDownloadProgress.from(it.progress)) }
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
