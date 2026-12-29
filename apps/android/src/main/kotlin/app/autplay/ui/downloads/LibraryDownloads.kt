package app.autplay.ui.downloads

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import app.autplay.R
import app.autplay.application.download.DownloadIntentPresentation
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayIconButton
import app.autplay.ui.AutPlayPlatformIcon

internal enum class DownloadStatus(@StringRes val label: Int, val icon: AutPlayIcon) {
    Running(R.string.download_state_downloading, AutPlayIcon.Sync),
    Finding(R.string.download_finding_track_audio, AutPlayIcon.Sync),
    Requested(R.string.download_state_requested, AutPlayIcon.Timer),
    Queued(R.string.download_state_queued, AutPlayIcon.Timer),
    Cancelling(R.string.download_catalog_cancelling, AutPlayIcon.Timer),
    Paused(R.string.download_state_paused, AutPlayIcon.Pause),
    Failed(R.string.library_download_failed, AutPlayIcon.Info),
}

internal fun ActiveArtistDownload.status(): DownloadStatus = when {
    target.cancelling || progress?.phase == "cancelling" -> DownloadStatus.Cancelling
    target.paused -> DownloadStatus.Paused
    failed -> DownloadStatus.Failed
    running && waitReason == null -> DownloadStatus.Running
    else -> DownloadStatus.Queued
}

internal fun hasUnlistedRequest(preparing: Set<String>, batches: List<BatchDownload>): Boolean =
    preparing.any { id -> batches.none { it.target.trackRef == id } }

private fun priority(state: String) = when (state) {
    "DOWNLOADING" -> 3
    "REQUESTED", "QUEUED" -> 2
    "PAUSED" -> 1
    else -> 0
}

/** Retry updates an existing intent. Prefer live work, then the latest update, keeping creation order on ties. */
internal fun <T : Any> Iterable<T>.currentDownloadsByTrack(
    track: (T) -> String, state: (T) -> String, updated: (T) -> Long,
): Map<String, T> {
    val result = mutableMapOf<String, T>()
    for (item in this) {
        val id = track(item)
        val old = result[id]
        if (old != null) {
            val rank = priority(state(item)).compareTo(priority(state(old)))
            if (rank < 0 || (rank == 0 && updated(item) <= updated(old))) continue
        }
        result[id] = item
    }
    return result
}

internal fun List<DownloadIntentPresentation>.currentDownloadsByTrack() =
    currentDownloadsByTrack({ it.localUserTrackRefId }, { it.state }, { it.updatedAtMs })

/** Finished transfers leave the arrow plain. */
internal fun libraryDownloadStatus(
    tracks: Collection<DownloadIntentPresentation>,
    preparing: Set<String>,
    batches: List<BatchDownload>,
    artists: List<ActiveArtistDownload>,
    recoveries: List<WorkInfo.State> = emptyList(),
): DownloadStatus? {
    val states = mutableSetOf<DownloadStatus>()
    for (track in tracks) {
        when (track.state) {
            "DOWNLOADING" -> return DownloadStatus.Running
            "REQUESTED" -> states += DownloadStatus.Requested
            "QUEUED" -> states += DownloadStatus.Queued
            "PAUSED" -> states += DownloadStatus.Paused
            "FAILED" -> states += DownloadStatus.Failed
        }
    }
    if (hasUnlistedRequest(preparing, batches)) states += DownloadStatus.Requested
    for (job in recoveries) {
        if (!job.isFinished) states += if (job == WorkInfo.State.RUNNING) DownloadStatus.Finding else DownloadStatus.Queued
    }
    batches.mapTo(states) { it.status }
    artists.mapTo(states) { it.status() }
    return states.minOrNull()
}

internal val LocalLibraryDownloadStatus = compositionLocalOf<DownloadStatus?> { null }

@Composable
internal fun LibraryDownloadsButton(artistCount: Int, onClick: () -> Unit) {
    val status = LocalLibraryDownloadStatus.current ?: DownloadStatus.Running.takeIf { artistCount > 0 }
    val label = status?.let { stringResource(it.label) }
    Box {
        AutPlayIconButton(AutPlayIcon.Download, R.string.nav_downloads, onClick,
            modifier = Modifier.testTag("library-downloads").semantics {
                if (label != null) {
                    stateDescription = label
                    liveRegion = LiveRegionMode.Polite
                }
            })
        if (status != null) {
            val colors = MaterialTheme.colorScheme
            val error = status == DownloadStatus.Failed
            AutPlayPlatformIcon(status.icon, null,
                Modifier.align(Alignment.TopEnd).padding(2.dp)
                    .background(if (error) colors.error else colors.primary, CircleShape)
                    .padding(2.dp).size(14.dp),
                tint = if (error) colors.onError else colors.onPrimary)
        }
    }
}
