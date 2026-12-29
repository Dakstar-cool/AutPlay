package app.autplay.ui.downloads

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.Alignment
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
import kotlinx.coroutines.flow.map
import app.autplay.application.download.DownloadIntentPresentation
import app.autplay.application.download.DownloadPresentationAction
import app.autplay.application.download.allowedDownloadPresentationActions
import app.autplay.ui.AutPlayCard
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayIconButton
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.settings.MeteredDownloadsSwitch
import app.autplay.ui.settings.SettingsHint
import app.autplay.ui.settings.SettingsPageSurface

internal data class AudioSearchRow(val work: WorkInfo, val title: String?, val artist: String?)

@Composable
internal fun rememberAudioSearches(binding: ClientEventBinding?): List<AudioSearchRow> {
    if (binding == null) return emptyList()
    // Discard the previous account's rows immediately, before the next flow emits.
    return androidx.compose.runtime.key(binding) {
        val context = LocalContext.current
        val rows by remember(context, binding) {
            WorkManager.getInstance(context).getWorkInfosByTagFlow(TrackAudioRecoveryWork.accountTag(binding)).map { jobs ->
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
        }.collectAsStateWithLifecycle(initialValue = emptyList())
        rows
    }
}

internal data class DownloadsUiActions(
    val play: (DownloadIntentPresentation) -> Unit = {},
    val cancel: (DownloadIntentPresentation) -> Unit = {},
    val retry: (DownloadIntentPresentation) -> Unit = {},
    val downloadSelected: () -> Unit = {},
    val setMetered: (Boolean) -> Unit = {},
    val controlArtist: (ArtistDownloadTarget, ArtistDownloadCommand) -> Unit = { _, _ -> },
    val pendingArtistCommands: Set<String> = emptySet(),
    val failedArtistCommands: Set<String> = emptySet(),
)

@androidx.media3.common.util.UnstableApi
@Composable
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
internal fun DownloadsScreen(
    downloads: List<DownloadIntentPresentation>,
    pendingIntentId: String?,
    canDownloadSelected: Boolean,
    actions: DownloadsUiActions,
    contentPadding: PaddingValues,
    activeArtistDownloads: List<ActiveArtistDownload> = emptyList(),
    openArtistDownload: (ActiveArtistDownload) -> Unit = {},
    recoveryBinding: ClientEventBinding? = null,
    batches: List<BatchDownload> = emptyList(),
    downloadOnMeteredNetwork: Boolean = false,
) {
    val context = LocalContext.current
    val animations = app.autplay.ui.rememberInterfaceAnimationsEnabled()
    val preparing = hasUnlistedRequest(LocalPreparingDownloads.current, batches)
    val media = remember(context) { MediaDownloadComponents.get(context) }
    val manager = media.downloadManager
    val work = remember(context) { WorkManager.getInstance(context) }
    val audioSearches = rememberAudioSearches(recoveryBinding)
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
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item("download-network") {
            SettingsPageSurface {
                MeteredDownloadsSwitch(downloadOnMeteredNetwork, actions.setMetered)
                if (unmet != 0 && downloads.any { it.state == "QUEUED" || it.state == "REQUESTED" }) {
                    val needsNetwork = unmet and Requirements.NETWORK != 0
                    SettingsHint(stringResource(if (needsNetwork) R.string.download_wait_network else R.string.download_wait_unmetered))
                }
            }
        }
        if (activeArtistDownloads.isNotEmpty()) item("active-artist-heading") {
            Text(stringResource(if (activeArtistDownloads.any { it.failed }) R.string.library_download_discographies
                else R.string.download_artist_active), style = MaterialTheme.typography.titleLarge)
        }
        items(activeArtistDownloads, key = { it.target.operationId }) { download ->
            AutPlayCard(onClick = { openArtistDownload(download) }) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(download.target.title ?: stringResource(R.string.catalog_download_artist),
                        style = MaterialTheme.typography.titleMedium)
                    if (download.failed) {
                        Text(stringResource(R.string.library_download_failed), color = MaterialTheme.colorScheme.error)
                        return@Column
                    }
                    val progress = download.progress
                    app.autplay.ui.discographySummary(progress)?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    val cancelling = download.target.cancelling || progress?.phase == "cancelling"
                    if (!cancelling && !download.target.paused && download.waitReason != null) {
                        Text(stringResource(catalogWaitLabel(download.waitReason)), style = MaterialTheme.typography.bodyMedium)
                        if (progress != null && progress.sourceTotal > 0) {
                            Text(stringResource(R.string.download_catalog_sources_checked, progress.sourceProcessed, progress.sourceTotal),
                                style = MaterialTheme.typography.labelMedium)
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
                    if (estimate != null) Text(estimate, style = MaterialTheme.typography.labelMedium)
                    val fraction = progress?.savedFraction
                    if (fraction != null) LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
                    else if (!download.target.paused && animations) LinearProgressIndicator(Modifier.fillMaxWidth())
                    val canControl = download.target.operationId !in actions.pendingArtistCommands
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
        if (preparing) item("downloads-preparing") {
            Text(stringResource(R.string.library_download_preparing), style = MaterialTheme.typography.bodyMedium)
        }
        items(batches, key = { "batch-${it.target.operationId}" }) { BatchDownloadCard(it) }
        items(audioSearches, key = { it.work.id.toString() }) { search ->
            DownloadTrackCard(
                title = search.title,
                artist = search.artist,
                status = stringResource(if (search.work.state == WorkInfo.State.RUNNING)
                    R.string.download_finding_track_audio else R.string.download_state_queued),
            ) {
                AutPlayIconButton(AutPlayIcon.Close, R.string.action_cancel,
                    onClick = { work.cancelWorkById(search.work.id) })
            }
        }
        if (canDownloadSelected) item("downloads-selected") {
            Button(
                modifier = Modifier.fillMaxWidth().testTag("download-selected"),
                onClick = actions.downloadSelected,
            ) { Text(stringResource(R.string.download_selected_track)) }
        }
        if (!preparing && downloads.isEmpty() && activeArtistDownloads.isEmpty() && batches.isEmpty() && audioSearches.isEmpty()) {
            item("downloads-empty") {
                Column(Modifier.fillMaxWidth().padding(vertical = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    SettingsHint(stringResource(R.string.downloads_empty))
                }
            }
        }
        items(downloads, key = DownloadIntentPresentation::stableId) { download ->
            val allowed = allowedDownloadPresentationActions(download.state)
            val pending = pendingIntentId == download.stableId
            val file = if (download.state == "DOWNLOADING") transfers[download.transferId] else null
            DownloadTrackCard(
                title = download.title,
                artist = download.artist ?: stringResource(R.string.library_unknown_artist),
                status = downloadStateText(download.state),
                modifier = Modifier.testTag("download-${download.stableId}"),
                estimate = file?.let { downloadWaitText(transferWaitMinutes(listOf(it))) },
                fraction = file?.fraction?.toFloat(),
                failure = download.failureCode?.let { downloadFailureText(it) },
            ) {
                if (DownloadPresentationAction.PLAY in allowed) {
                    AutPlayIconButton(AutPlayIcon.Play, R.string.action_play,
                        modifier = Modifier.testTag("download-play-${download.stableId}"),
                        enabled = !pending, onClick = { actions.play(download) })
                }
                if (DownloadPresentationAction.RETRY in allowed) {
                    AutPlayIconButton(AutPlayIcon.Sync, R.string.action_retry,
                        modifier = Modifier.testTag("download-retry-${download.stableId}"),
                        enabled = !pending, onClick = { actions.retry(download) })
                }
                if (DownloadPresentationAction.CANCEL in allowed) {
                    AutPlayIconButton(AutPlayIcon.Close, R.string.action_cancel,
                        modifier = Modifier.testTag("download-cancel-${download.stableId}"),
                        enabled = !pending, onClick = { actions.cancel(download) })
                }
            }
        }
    }
}

@Composable
private fun DownloadTrackCard(
    title: String?,
    artist: String?,
    status: String,
    modifier: Modifier = Modifier,
    estimate: String? = null,
    fraction: Float? = null,
    failure: String? = null,
    action: @Composable () -> Unit,
) {
    AutPlayCard(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title ?: stringResource(R.string.track_untitled), style = MaterialTheme.typography.titleMedium)
                    if (artist != null) {
                        Text(artist, style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText)
                    }
                    Text(if (estimate == null) status else "$status · $estimate", style = MaterialTheme.typography.labelMedium)
                }
                action()
            }
            if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            if (failure != null) Text(failure, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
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
    pendingDownloadLabel(state) ?: when (state) {
        "COMPLETED" -> R.string.music_saved_offline
        "FAILED" -> R.string.library_download_failed
        "CANCELLED", "CANCELED" -> R.string.library_download_cancelled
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
