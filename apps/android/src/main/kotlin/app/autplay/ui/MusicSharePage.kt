package app.autplay.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.work.WorkInfo
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.library.MusicShare
import app.autplay.application.library.MusicShareDownload
import app.autplay.application.library.MusicShareLink
import app.autplay.application.library.MusicShareTrack
import app.autplay.application.library.downloadSharedTrack
import app.autplay.application.library.load
import app.autplay.application.sync.ClientEventBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun MusicSharePage(link: MusicShareLink, binding: ClientEventBinding?, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize().testTag("music-share-page")) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                TextButton(onClick = onClose, modifier = Modifier.padding(start = 8.dp)) {
                    Text(stringResource(R.string.action_back))
                }
                var attempt by remember(link) { mutableIntStateOf(0) }
                var document by remember(link) { mutableStateOf<MusicShare?>(null) }
                var failed by remember(link, attempt) { mutableStateOf(false) }
                LaunchedEffect(link, attempt) {
                    try {
                        document = link.load()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        failed = true
                    }
                }
                val loaded = document
                if (loaded != null) {
                    key(link, binding) { MusicShareTracklist(link, loaded, binding) }
                } else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (failed) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.music_share_open_failed))
                        TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.action_retry)) }
                    } else CircularProgressIndicator()
                }
            }
        }
    }
}

@Composable
private fun MusicShareTracklist(link: MusicShareLink, document: MusicShare, binding: ClientEventBinding?) {
    val multipleDiscs = document.tracks.map { it.disc ?: 1 }.distinct().size > 1
    val cover = rememberArtworkPainter(rememberCatalogBitmap(document.coverId, discogs = document.discogs))
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp, top = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("release") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                AutPlayArtwork(document.title, size = 124.dp, painter = cover)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(document.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                    document.artist?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                    Text(stringResource(if (document.single) R.string.music_share_single else R.string.music_share_album_type),
                        style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        if (binding == null) item("connect") {
            Text(stringResource(R.string.music_share_download_connect))
        }
        itemsIndexed(document.tracks, key = { index, _ -> index }) { index, track ->
            val number = track.position ?: (index + 1).toString()
            val disc = track.disc ?: 1
            if (multipleDiscs && (index == 0 || (document.tracks[index - 1].disc ?: 1) != disc)) {
                Text(stringResource(R.string.album_disc_heading, disc), Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleSmall)
            }
            SharedMusicTrackRow(link, binding, track, if (multipleDiscs) "$disc.$number" else number,
                index, document.title, cover)
        }
    }
}

@Composable
private fun SharedMusicTrackRow(
    link: MusicShareLink,
    binding: ClientEventBinding?,
    track: MusicShareTrack,
    number: String,
    index: Int,
    title: String,
    cover: Painter?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var searching by remember { mutableStateOf(false) }
    var failure by remember { mutableIntStateOf(0) }
    var request by remember { mutableStateOf<MusicShareDownload?>(null) }
    val profile = binding?.serverProfileId?.value
    val downloadStatus = sharedMusicDownloadStatus(request, profile)
    val status = when {
        searching -> R.string.download_finding_track_audio
        failure != 0 -> failure
        else -> downloadStatus
    }
    Column {
        CollectionTrackRow(number, track.title, track.artist, track.durationMs,
            onPlay = null, "shared-music-track-$index", albumTitle = title, artwork = cover,
            status = status?.let { stringResource(it) }, showUnavailable = false)
        val finished = status in setOf(R.string.music_share_download_failed, R.string.music_share_audio_not_found)
        TextButton(
            enabled = binding != null && !searching && (request == null || finished),
            modifier = Modifier.testTag("shared-music-download-$index"),
            onClick = {
                if (binding != null) {
                    searching = true
                    failure = 0
                    request = null
                    scope.launch {
                        try {
                            request = downloadSharedTrack(context, binding, link, track)
                            if (request == null) failure = R.string.music_share_audio_not_found
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failure = R.string.music_share_download_failed
                        } finally {
                            searching = false
                        }
                    }
                }
            },
        ) { Text(stringResource(R.string.music_download_track)) }
    }
}

@Composable
private fun sharedMusicDownloadStatus(request: MusicShareDownload?, profile: String?): Int? {
    val context = LocalContext.current
    if (profile == null) return null
    return when (request) {
        is MusicShareDownload.Vault -> {
            val state by remember(context, request, profile) {
                AutPlayRuntime.database(context).localAudioDao()
                    .observeLatestDownloadIntent(profile, listOf(request.intentId))
            }.collectAsState(initial = null)
            musicDownloadState(state?.state)
        }
        is MusicShareDownload.Internet -> {
            val state by remember(context, profile, request) {
                observeInternetMusicWork(context, profile, request.searchId, request.candidateId)
            }.collectAsState(initial = InternetMusicWorkStatus())
            if (state.states.contains(WorkInfo.State.FAILED) && state.states.all { it.isFinished }) {
                R.string.music_share_audio_not_found
            } else if (state.states.contains(WorkInfo.State.CANCELLED) && state.states.all { it.isFinished }) {
                R.string.music_share_download_failed
            } else if (state.downloadState == null) R.string.download_finding_track_audio
            else musicDownloadState(state.downloadState)
        }
        null -> null
    }
}

private fun musicDownloadState(state: String?): Int = when (state) {
    "COMPLETED" -> R.string.home_downloaded_tracks
    "FAILED", "CANCELLED", "CANCELED" -> R.string.music_share_download_failed
    "DOWNLOADING" -> R.string.download_state_downloading
    else -> R.string.download_state_queued
}
