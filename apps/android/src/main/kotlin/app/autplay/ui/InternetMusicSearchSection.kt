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
import androidx.compose.ui.semantics.SemanticsPropertyKey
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
        searchScope: CoroutineScope,
        visible: () -> Boolean,
        receipt: () -> String,
    ) {
        val row = currentCoroutineContext()
        while (image == null) {
            // Gate admission on visibility. Scrolling cannot cancel a fetch already in progress.
            snapshotFlow { visible() && missed != receipt() }.first { it }
            // Lazy rows can leave composition. Only the search owns an admitted transfer.
            searchScope.async {
                lock.withLock {
                    // Both the original row and a version may be awaiting this same image.
                    if (image != null || missed == receipt() || !row.isActive || !visible()) return@withLock
                    slots.withPermit {
                        if (!row.isActive || !visible()) return@withPermit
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
            }.await()
        }
    }
}

internal val InternetResultCount = SemanticsPropertyKey<Int>("InternetResultCount")
internal val InternetResultIndex = SemanticsPropertyKey<Int>("InternetResultIndex")

internal class InternetMusicRows(
    val keys: List<String>,
    val header: @Composable () -> Unit,
    val grouped: List<SearchTrackRow>?,
    val row: @Composable (Int) -> Unit,
) {
    val libraryRows = grouped?.filter { it.sources.isEmpty() }

    constructor(keys: List<String>, header: @Composable () -> Unit, row: @Composable (Int) -> Unit) :
        this(keys, header, null, row)
}

private data class DownloadChoice(val candidateId: String, val receipt: String)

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
    val rows = rememberInternetMusicRows(query, request, kind, catalogueContextId, session, fromSearchBar,
        searchBarClient, onCatalogueContextExpired, vaultTracks, onPlayVault, onPlayAcquired)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        rows.header()
        rows.keys.forEachIndexed { index, key -> rowKey(key) { Column { rows.row(index) } } }
    }
}

