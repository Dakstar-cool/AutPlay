package app.autplay.ui.downloads

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.scheduler.Requirements
import app.autplay.download.MediaDownloadComponents
import app.autplay.download.ArtistDownloadTarget
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.autplay.R
import app.autplay.AutPlayRuntime
import app.autplay.application.sync.ClientEventBinding
import app.autplay.work.TrackAudioRecoveryWork
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import app.autplay.application.download.DownloadIntentPresentation
import app.autplay.application.download.DownloadPresentationAction
import app.autplay.application.download.allowedDownloadPresentationActions
import app.autplay.ui.AutPlayCard
import app.autplay.ui.AutPlayStateKind
import app.autplay.ui.AutPlayStateSurface
import app.autplay.ui.AutPlayTokens

private data class AudioSearchRow(val work: WorkInfo, val title: String?, val artist: String?)

internal data class DownloadsUiActions(
    val play: (DownloadIntentPresentation) -> Unit = {},
    val cancel: (DownloadIntentPresentation) -> Unit = {},
    val retry: (DownloadIntentPresentation) -> Unit = {},
    val downloadSelected: () -> Unit = {},
    val allowMetered: () -> Unit = {},
    val controlArtist: (ArtistDownloadTarget, ArtistDownloadCommand) -> Unit = { _, _ -> },
    val pendingArtistCommands: Set<String> = emptySet(),
    val failedArtistCommands: Set<String> = emptySet(),
)

