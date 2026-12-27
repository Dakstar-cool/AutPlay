package app.autplay.ui

import androidx.compose.ui.draw.drawWithContent
import app.autplay.data.network.SearchTiming

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.key as rowKey
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.server.InternetMusicCandidate
import app.autplay.application.server.InternetMetadataDiscoveryPort
import app.autplay.application.server.InternetMusicSearch
import app.autplay.application.server.InternetSourceSearchSession
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.work.InternetMusicWork
import app.autplay.ui.downloads.DownloadProgressRing
import app.autplay.ui.downloads.liveTransferProgress
import app.autplay.ui.downloads.progressPercent
import app.autplay.ui.downloads.transferredSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf

private data class InternetSourceRequestKey(val query: String, val request: Int, val kind: LibrarySearchKind,
    val profile: String?, val user: String?, val device: String?, val contextId: String?, val fromSearchBar: Boolean,
    val searchBarClient: SearchBarClient?)

/** One remote image per candidate in this search. Never cache another row's fallback as its own art. */
private class SearchCover(val candidateId: String) {
    private val lock = Mutex()
    var image by mutableStateOf<Bitmap?>(null)
        private set
    var missed by mutableStateOf<String?>(null)
        private set

    suspend fun load(
        client: InternetMetadataDiscoveryPort,
        slots: Semaphore,
        visible: () -> Boolean,
        receipt: () -> String,
    ) {
        while (image == null) {
            // Gate admission on visibility. Scrolling cannot cancel a fetch already in progress.
            snapshotFlow { visible() && missed != receipt() }.first { it }
            lock.withLock {
                // Both the original row and a version may be awaiting this same image.
                if (image != null || missed == receipt() || !visible()) return@withLock
                slots.withPermit {
                    if (!visible()) return@withPermit
                    val requested = receipt()
                    image = try {
                        val bytes = client.internetSearchCover(requested, candidateId)
                        withContext(Dispatchers.Default) { bytes?.let { decodeCover(it, 262_144) } }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        null
                    }
                    // A missed preview can try once more when the final receipt arrives.
                    if (image == null) missed = requested
                }
            }
        }
    }
}

