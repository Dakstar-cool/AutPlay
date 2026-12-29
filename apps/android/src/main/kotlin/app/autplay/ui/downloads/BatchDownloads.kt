package app.autplay.ui.downloads

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.sync.ClientEventBinding
import app.autplay.download.CollectionDownloadStore
import app.autplay.download.PendingBatch
import app.autplay.ui.AutPlayCard
import app.autplay.work.CatalogDownloadProgress
import app.autplay.work.CatalogDownloadWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

internal data class BatchDownload(
    val target: PendingBatch,
    val status: DownloadStatus,
    val progress: CatalogDownloadProgress? = null,
    val waitReason: String? = null,
)

internal fun batchDownload(target: PendingBatch, workers: List<WorkInfo>): BatchDownload? {
    val active = workers.firstOrNull { it.state == WorkInfo.State.RUNNING }
        ?: workers.firstOrNull { !it.state.isFinished }
    if (active == null) {
        return if (workers.any { it.state == WorkInfo.State.FAILED }) BatchDownload(target, DownloadStatus.Failed)
            else null
    }
    val progress = CatalogDownloadProgress.from(active.progress)
    val wait = CatalogDownloadProgress.currentWait(active, progress)
    val status = if (active.state == WorkInfo.State.RUNNING && wait == null) DownloadStatus.Running
        else DownloadStatus.Queued
    return BatchDownload(target, status, progress, wait)
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
internal fun rememberBatchDownloads(binding: ClientEventBinding?): List<BatchDownload> {
    if (binding == null) return emptyList()
    val app = LocalContext.current.applicationContext
    return key(app, binding) {
        remember {
            val work = WorkManager.getInstance(app)
            val store = CollectionDownloadStore(app)
            val profile = binding.serverProfileId.value
            store.pendingBatches(profile, binding.userId.value).flatMapLatest { targets ->
                if (targets.isEmpty()) return@flatMapLatest flowOf(emptyList())
                combine(targets.map { target ->
                    val track = target.trackRef?.let { AutPlayRuntime.database(app).libraryDao().trackRef(it) }
                    val title = track?.takeIf { it.serverProfileId == profile && it.deletedAtMs == null }?.rawTitle
                    val named = target.copy(title = target.title ?: title)
                    work.getWorkInfosForUniqueWorkFlow(CatalogDownloadWorker.workName(target.operationId, true))
                        .map { workers -> batchDownload(named, workers) }
                }) { it.filterNotNull() }
            }.flowOn(Dispatchers.IO)
        }.collectAsStateWithLifecycle(initialValue = emptyList()).value
    }
}

@Composable
internal fun BatchDownloadCard(download: BatchDownload) {
    val target = download.target
    AutPlayCard(Modifier.testTag("download-batch-${target.operationId}")) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val kind = when (target.kind) {
                "release", "library_release" -> R.string.library_download_album
                "playlist" -> R.string.library_download_playlist
                "full-discography" -> R.string.library_download_discography
                else -> R.string.library_download_track
            }
            Text(target.title ?: stringResource(kind), style = MaterialTheme.typography.titleMedium)
            val stage = if (target.phone) R.string.catalog_download_artist_phone_working
                else R.string.catalog_download_artist_vault_label
            val status = download.waitReason?.let(::catalogWaitLabel) ?: download.status.label
            Text(stringResource(stage) + " · " + stringResource(status), style = MaterialTheme.typography.bodyMedium)
            val progress = download.progress
            val label = MaterialTheme.typography.labelMedium
            if (progress?.phase == "discovery") {
                Text(stringResource(R.string.download_catalog_found, progress.total), style = label)
            } else if (progress != null && progress.total > 0 && progress.phase in listOf("inspect", "preview")) {
                Text(stringResource(R.string.download_catalog_checked, progress.processed, progress.total), style = label)
            } else if (progress != null && progress.total > 0) {
                Text(stringResource(R.string.download_catalog_processed, progress.processed, progress.total), style = label)
                progress.savedFraction?.let { fraction ->
                    LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}