@androidx.media3.common.util.UnstableApi
@Composable
internal fun DownloadsScreen(
    downloads: List<DownloadIntentPresentation>,
    pendingIntentId: String?,
    canDownloadSelected: Boolean,
    actions: DownloadsUiActions,
    contentPadding: PaddingValues,
    activeArtistDownloads: List<ActiveArtistDownload> = emptyList(),
    openArtistDownload: (ActiveArtistDownload) -> Unit = {},
    recoveryBinding: ClientEventBinding? = null,
) {
    val context = LocalContext.current
    val media = remember(context) { MediaDownloadComponents.get(context) }
    val manager = media.downloadManager
    val work = remember(context) { WorkManager.getInstance(context) }
    val audioSearches by remember(work, recoveryBinding) {
        recoveryBinding?.let { binding ->
            work.getWorkInfosByTagFlow(TrackAudioRecoveryWork.accountTag(binding)).map { jobs ->
                val active = jobs.filter { !it.state.isFinished }.mapNotNull { job ->
                    job.tags.firstOrNull { it.startsWith(TrackAudioRecoveryWork.TRACK_TAG) }
                        ?.removePrefix(TrackAudioRecoveryWork.TRACK_TAG)?.let { it to job }
                }
                val library = AutPlayRuntime.database(context).libraryDao()
                active.mapNotNull { (id, job) ->
                    val track = library.trackRef(id)?.takeIf { it.serverProfileId == binding.serverProfileId.value }
                        ?: return@mapNotNull null
                    AudioSearchRow(job, track.rawTitle, track.rawArtist)
                }
            }
        } ?: flowOf(emptyList())
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val transfers by media.transferProgress.collectAsStateWithLifecycle()
    var unmet by remember(manager) { mutableIntStateOf(manager.notMetRequirements) }
    DisposableEffect(manager) {
        val listener = object : DownloadManager.Listener {
            override fun onRequirementsStateChanged(manager: DownloadManager, requirements: Requirements, notMetRequirements: Int) {
                unmet = notMetRequirements
            }
        }
        manager.addListener(listener)
        unmet = manager.notMetRequirements
        onDispose { manager.removeListener(listener) }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("downloads-list"),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding() + 16.dp,
            bottom = contentPadding.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (activeArtistDownloads.isNotEmpty()) item("active-artist-heading") {
            Text(stringResource(R.string.download_artist_active), style = MaterialTheme.typography.titleLarge)
        }
        items(activeArtistDownloads, key = { it.target.operationId }) { download ->
            AutPlayCard(onClick = { openArtistDownload(download) }) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(download.target.title ?: stringResource(R.string.catalog_download_artist),
                        style = MaterialTheme.typography.titleMedium)
                    val progress = download.progress
                    app.autplay.ui.discographySummary(progress)?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    val cancelling = download.target.cancelling || progress?.phase == "cancelling"
                    if (!cancelling && !download.target.paused && download.waitReason != null) {
                        Text(stringResource(catalogWaitLabel(download.waitReason)))
                        if (progress != null && progress.sourceTotal > 0) {
                            Text(stringResource(R.string.download_catalog_sources_checked, progress.sourceProcessed, progress.sourceTotal))
                        }
                    }
                    val label = if (cancelling) stringResource(R.string.download_catalog_cancelling)
                    else if (download.target.paused) app.autplay.ui.pausedCatalogLabel(progress) else when (progress?.phase) {
                        "discovery" -> stringResource(R.string.download_catalog_found, progress.total)
                        "inspect", "preview" -> stringResource(R.string.download_catalog_checked, progress.processed, progress.total)
                        "downloading", "complete" -> stringResource(R.string.download_catalog_processed, progress.processed, progress.total)
                        else -> stringResource(if (download.running) R.string.music_downloading else R.string.download_state_queued)
                    }
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                    val estimate = collectionWaitLabel(download.target.operationId,
                        progress?.waitSample(download.waitReason).takeUnless { download.target.paused || cancelling })
                    if (estimate != null) Text(estimate, style = MaterialTheme.typography.bodyMedium)
                    val fraction = progress?.savedFraction
                    if (fraction != null) androidx.compose.material3.LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
                    else if (!download.target.paused) androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
                    val canControl = download.target.operationId !in actions.pendingArtistCommands
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (download.target.paused) {
                            OutlinedButton(modifier = Modifier.testTag("discography-resume-${download.target.operationId}"), enabled = canControl, onClick = {
                                actions.controlArtist(download.target, ArtistDownloadCommand.Resume)
                            }) { Text(stringResource(R.string.action_continue)) }
                        } else if (!cancelling) {
                            OutlinedButton(modifier = Modifier.testTag("discography-pause-${download.target.operationId}"), enabled = canControl && progress != null, onClick = {
                                actions.controlArtist(download.target, ArtistDownloadCommand.Pause)
                            }) { Text(stringResource(R.string.action_pause)) }
                        }
                        OutlinedButton(modifier = Modifier.testTag("discography-cancel-${download.target.operationId}"), enabled = canControl, onClick = {
                            actions.controlArtist(download.target, ArtistDownloadCommand.Cancel)
                        }) { Text(stringResource(R.string.action_cancel)) }
                    }
                    if (download.target.operationId in actions.failedArtistCommands) {
                        Text(stringResource(R.string.download_artist_command_failed), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
        items(audioSearches, key = { it.work.id.toString() }) { search ->
            AutPlayCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(search.title ?: stringResource(R.string.track_untitled), style = MaterialTheme.typography.titleMedium)
                    search.artist?.let { Text(it) }
                    Text(stringResource(if (search.work.state == WorkInfo.State.RUNNING) {
                        R.string.download_finding_track_audio
                    } else {
                        R.string.download_state_queued
                    }))
                    OutlinedButton(onClick = { work.cancelWorkById(search.work.id) }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            }
        }
        item("downloads-selected") {
            Button(
                modifier = Modifier.fillMaxWidth().testTag("download-selected"),
                enabled = canDownloadSelected,
                onClick = actions.downloadSelected,
            ) { Text(stringResource(R.string.download_selected_track)) }
        }
        val waiting = downloads.any { it.state == "QUEUED" || it.state == "REQUESTED" }
        if (waiting && unmet != 0) item("download-network") {
            Column {
                val needsNetwork = unmet and Requirements.NETWORK != 0
                Text(stringResource(if (needsNetwork) R.string.download_wait_network else R.string.download_wait_unmetered))
                if (!needsNetwork && unmet and Requirements.NETWORK_UNMETERED != 0) {
                    OutlinedButton(onClick = actions.allowMetered) { Text(stringResource(R.string.download_allow_metered)) }
                }
            }
        }
        if (downloads.isEmpty() && activeArtistDownloads.isEmpty() && audioSearches.isEmpty()) {
            item("downloads-empty") { AutPlayStateSurface(AutPlayStateKind.Empty, stringResource(R.string.downloads_empty)) }
        }
        items(downloads, key = DownloadIntentPresentation::stableId) { download ->
            val allowed = allowedDownloadPresentationActions(download.state)
            val pending = pendingIntentId == download.stableId
            AutPlayCard(modifier = Modifier.testTag("download-${download.stableId}")) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(download.title ?: stringResource(R.string.track_untitled), style = MaterialTheme.typography.titleMedium)
                    Text(download.artist ?: stringResource(R.string.library_unknown_artist), color = AutPlayTokens.colors.mutedText)
                    Text(downloadStateText(download.state), style = MaterialTheme.typography.labelMedium)
                    if (download.state == "DOWNLOADING") {
                        val file = transfers[download.transferId]
                        val estimate = downloadWaitText(transferWaitMinutes(listOf(file)))
                        if (estimate != null) Text(estimate, style = MaterialTheme.typography.labelMedium)
                        file?.fraction?.let { fraction ->
                            androidx.compose.material3.LinearProgressIndicator(
                                progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    download.failureCode?.let { Text(downloadFailureText(it), color = MaterialTheme.colorScheme.error) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (DownloadPresentationAction.PLAY in allowed) {
                            Button(
                                modifier = Modifier.testTag("download-play-${download.stableId}"),
                                enabled = !pending,
                                onClick = { actions.play(download) },
                            ) { Text(stringResource(R.string.action_play)) }
                        }
                        if (DownloadPresentationAction.RETRY in allowed) {
                            Button(
                                modifier = Modifier.testTag("download-retry-${download.stableId}"),
                                enabled = !pending,
                                onClick = { actions.retry(download) },
                            ) { Text(stringResource(R.string.action_retry)) }
                        }
                        if (DownloadPresentationAction.CANCEL in allowed) {
                            OutlinedButton(
                                modifier = Modifier.testTag("download-cancel-${download.stableId}"),
                                enabled = !pending,
                                onClick = { actions.cancel(download) },
                            ) { Text(stringResource(R.string.action_cancel)) }
                        }
                    }
                }
            }
        }
    }
}

@androidx.annotation.StringRes
internal fun catalogWaitLabel(reason: String): Int = when (reason) {
    "catalog_download_waiting_for_turn" -> R.string.download_catalog_wait_turn
    "music_catalogue_busy", "music_discovery_busy" -> R.string.download_catalog_wait_catalogue
    "music_queue_full" -> R.string.download_catalog_wait_queue
    "music_search_rate_limit" -> R.string.download_catalog_wait_limit
    "catalog_download_waiting_for_acquisition" -> R.string.download_catalog_wait_acquisition
    else -> R.string.download_catalog_waiting
}

@Composable
private fun downloadStateText(state: String): String = stringResource(
    when (state) {
        "REQUESTED" -> R.string.download_state_requested
        "QUEUED" -> R.string.download_state_queued
        "DOWNLOADING" -> R.string.download_state_downloading
        "PAUSED" -> R.string.download_state_paused
        "COMPLETED" -> R.string.download_state_completed
        "FAILED" -> R.string.download_state_failed
        "CANCELLED", "CANCELED" -> R.string.download_state_cancelled
        else -> R.string.download_state_unknown
    },
)

@Composable
private fun downloadFailureText(code: String): String = stringResource(
    when (code) {
        "STORAGE_FULL" -> R.string.download_failure_storage
        "AUTH_EXPIRED", "AUTHORIZATION_DENIED" -> R.string.download_failure_authorization
        "NOT_FOUND" -> R.string.download_failure_not_found
        "NETWORK", "HTTP_SERVER" -> R.string.download_failure_network
        "MALFORMED_MEDIA" -> R.string.download_failure_media
        else -> R.string.download_failure_unknown
    },
)