@Composable
internal fun InternetMusicSearchSection(query: String, request: Int, kind: LibrarySearchKind = LibrarySearchKind.All,
    catalogueContextId: String? = null, session: InternetMusicUiSession? = LocalInternetMusicSession.current,
    fromSearchBar: Boolean = false,
    searchBarClient: SearchBarClient? = null,
    onCatalogueContextExpired: (() -> Unit)? = null,
    vaultTracks: List<VaultSearchUiItem> = emptyList(),
    onPlayVault: ((String) -> Unit)? = null,
    onPlayAcquired: ((String) -> Unit)? = null,
    onPlaylistTrack: ((String) -> Unit)? = null,
    onOpenCatalog: ((app.autplay.ui.core.DetailTarget) -> Unit)? = null) {
    if (kind == LibrarySearchKind.Artist || kind == LibrarySearchKind.Album) {
        InternetMetadataDiscoverySection(query, kind, request, session, onPlaylistTrack, onOpenCatalog = onOpenCatalog)
        return
    }
    val context = LocalContext.current
    val settings = if (session == null && searchBarClient == null) {
        remember { applicationNonSecretSettingsStore(context).settings }.collectAsState(initial = null).value
    } else null
    val binding = if (session != null) session.binding else searchBarClient?.binding
    val profile = binding?.serverProfileId ?: settings?.activeServerProfileId
    val user = binding?.userId ?: settings?.activeUserId
    val device = binding?.deviceId ?: settings?.deviceId
    val key = InternetSourceRequestKey(query.trim().take(200), request, kind, profile?.value, user?.value, device?.value,
        catalogueContextId, fromSearchBar && catalogueContextId == null, searchBarClient)
    val currentKey by rememberUpdatedState(key)
    val searchSession = remember(key) { InternetSourceSearchSession(key.query, catalogueContextId) }
    var attempt by remember(key) { mutableStateOf(searchSession.current) }
    // WorkManager identifies a selection by the receipt used at the time of the tap.
    // Retain it when the final page or a transport retry replaces the preview.
    val selections = remember(key, attempt.operationId) { mutableStateMapOf<String, String>() }
    var result by remember(key) { mutableStateOf<InternetMusicSearch?>(null) }
    var coverClient by remember(key) { mutableStateOf<InternetMetadataDiscoveryPort?>(null) }
    var loading by remember(key) { mutableStateOf(false) }
    var failure by remember(key) { mutableStateOf<String?>(null) }
    fun retrySearch(terminal: Boolean) {
        result = null; failure = null; loading = true
        attempt = if (terminal) searchSession.retryTerminalAcquisition() else searchSession.retryTransport()
    }
    LaunchedEffect(key, attempt) {
        val expectedAttempt = attempt
        result = null
        failure = null
        loading = false
        if (profile == null || user == null || device == null || request == 0 || key.query.isBlank()) return@LaunchedEffect
        if (key.fromSearchBar) SearchTiming.mark("submit")
        loading = true
        try {
            val client = session?.client ?: searchBarClient?.get()
                ?: AutPlayRuntime.serverFeatures(context, ClientEventBinding(user, device, profile))
            fun accept(page: InternetMusicSearch) {
                if (currentKey == key && searchSession.accepts(expectedAttempt)) {
                    coverClient = client
                    result = page
                }
            }
            if (key.fromSearchBar) {
                SearchTiming.mark("client")
                client.internetSearchPages(expectedAttempt.query, expectedAttempt.operationId).collect { accept(it) }
            } else {
                accept(client.searchInternetMusic(expectedAttempt.query, expectedAttempt.operationId, expectedAttempt.catalogueContextId))
            }
        } catch (error: CancellationException) { throw error
        } catch (error: Exception) {
            if (currentKey == key && searchSession.accepts(expectedAttempt)) {
                result = null
                failure = catalogueErrorCode(error)
            }
        } finally { if (currentKey == key && searchSession.accepts(expectedAttempt)) loading = false }
    }
    Column(Modifier.fillMaxWidth().testTag("internet-music-results"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.music_internet_title), style = MaterialTheme.typography.titleLarge)
        when {
            profile == null -> Text(stringResource(R.string.music_need_server))
            loading && result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            failure != null -> {
                CatalogueErrorText(failure)
                if (failure == "music_catalogue_context_expired") {
                    TextButton(enabled = onCatalogueContextExpired != null, onClick = { onCatalogueContextExpired?.invoke() },
                        modifier = Modifier.testTag("catalogue-context-rehydrate")) {
                        Text(stringResource(R.string.music_catalogue_retry_selection))
                    }
                } else TextButton(onClick = { retrySearch(false) }, modifier = Modifier.testTag("source-http-retry")) {
                    Text(stringResource(R.string.music_retry))
                }
            }
            result?.candidates?.isEmpty() == true -> Text(stringResource(R.string.music_internet_empty))
        }
        result?.let { search ->
            val coverSlots = remember(key, search.id) { Semaphore(4) }
            // Rows in one search share artwork. Changing the owner or search drops this map.
            val covers = remember(key, search.id) { mutableMapOf<String, SearchCover>() }
            val client = coverClient
            search.candidates.forEach { candidate ->
                if (!search.complete && candidate.actionSearchId == null) {
                    AutPlayTrackRow(
                        title = candidate.title,
                        artist = candidate.artist,
                        trackId = null,
                        onPlay = null,
                        detail = "${candidate.provider} · ${candidate.durationMs / 60000}:${(candidate.durationMs / 1000 % 60).toString().padStart(2, '0')}",
                        modifier = Modifier.testTag("internet-preview-${candidate.id}"),
                    ) {}
                } else rowKey(key, search.id, candidate.id) {
                    val receipt = candidate.actionSearchId ?: search.id
                    var dialogReceipt by remember { mutableStateOf<String?>(null) }
                    val selectedReceipt = selections[candidate.id]
                    val workId = selectedReceipt ?: dialogReceipt ?: receipt
                    // Search-bar receipts are unique to this attempt. Until a tap there is no work for them.
                    val work = if (key.fromSearchBar && selectedReceipt == null && session?.work == null) {
                        InternetMusicWorkStatus()
                    } else {
                        remember(workId, session?.work) {
                            session?.work?.states(workId, candidate.id)
                                ?: profile?.let { observeInternetMusicWork(context, it.value, workId, candidate.id) }
                                ?: flowOf(InternetMusicWorkStatus())
                        }.collectAsState(initial = InternetMusicWorkStatus()).value
                    }
                    val active = work.states.any { !it.isFinished }
                    val completed = WorkInfo.State.SUCCEEDED in work.states
                    val failed = WorkInfo.State.FAILED in work.states && !completed
                    val downloading = work.downloadState in setOf("REQUESTED", "QUEUED", "DOWNLOADING")
                    val transfer = if (downloading || work.downloadState == "PAUSED") liveTransferProgress(work.transferId) else null
                    val status = when {
                        active -> stringResource(R.string.music_internet_adding)
                        downloading -> stringResource(R.string.music_device_downloading)
                        work.downloadState == "COMPLETED" -> stringResource(R.string.music_device_ready)
                        work.downloadState == "PAUSED" -> stringResource(R.string.music_device_paused)
                        work.downloadState == "FAILED" -> stringResource(R.string.music_device_failed)
                        completed -> stringResource(R.string.music_internet_added)
                        failed -> stringResource(R.string.music_internet_add_failed)
                        else -> null
                    }
                    val duration = "${candidate.durationMs / 60000}:${(candidate.durationMs / 1000 % 60).toString().padStart(2, '0')}"
                    val vaultTrack = remember(candidate, vaultTracks) { matchingVaultTrack(candidate, vaultTracks) }
                    val local = rememberTrackArtwork(vaultTrack?.localTrackId)
                    var visible by remember { mutableStateOf(false) }
                    val latestReceipt by rememberUpdatedState(receipt)
                    val own = covers.getOrPut(candidate.id) { SearchCover(candidate.id) }
                    val canLoad = local == null && key.fromSearchBar && client != null
                    val wantsCover = canLoad && candidate.hasCover
                    if (client != null && wantsCover) {
                        LaunchedEffect(client, own) {
                            own.load(client, coverSlots, { visible }) { latestReceipt }
                        }
                    }
                    // Only the final page can attest a relationship. A reference supplies artwork
                    // only, never the displayed track, download receipt or Vault match.
                    val original = candidate.originalCoverCandidateId?.takeIf { id ->
                        search.complete && canLoad && own.image == null && (!wantsCover || own.missed == receipt) &&
                            id != candidate.id && search.candidates.any { it.id == id && it.hasCover }
                    }?.let { id -> covers.getOrPut(id) { SearchCover(id) } }
                    if (original != null && client != null) {
                        LaunchedEffect(client, original) {
                            original.load(client, coverSlots, { visible }) { search.id }
                        }
                    }
                    val originalImage = original?.image
                    val coverState = when {
                        local != null || own.image != null -> "ready"
                        originalImage != null -> "original"
                        original != null && original.missed != search.id -> "pending"
                        wantsCover && own.missed != receipt -> "pending"
                        else -> "missing"
                    }
                    val acquiredId = work.localTrackId
                    fun acquire(download: Boolean) {
                        val owner = profile ?: return
                        if (currentKey != key || result?.candidates?.none { it.id == candidate.id } != false) return
                        selections[candidate.id] = workId
                        if (session?.work != null) session.work.enqueue(owner.value, workId, candidate.id, download)
                        else InternetMusicWork.enqueue(context, owner.value, workId, candidate.id, download)
                    }
                    val canDownload = !active && !failed && !downloading && work.downloadState !in setOf("COMPLETED", "PAUSED") && profile != null
                    if (dialogReceipt != null) DownloadDestinationDialog(onDismiss = { dialogReceipt = null }) { alsoOnPhone ->
                        dialogReceipt = null
                        if (canDownload) acquire(alsoOnPhone)
                    }
                    val play: (() -> Unit)? = when {
                        vaultTrack != null && onPlayVault != null -> ({ onPlayVault(vaultTrack.id) })
                        acquiredId != null && onPlayAcquired != null -> ({ onPlayAcquired(acquiredId) })
                        else -> null
                    }
                    AutPlayTrackRow(
                        title = candidate.title,
                        artist = candidate.artist,
                        trackId = null,
                        searchArtwork = local ?: rememberArtworkPainter(own.image ?: originalImage),
                        usesOriginalCover = originalImage != null,
                        onPlay = play,
                        detail = listOfNotNull(candidate.provider, duration, status,
                            transfer?.let { it.fraction?.let { fraction -> progressPercent(fraction) } ?: transferredSize(it) }
                        ).joinToString(" · "),
                        emphasizeDetail = completed && !active && !downloading && work.downloadState !in setOf("FAILED", "PAUSED"),
                        modifier = Modifier.onVisibilityChanged(minFractionVisible = 0.01f) { visible = it }
                            .testTag("internet-cover-$coverState-${candidate.id}")
                            .then(if (SearchTiming.enabled && search.candidates.first() == candidate) {
                                Modifier.drawWithContent {
                                    drawContent()
                                    SearchTiming.mark(if (search.complete) "draw_final" else "draw_preview")
                                }
                            } else Modifier)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    ) {
                        if (completed && !active && work.downloadState == null) {
                            AutPlayPlatformIcon(AutPlayIcon.Check, stringResource(R.string.music_internet_added),
                                Modifier.size(20.dp).testTag("source-ready-${candidate.id}"), tint = AutPlayTokens.colors.success)
                        }
                        Box(Modifier.size(48.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                            when {
                                active || downloading || work.downloadState == "PAUSED" ->
                                    DownloadProgressRing(transfer?.fraction, Modifier.size(38.dp).testTag("source-progress-${candidate.id}"),
                                        running = active || work.downloadState == "DOWNLOADING",
                                        paused = work.downloadState == "PAUSED")
                                work.downloadState == "COMPLETED" -> AutPlayPlatformIcon(AutPlayIcon.Downloaded, stringResource(R.string.music_saved_offline),
                                    Modifier.size(25.dp).testTag("source-ready-${candidate.id}"), tint = MaterialTheme.colorScheme.primary)
                                else -> IconButton(enabled = canDownload, onClick = { dialogReceipt = workId },
                                    modifier = Modifier.testTag("source-download-${candidate.id}")) {
                                    AutPlayPlatformIcon(AutPlayIcon.Download, stringResource(R.string.music_add_download), Modifier.size(24.dp))
                                }
                            }
                        }
                        if (play != null) {
                            IconButton(onClick = play) {
                                AutPlayPlatformIcon(AutPlayIcon.Play, stringResource(R.string.library_play_track, candidate.title))
                            }
                        }
                        TrackActionsMenu(Modifier.testTag("source-actions-${candidate.id}")) { dismiss ->
                            DropdownMenuItem(text = { Text(stringResource(R.string.music_add_vault)) },
                                enabled = !active && !completed && !failed && profile != null, onClick = { dismiss(); acquire(false) })
                            DropdownMenuItem(text = { Text(stringResource(R.string.music_add_download)) },
                                enabled = canDownload, onClick = { dismiss(); acquire(true) })
                            if (failed) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.music_retry)) },
                                    modifier = Modifier.testTag("source-acquisition-retry"), onClick = {
                                        dismiss()
                                        retrySearch(true)
                                    })
                            }
                        }
                    }
                }
            }
            if (!search.complete) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("internet-search-pending"))
        }
    }
}

internal fun matchingVaultTrack(candidate: InternetMusicCandidate, tracks: List<VaultSearchUiItem>): VaultSearchUiItem? {
    fun key(text: String?) = text?.trim()?.replace(Regex("\\s+"), " ")?.lowercase(java.util.Locale.ROOT)
    if (candidate.durationMs <= 0 || candidate.title.isBlank() || candidate.artist.isBlank()) return null
    return tracks.singleOrNull { row ->
        val duration = row.durationMs ?: return@singleOrNull false
        row.playable && duration > 0 && kotlin.math.abs(duration - candidate.durationMs) <= 2_000 &&
            key(row.title) == key(candidate.title) && key(row.artist) == key(candidate.artist)
    }
}