/** Keep the request, selected receipts and in-flight artwork alive while individual rows scroll away. */
@Composable
internal fun rememberInternetMusicRows(
    query: String, request: Int, kind: LibrarySearchKind,
    catalogueContextId: String? = null, session: InternetMusicUiSession? = LocalInternetMusicSession.current,
    fromSearchBar: Boolean = false,
    searchBarClient: SearchBarClient? = null,
    onCatalogueContextExpired: (() -> Unit)? = null,
    vaultTracks: List<VaultSearchUiItem> = emptyList(),
    onPlayVault: ((String) -> Unit)? = null,
    onPlayAcquired: ((String) -> Unit)? = null,
    localTracks: List<CoreTrackUiItem> = emptyList(),
    offlineTrackIds: Set<String> = emptySet(),
    serverLinkedTrackIds: Set<String> = emptySet(),
    onPlayLocal: ((String) -> Unit)? = null,
    onAddMatch: ((SearchTrackRow) -> Unit)? = null,
): InternetMusicRows {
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
    var firstPreview by remember(key, attempt) { mutableStateOf<InternetMusicSearch?>(null) }
    val firstDraw = remember(key, attempt) { CompletableDeferred<Unit>() }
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
                    if (key.fromSearchBar) SearchTiming.mark(if (page.complete) "accept_final" else "accept_preview")
                    if (result == null && !page.complete && page.candidates.isNotEmpty()) {
                        firstPreview = page
                        if (SearchTiming.enabled) SearchTiming.mark("first_count_" + page.candidates.size)
                    }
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
    // A frame tick may precede the lazy list's first draw. Coalesce only intermediate
    // pages until the row is drawn. A final page, failure or new request always wins.
    val visiblePage by remember(key, attempt) {
        derivedStateOf(referentialEqualityPolicy()) {
            val latest = result
            if (latest?.complete == false) firstPreview ?: latest else latest
        }
    }
    val search = visiblePage
    val awaitingDraw = search != null && firstPreview === search
    if (awaitingDraw) {
        LaunchedEffect(key, attempt) {
            // A restored scroll position can leave the first row off screen.
            withTimeoutOrNull(350L) { firstDraw.await() }
            firstPreview = null
        }
    }
    val grouped = remember(search, localTracks, vaultTracks, offlineTrackIds, serverLinkedTrackIds) {
        if (search == null) emptyList() else
            mergeSearchTracks(localTracks, vaultTracks, search.candidates, offlineTrackIds, serverLinkedTrackIds)
    }
    val sourceRows = grouped.filter { it.sources.isNotEmpty() }
    // The final page can prepend a provider. Remember the user's selection by its
    // own identity for this attempt, independently of the first preview row.
    val preferred = remember(key, attempt.operationId) { mutableStateListOf<SearchSourceKey>() }
    val candidates = sourceRows.map { it.source(preferred, selections.keys) }
    val pending = search?.complete == false
    val header: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().testTag("internet-music-results")
            .semantics { this[InternetResultCount] = candidates.size }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.music_internet_title), style = MaterialTheme.typography.titleLarge,
                modifier = if (pending) Modifier.testTag("internet-search-pending") else Modifier)
            when {
                profile == null -> Text(stringResource(R.string.music_need_server))
                loading && search == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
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
                search?.candidates?.isEmpty() == true -> Text(stringResource(R.string.music_internet_empty))
            }
        }
    }
    if (search == null) return InternetMusicRows(emptyList(), header) {}
    val coverSlots = remember(key, search.id) { Semaphore(4) }
    // A remeasure can briefly hide a row while the response is being decoded.
    // Cancel transfers with the search, not with a transient visibility change.
    val coverScope = rowKey(key, search.id) { rememberCoroutineScope() }
    val covers = remember(key, search.id) { mutableMapOf<String, SearchCover>() }
    val client = coverClient
    var dialog by remember(key, search.id) { mutableStateOf<DownloadChoice?>(null) }
    fun acquire(id: String, workId: String, download: Boolean) {
        val owner = profile ?: return
        if (currentKey != key || result?.candidates?.none { it.id == id } != false) return
        selections[id] = workId
        if (session?.work != null) session.work.enqueue(owner.value, workId, id, download)
        else InternetMusicWork.enqueue(context, owner.value, workId, id, download)
    }
    @Composable
    fun workFor(id: String, workId: String): InternetMusicWorkStatus {
        // A search-bar receipt is unique to this attempt. Until a tap there is no work for it.
        if (key.fromSearchBar && selections[id] == null && session?.work == null) return InternetMusicWorkStatus()
        return remember(workId, id, session?.work) {
            session?.work?.states(workId, id)
                ?: profile?.let { observeInternetMusicWork(context, it.value, workId, id) }
                ?: flowOf(InternetMusicWorkStatus())
        }.collectAsState(initial = InternetMusicWorkStatus()).value
    }
    dialog?.let { choice ->
        if (search.candidates.none { it.id == choice.candidateId }) {
            SideEffect { dialog = null }
        } else {
            val work = workFor(choice.candidateId, choice.receipt)
            DownloadDestinationDialog(onDismiss = { dialog = null }) { alsoOnPhone ->
                dialog = null
                if (work.canDownload()) acquire(choice.candidateId, choice.receipt, alsoOnPhone)
            }
        }
    }
    // Keep the row's key when switching between providers of this recording.
    val keys = remember(search, sourceRows) {
        val occurrences = mutableMapOf<String, Int>()
        sourceRows.map { row ->
            val candidate = row.sources.first()
            val occurrence = occurrences[candidate.id] ?: 0
            occurrences[candidate.id] = occurrence + 1
            "search:internet:${search.id}:$occurrence:${candidate.id}"
        }
    }
    return InternetMusicRows(keys, header, grouped) { index ->
        val candidate = candidates[index]
        val match = sourceRows[index]
        val libraryPlay = match.play(onPlayLocal, onPlayVault)
        val libraryStatus = match.tag?.let {
            stringResource(searchSourceLabel(match.offline, match.serverLinked, match.serverPlayable))
        }
        val title = match.local?.title ?: match.vault?.title ?: candidate.title
        val artist = match.local?.artist ?: match.vault?.artist ?: candidate.artist
        val firstRow = if (index == 0 && (awaitingDraw || SearchTiming.enabled)) {
            Modifier.drawWithContent {
                drawContent()
                if (SearchTiming.enabled) {
                    SearchTiming.mark(if (search.complete) "draw_final" else "draw_preview")
                    if (!search.complete) SearchTiming.mark("draw_count_" + candidates.size)
                }
                if (awaitingDraw) firstDraw.complete(Unit)
            }
        } else Modifier
        if (!search.complete && candidate.actionSearchId == null) {
            AutPlayTrackRow(
                title = title, artist = artist, trackId = match.trackId, onPlay = libraryPlay,
                detail = libraryStatus ?: "${candidate.provider} · ${candidate.durationMs / 60000}:${(candidate.durationMs / 1000 % 60).toString().padStart(2, '0')}",
                modifier = Modifier.testTag("internet-preview-${candidate.id}").then(firstRow),
            ) {
                if (libraryStatus != null && onAddMatch != null) AddToPlaylistMenu { onAddMatch(match) }
            }
        } else rowKey(key, search.id, candidate.id) {
            val receipt = candidate.actionSearchId ?: search.id
            val workId = selections[candidate.id] ?: receipt
            val work = workFor(candidate.id, workId)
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
            val local = rememberTrackArtwork(match.trackId)
            var visible by remember { mutableStateOf(false) }
            val latestReceipt by rememberUpdatedState(receipt)
            val own = covers.getOrPut(candidate.id) { SearchCover(candidate.id) }
            val canLoad = local == null && key.fromSearchBar && client != null
            val wantsCover = canLoad && candidate.hasCover
            if (client != null && wantsCover) {
                LaunchedEffect(client, own) {
                    own.load(client, coverSlots, coverScope, { visible }) { latestReceipt }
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
                    original.load(client, coverSlots, coverScope, { visible }) { search.id }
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
            val canDownload = profile != null && work.canDownload()
            val play: (() -> Unit)? = when {
                libraryPlay != null -> libraryPlay
                acquiredId != null && onPlayAcquired != null -> ({ onPlayAcquired(acquiredId) })
                else -> null
            }
            AutPlayTrackRow(
                title = title,
                artist = artist,
                trackId = null,
                searchArtwork = local ?: rememberArtworkPainter(own.image ?: originalImage),
                usesOriginalCover = originalImage != null,
                onPlay = play,
                detail = listOfNotNull(candidate.provider, duration, libraryStatus, status,
                    transfer?.let { it.fraction?.let { fraction -> progressPercent(fraction) } ?: transferredSize(it) }
                ).joinToString(" · "),
                emphasizeDetail = (match.offline || completed) && !active && !downloading && work.downloadState !in setOf("FAILED", "PAUSED"),
                modifier = Modifier.onVisibilityChanged(minFractionVisible = 0.01f) { visible = it }
                    .testTag("internet-cover-$coverState-${candidate.id}")
                    .then(firstRow)
                    .semantics { this[InternetResultIndex] = index; liveRegion = LiveRegionMode.Polite },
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
                        else -> IconButton(enabled = canDownload, onClick = { dialog = DownloadChoice(candidate.id, workId) },
                            modifier = Modifier.testTag("source-download-${candidate.id}")) {
                            AutPlayPlatformIcon(AutPlayIcon.Download, stringResource(R.string.music_add_download), Modifier.size(24.dp))
                        }
                    }
                }
                if (play != null) {
                    IconButton(onClick = play) {
                        AutPlayPlatformIcon(AutPlayIcon.Play, stringResource(R.string.library_play_track, title))
                    }
                }
                TrackActionsMenu(Modifier.testTag("source-actions-${candidate.id}")) { dismiss ->
                    if (libraryStatus != null && onAddMatch != null) {
                        AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.playlist_add_selected)) },
                            onClick = { dismiss(); onAddMatch(match) })
                    }
                    AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.music_add_vault)) },
                        enabled = !active && !completed && !failed && profile != null, onClick = { dismiss(); acquire(candidate.id, workId, false) })
                    AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.music_add_download)) },
                        enabled = canDownload, onClick = { dismiss(); acquire(candidate.id, workId, true) })
                    if (failed) {
                        AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.music_retry)) },
                            modifier = Modifier.testTag("source-acquisition-retry"), onClick = {
                                dismiss()
                                retrySearch(true)
                            })
                    }
                    match.sources.filter { it.id != candidate.id && (search.complete || it.actionSearchId != null) }
                        .forEach { other ->
                            AutPlayDropdownMenuItem(text = { Text(stringResource(R.string.search_use_source, other.provider)) },
                                modifier = Modifier.testTag("source-switch-${other.id}"),
                                onClick = {
                                    dismiss()
                                    val choice = other.searchKey()
                                    preferred.remove(choice)
                                    preferred.add(0, choice)
                                })
                        }
                }
            }
        }
        if (pending && index == candidates.lastIndex) {
            Spacer(Modifier.height(10.dp))
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

private fun InternetMusicWorkStatus.canDownload(): Boolean =
    states.none { !it.isFinished } && (WorkInfo.State.FAILED !in states || WorkInfo.State.SUCCEEDED in states) &&
        downloadState !in setOf("REQUESTED", "QUEUED", "DOWNLOADING", "COMPLETED", "PAUSED")
