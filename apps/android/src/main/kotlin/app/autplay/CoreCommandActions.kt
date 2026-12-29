package app.autplay

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.autplay.application.library.CoreReleaseDetail
import app.autplay.application.library.CorePlaylistDetail
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.CoreTrackDetail
import app.autplay.application.library.CoreLibraryEntrySummary
import app.autplay.application.library.LibraryCollectionWave
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.playback.ArtistPlayback
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.playback.OrdinaryQueueReplacementGuard
import app.autplay.application.playback.FAVORITES_PLAYBACK_SOURCE
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.recommendation.HomeWheelMix
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.server.ServerRecommendationResult
import app.autplay.application.recommendation.HomeFeed
import app.autplay.application.recommendation.HomeRecommendationItem
import app.autplay.application.recommendation.OfflineRecommendationRepository
import app.autplay.application.recommendation.RecommendationPresentationResult
import app.autplay.application.search.LocalTrackSearchRepository
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.search.searchOwnerContextKey
import app.autplay.application.search.LocalTrackSearchResult
import app.autplay.application.search.VaultSearchProjector
import app.autplay.application.search.vaultQueue
import app.autplay.application.search.VaultSearchResult
import app.autplay.application.sync.ClientEventBinding
import app.autplay.domain.LocalId
import app.autplay.download.CollectionDownloadStore
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.PlaybackSessionOwner
import app.autplay.playback.PlaybackUnavailableReason
import app.autplay.playback.queueAutoplay
import app.autplay.ui.core.CoreProductUiState
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import app.autplay.ui.core.SearchGenerationGuard
import app.autplay.ui.core.SearchResultStore
import app.autplay.ui.core.SearchScope
import app.autplay.ui.core.automaticSearchScopes
import app.autplay.ui.core.SingleFlightActionGate
import app.autplay.work.CatalogDownloadWorker
import androidx.media3.common.util.UnstableApi
import androidx.work.WorkManager
import androidx.work.await
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal sealed class HomeWaveRequest(val mix: HomeWheelMix? = null) {
    data object Personal : HomeWaveRequest()
    data object Unfamiliar : HomeWaveRequest()
    class Wheel(mix: HomeWheelMix) : HomeWaveRequest(mix)
}

internal data class CoreCommandActions(
    val recordRecommendationVisibility: (String) -> Unit,
    val recordHomeFeedback: (String, String) -> Unit,
    val startRecommendation: (String) -> Unit,
    val startTrack: (String, String, String, String?) -> Unit,
    val startMyWave: (HomeWaveRequest) -> Unit,
    val startLibraryWave: () -> Unit,
    val startSearchTrack: (String) -> Unit,
    val startVaultSearchTrack: (String, Set<String>) -> Unit,
    val startArtistTracks: (ArtistPlayback, List<String>) -> Unit,
    val startReleaseEntry: (CoreReleaseDetail, String) -> Unit,
    val startAlbum: (app.autplay.application.recommendation.AlbumWave, List<Pair<String, String>>,
        suspend () -> List<Pair<String, String>>) -> Unit,
    val startEditionEntry: (String, suspend () -> List<Pair<String, String>>) -> Unit,
    val startPlaylistEntry: (String) -> Unit,
    val startShuffledPlaylist: (String) -> Unit,
    val updateLibraryMembership: (String, Boolean) -> Unit,
    val likeTrack: (trackRefId: String, fromLibrary: Boolean) -> Unit,
    val downloadTrack: (String, Boolean) -> Unit,
)

internal class LibraryWaveCommand(val queue: LibraryCollectionWave) {
    var starting by mutableStateOf(false)
}

/** A pending wave must yield to a newer playback choice even before that choice reaches Room. */
internal fun beginWaveSelection(selection: AtomicLong, allowed: () -> Boolean): () -> Boolean {
    val request = selection.incrementAndGet()
    return { selection.get() == request && allowed() }
}

/** A second tap can reach us after dispatch, before the screen observes the committed queue. */
internal fun OrdinaryQueueReplacementGuard.matchesWaveSource(displayed: ActiveQueueContext): Boolean =
    when (displayed) {
        ActiveQueueContext.Absent -> snapshotId == null
        is ActiveQueueContext.Loaded -> snapshotId == displayed.snapshotId && queueType == displayed.queueType
        else -> false
    }

@Composable
internal fun rememberLibraryWaveCommand(context: Context): LibraryWaveCommand = remember(context) {
    LibraryWaveCommand(LibraryCollectionWave(AutPlayRuntime.database(context)))
}

@UnstableApi
internal fun buildCoreCommandActions(
    context: Context,
    scope: CoroutineScope,
    binding: () -> ClientEventBinding?,
    activeHomeFeed: () -> HomeFeed?,
    presentationResults: MutableMap<String, RecommendationPresentationResult>,
    actionGate: SingleFlightActionGate,
    recommendationRepository: OfflineRecommendationRepository,
    sliceRepository: LibraryVerticalSliceRepository,
    setHomeFeed: (HomeFeed?) -> Unit,
    reportError: (String) -> Unit,
    playbackRepository: PlaybackPersistenceRepository,
    playbackOwner: PlaybackSessionOwner,
    playbackSelection: AtomicLong,
    unavailablePlaybackSource: suspend (LocalId) -> PlaybackUnavailableReason?,
    searchResultStore: SearchResultStore<LocalTrackSearchResult>,
    vaultSearchResultStore: SearchResultStore<VaultSearchResult>,
    prepareVaultQueue: suspend (ClientEventBinding, List<VaultSearchResult>) -> List<Pair<String, String>>,
    searchSessionId: () -> String?,
    setSearchSessionId: (String) -> Unit,
    playlistDetail: () -> CorePlaylistDetail?,
    hiddenPlaylistEntries: (String) -> Set<String>,
    libraryEntries: () -> List<CoreLibraryEntrySummary>,
    setLibraryError: (Boolean) -> Unit,
    selectedDetail: () -> DetailTarget?,
    closeCoreDetail: () -> Unit,
    coreProductRepository: CoreProductRepository,
    setTrackDetail: (CoreTrackDetail?) -> Unit,
    bindingContextKey: () -> String,
    setLoadedDetailContextKey: (String) -> Unit,
    myWaveVaultAvailable: () -> Boolean,
    myWaveAllowed: () -> Boolean,
    displayedQueue: ActiveQueueContext,
    setMyWaveStarting: (HomeWaveRequest?) -> Unit,
    myWaveCurrentBinding: () -> ClientEventBinding?,
    myWaveScope: CoroutineScope,
    personalWaveQueue: PersonalWaveQueue,
    libraryCollectionWave: LibraryWaveCommand,
    fetchWave: suspend (ClientEventBinding, PersonalWaveSession) -> ServerRecommendationResult,
    preparingDownload: (String, Boolean) -> Unit = { _, _ -> },
): CoreCommandActions {
    fun recommendationFor(key: String): Pair<String, HomeRecommendationItem>? {
        val feed = activeHomeFeed() ?: return null
        val presentationId = feed.presentationId ?: return null
        val item = feed.recommendationSections.values.flatten().firstOrNull {
            recommendationKey(presentationId, it) == key
        } ?: return null
        return presentationId to item
    }

    suspend fun startSelectedQueue(
        entries: List<NewPlaybackQueueEntry>,
        selected: NewPlaybackQueueEntry,
        queueType: String,
        sourceContextId: String?,
        owner: ClientEventBinding?,
        request: Long,
        autoplay: Long,
        startsFromFavorites: Boolean = false,
        snapshot: LocalId = LocalId.random(),
    ) {
        if (playbackSelection.get() != request || binding() != owner) return
        val reason = unavailablePlaybackSource(selected.trackRefId)
        if (playbackSelection.get() != request || binding() != owner) return
        when (reason) {
            PlaybackUnavailableReason.NO_AUDIO_SOURCE,
            PlaybackUnavailableReason.LOCAL_MISSING_AND_VAULT_UNAVAILABLE,
            PlaybackUnavailableReason.LOCAL_PERMISSION_REVOKED_AND_VAULT_UNAVAILABLE,
            PlaybackUnavailableReason.LOCAL_UNREADABLE_AND_VAULT_UNAVAILABLE -> {
                reportError(PlaybackUnavailableReason.NO_AUDIO_SOURCE.name)
                return
            }
            else -> Unit
        }
        val stillSelected = { playbackSelection.get() == request && binding() == owner }
        queueAutoplay.activateSelected(playbackRepository.selectedQueues, snapshot, autoplay, stillSelected) {
            playbackRepository.activateQueue(
                snapshotId = snapshot,
                entries = entries,
                queueType = queueType,
                sourceContextId = sourceContextId,
                serverProfileId = owner?.serverProfileId?.value,
                listeningContext = "GENERAL",
                nowMs = System.currentTimeMillis(),
                startEntryId = selected.queueEntryId,
                startsFromFavorites = startsFromFavorites,
            )
        }?.let { playbackOwner.dispatch(it) }
    }

    fun playCollection(queueType: String, collectionId: String, entryId: String?, album: Boolean = false,
        loadRows: suspend () -> List<Pair<String, String>>) {
        val actionKey = "play:$queueType:$collectionId:${entryId.orEmpty()}"
        if (!actionGate.begin(actionKey)) return
        val owner = binding()
        val request = playbackSelection.incrementAndGet()
        val autoplay = queueAutoplay.issue()
        scope.launch {
            try {
                runCatching {
                    val rows = loadRows()
                    val selected = if (entryId == null) 0 else rows.indexOfFirst { it.first == entryId }
                    check(selected in rows.indices)
                    val snapshot = LocalId.random()
                    val entries = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        app.autplay.application.playback.collectionEntries(rows, queueType, snapshot, album)
                    }
                    startSelectedQueue(entries, entries[selected], queueType, collectionId, owner, request, autoplay, snapshot = snapshot)
                }.onFailure {
                    if (it is CancellationException) throw it
                    if (playbackSelection.get() == request && binding() == owner) reportError("PLAYBACK_UNAVAILABLE")
                }
            } finally {
                actionGate.complete(actionKey)
            }
        }
    }

    fun playPlaylist(playlistId: String, entryId: String?) {
        val profile = binding()?.serverProfileId?.value
        val hidden = hiddenPlaylistEntries(playlistId)
        playCollection("PLAYLIST", playlistId, entryId) {
            app.autplay.application.library.playlistPlaybackOrder(
                coreProductRepository.playlistOrder(playlistId, profile), hidden, shuffle = entryId == null,
            )
        }
    }

    return CoreCommandActions(
        recordRecommendationVisibility = visibility@{ key ->
            if (presentationResults.containsKey(key)) return@visibility
            val activeBinding = binding() ?: return@visibility
            val (presentationId, item) = recommendationFor(key) ?: return@visibility
            val actionKey = "impression:$key"
            if (!actionGate.begin(actionKey)) return@visibility
            scope.launch {
                try {
                    runCatching {
                        recommendationRepository.recordPresentation(
                            activeBinding,
                            LocalId(presentationId),
                            item,
                            System.currentTimeMillis(),
                        )
                    }.onSuccess { presentationResults[key] = it }
                        .onFailure { reportError("IMPRESSION_UNAVAILABLE") }
                } finally {
                    actionGate.complete(actionKey)
                }
            }
        },
        recordHomeFeedback = feedback@{ key, preference ->
            val activeBinding = binding() ?: return@feedback
            val (presentationId, item) = recommendationFor(key) ?: return@feedback
            val impression = presentationResults[key] ?: return@feedback
            val actionKey = "home-feedback:$key"
            if (!actionGate.begin(actionKey)) return@feedback
            val ratedPlayback = app.autplay.playback.PlaybackRuntimeState.state.value.takeIf {
                preference == "DISLIKED" && it.localUserTrackRefId == item.localUserTrackRefId
            }
            scope.launch {
                try {
                    ratedPlayback?.queueEntryId?.let { entryId ->
                        runCatching { playbackOwner.dispatch(PlaybackCommand.NextIfCurrent(LocalId(entryId))) }
                            .onFailure { reportError("QUEUE_NAVIGATION_UNAVAILABLE") }
                    }
                    runCatching {
                        sliceRepository.setPlaybackPreference(
                            activeBinding,
                            LocalId(item.localUserTrackRefId),
                            LocalId.random(),
                            preference,
                            recommendationRepository.attributionJson(
                                LocalId(presentationId),
                                impression.impressionEventId,
                                item,
                            ),
                            System.currentTimeMillis(),
                        )
                        setHomeFeed(recommendationRepository.loadHomeFeed(activeBinding, System.currentTimeMillis()))
                    }.onFailure { reportError("PREFERENCE_UNAVAILABLE") }
                } finally {
                    actionGate.complete(actionKey)
                }
            }
        },
        startRecommendation = play@{ key ->
            val activeBinding = myWaveCurrentBinding() ?: return@play
            if (!myWaveAllowed()) return@play
            val (presentationId, item) = recommendationFor(key) ?: return@play
            val impression = presentationResults[key] ?: return@play
            val actionKey = "play:recommendation:$key"
            if (!actionGate.begin(actionKey)) return@play
            playbackSelection.incrementAndGet()
            val startCommand = queueAutoplay.pendingSelection()
            myWaveScope.launch {
                try {
                    val snapshotId = recommendationRepository.activatePresentedPlayback(
                        activeBinding, LocalId(presentationId), item, impression.impressionEventId,
                        System.currentTimeMillis(),
                        isBindingActive = { myWaveCurrentBinding() == activeBinding && myWaveAllowed() },
                    )
                    if (myWaveCurrentBinding() == activeBinding && myWaveAllowed()) {
                        playbackOwner.dispatch(startCommand(snapshotId))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    reportError("PLAYBACK_UNAVAILABLE")
                } finally {
                    actionGate.complete(actionKey)
                }
            }
        },
        startTrack = startTrack@{ trackRefId, sourceOrigin, queueType, sourceContextId ->
            val actionKey = "play:$sourceOrigin:$trackRefId"
            if (!actionGate.begin(actionKey)) return@startTrack
            val owner = binding()
            val request = playbackSelection.incrementAndGet()
            val autoplay = queueAutoplay.issue()
            scope.launch {
                try {
                    runCatching {
                        val trackIds = continuationTrackIds(trackRefId, queueType, libraryEntries())
                        val entries = trackIds.map { id ->
                            NewPlaybackQueueEntry(
                                queueEntryId = LocalId.random(),
                                trackRefId = LocalId(id),
                                sourceOrigin = if (sourceOrigin == FAVORITES_PLAYBACK_SOURCE) "LIBRARY" else sourceOrigin,
                                sourceAudioPolicy = "LOCAL_THEN_VAULT",
                            )
                        }
                        startSelectedQueue(entries, entries.first { it.trackRefId.value == trackRefId },
                            queueType, sourceContextId, owner, request, autoplay, startsFromFavorites = sourceOrigin == FAVORITES_PLAYBACK_SOURCE)
                    }.onFailure {
                        if (it is CancellationException) throw it
                        if (playbackSelection.get() == request && binding() == owner) reportError("PLAYBACK_UNAVAILABLE")
                    }
                } finally {
                    actionGate.complete(actionKey)
                }
            }
        },
        startLibraryWave = libraryWave@{
            if (!myWaveAllowed()) return@libraryWave
            val actionKey = "play:library-wave"
            if (!actionGate.begin(actionKey)) return@libraryWave
            val owner = binding()
            val stillActive = beginWaveSelection(playbackSelection) { binding() == owner && myWaveAllowed() }
            val startCommand = queueAutoplay.pendingSelection()
            scope.launch {
                libraryCollectionWave.starting = true
                try {
                    val replacement = coreProductRepository.ordinaryPlaybackReplacementGuard(owner?.serverProfileId?.value)
                        ?: return@launch
                    val snapshot = libraryCollectionWave.queue.start(owner, replacement, myWaveVaultAvailable(), stillActive)
                    if (stillActive()) {
                        if (snapshot == null) reportError("LIBRARY_WAVE_EMPTY")
                        else playbackOwner.dispatch(startCommand(snapshot))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (stillActive()) reportError("PLAYBACK_UNAVAILABLE")
                } finally {
                    libraryCollectionWave.starting = false
                    actionGate.complete(actionKey)
                }
            }
        },
        startMyWave = myWave@{ request ->
            if (!myWaveAllowed() || !myWaveScope.isActive) return@myWave
            val mix = request.mix
            val unfamiliar = request == HomeWaveRequest.Unfamiliar
            val actionKey = "play:my-wave"
            if (!actionGate.begin(actionKey)) return@myWave
            val ownerBinding = myWaveCurrentBinding()
            val profileId = ownerBinding?.serverProfileId?.value
            val stillActive = beginWaveSelection(playbackSelection) {
                myWaveCurrentBinding() == ownerBinding && myWaveAllowed()
            }
            val startCommand = queueAutoplay.pendingSelection()
            myWaveScope.launch(start = CoroutineStart.UNDISPATCHED) {
                setMyWaveStarting(request)
                try {
                    val replacement = coreProductRepository.ordinaryPlaybackReplacementGuard(profileId) ?: return@launch
                    if (mix == null && !replacement.matchesWaveSource(displayedQueue)) return@launch
                    val snapshotId = personalWaveQueue.start(
                        ownerBinding, replacement, myWaveVaultAvailable(), stillActive,
                        mix = mix, unfamiliarOnly = unfamiliar, fetch = fetchWave,
                    )
                    if (stillActive()) {
                        if (snapshotId == null) {
                            reportError(when (request) {
                                HomeWaveRequest.Unfamiliar -> "UNFAMILIAR_WAVE_EMPTY"
                                HomeWaveRequest.Personal -> "MY_WAVE_EMPTY"
                                is HomeWaveRequest.Wheel -> "WHEEL_MIX_EMPTY"
                            })
                        } else try {
                            playbackOwner.dispatch(startCommand(snapshotId))
                        } catch (failure: Exception) {
                            if (mix == null && stillActive()) {
                                playbackRepository.restoreAfterUnsentWave(snapshotId, replacement, stillActive)
                            }
                            throw failure
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (stillActive()) reportError(if (unfamiliar) "UNFAMILIAR_WAVE_UNAVAILABLE" else "PLAYBACK_UNAVAILABLE")
                } finally {
                    setMyWaveStarting(null)
                    actionGate.complete(actionKey)
                }
            }
        },
        startSearchTrack = searchPlay@{ trackRefId ->
            val orderedResults = searchResultStore.results
            if (orderedResults.none { it.localUserTrackRefId == trackRefId }) return@searchPlay
            val sessionId = searchSessionId() ?: LocalId.random().value.also(setSearchSessionId)
            val actionKey = "search-play:$sessionId:$trackRefId"
            if (!actionGate.begin(actionKey)) return@searchPlay
            val owner = binding()
            val request = playbackSelection.incrementAndGet()
            val autoplay = queueAutoplay.issue()
            val entries = orderedResults.map { result ->
                result.localUserTrackRefId to NewPlaybackQueueEntry(
                    queueEntryId = LocalId.random(),
                    trackRefId = LocalId(result.localUserTrackRefId),
                    sourceOrigin = "SEARCH",
                    sourceAudioPolicy = "LOCAL_THEN_VAULT",
                )
            }
            val selected = entries.first { it.first == trackRefId }.second
            scope.launch {
                try {
                    runCatching {
                        startSelectedQueue(entries.map { it.second }, selected, "SEARCH", sessionId, owner, request, autoplay)
                    }.onFailure {
                        if (it is CancellationException) throw it
                        if (playbackSelection.get() == request && binding() == owner) reportError("PLAYBACK_UNAVAILABLE")
                    }
                } finally {
                    actionGate.complete(actionKey)
                }
            }
        },
        startVaultSearchTrack = vaultPlay@{ id, offlineIds ->
            val owner = binding() ?: return@vaultPlay
            val results = vaultSearchResultStore.results.vaultQueue(id, offlineIds)
            val selectedIndex = results.indexOfFirst { it.remoteLibraryEntryId == id }
            if (selectedIndex < 0) return@vaultPlay
            val selected = results[selectedIndex]
            val firstIndex = selectedIndex / VaultSearchProjector.MAX_RESULTS * VaultSearchProjector.MAX_RESULTS
            val queueRows = results.subList(firstIndex, minOf(firstIndex + VaultSearchProjector.MAX_RESULTS, results.size))
            val sessionId = searchSessionId() ?: LocalId.random().value.also(setSearchSessionId)
            val actionKey = "vault-search-play:$sessionId:$id"
            if (!actionGate.begin(actionKey)) return@vaultPlay
            val request = playbackSelection.incrementAndGet()
            scope.launch {
                try {
                    val queue = if (selected.localUserTrackRefId in offlineIds) {
                        queueRows.mapNotNull { row -> row.localUserTrackRefId?.let { row.remoteLibraryEntryId to it } }
                    } else {
                        prepareVaultQueue(owner, queueRows)
                    }
                    if (playbackSelection.get() == request && binding() == owner && searchSessionId() == sessionId) {
                        check(queue.any { it.first == id })
                        playCollection("SEARCH", sessionId, id) { queue }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    reportError("PLAYBACK_UNAVAILABLE")
                } finally {
                    actionGate.complete(actionKey)
                }
            }
        },
        startArtistTracks = { artist, tracks ->
            tracks.firstOrNull()?.let { first ->
                playCollection("LIBRARY", artist.source(), first) { tracks.map { it to it } }
            }
        },
        startReleaseEntry = { detail, entryId ->
            val rows = localAlbumRows(detail.tracks)
            if (rows.any { it.first == entryId }) playCollection("LIBRARY", detail.localReleaseId, entryId, album = true) { rows }
        },
        startEditionEntry = { slot, rows ->
            selectedDetail()?.let { target -> playCollection("LIBRARY", target.stableId, slot, album = true, loadRows = rows) }
        },
        startAlbum = startAlbum@{ album, localTracks, loadEdition ->
            if (!myWaveAllowed() || !actionGate.begin("album-wave")) return@startAlbum
            val owner = binding()
            val request = playbackSelection.incrementAndGet()
            val autoplay = queueAutoplay.issue()
            scope.launch {
                try {
                    val edition = try { loadEdition() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { emptyList() }
                    val rows = edition.ifEmpty { localTracks }
                    val firstPlayable = rows.indexOfFirst { unavailablePlaybackSource(LocalId(it.second)) == null }
                    if (firstPlayable < 0) {
                        if (playbackSelection.get() == request && binding() == owner) reportError("PLAYBACK_UNAVAILABLE")
                        return@launch
                    }
                    val database = AutPlayRuntime.database(context)
                    val genre = database.trackMetadataDao()
                        .forTracks(owner?.serverProfileId?.value ?: "legacy-unscoped", rows.take(100).map { it.second })
                        .flatMap { app.autplay.application.recommendation.HomeWheelRanking.cardGenres(it.payloadJson) }
                        .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
                    val wave = app.autplay.application.recommendation.PersonalWaveSession.start("GENERAL", genre = genre, album = album)
                    val entries = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        rows.drop(firstPlayable).take(1000).map { (slot, ref) ->
                            NewPlaybackQueueEntry(albumEntryId(wave.id.value, slot), LocalId(ref), "LIBRARY", "LOCAL_THEN_VAULT")
                        }
                    }
                    if (myWaveAllowed()) {
                        startSelectedQueue(entries, entries.first(), "USER", wave.queueContext(owner), owner, request, autoplay, snapshot = wave.id)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (playbackSelection.get() == request && binding() == owner) reportError("PLAYBACK_UNAVAILABLE")
                } finally {
                    actionGate.complete("album-wave")
                }
            }
        },
        startPlaylistEntry = { entryId ->
            playlistDetail()?.let { playPlaylist(it.localPlaylistId, entryId) }
        },
        startShuffledPlaylist = { playlistId ->
            if (playlistDetail()?.localPlaylistId == playlistId) playPlaylist(playlistId, null)
        },
        updateLibraryMembership = membership@{ trackRefId, restoreRemoved ->
            val fromDetail = selectedDetail() == DetailTarget(DetailKind.Track, trackRefId)
            val actionKey = "library:$trackRefId"
            if (!actionGate.begin(actionKey)) return@membership
            scope.launch {
                try {
                    runCatching {
                        val owner = binding()
                        val now = System.currentTimeMillis()
                        if (!fromDetail && !restoreRemoved) {
                            libraryEntries().firstOrNull { it.localUserTrackRefId == trackRefId && it.sources.isNotEmpty() }?.let {
                                sliceRepository.removeRecordingSelection(owner, it, likesOnly = false, now = now)
                                return@runCatching
                            }
                        }
                        val entry = coreProductRepository.libraryEntryForTrack(trackRefId, owner?.serverProfileId?.value)
                        when {
                            restoreRemoved -> if (entry?.removedAtMs != null) sliceRepository.restoreLibrary(
                                owner, LocalId(entry.localLibraryEntryId), LocalId.random(), now,
                            ) else Unit
                            entry != null && entry.removedAtMs == null -> sliceRepository.removeLibrary(
                                owner, LocalId(entry.localLibraryEntryId), LocalId.random(), now,
                            )
                            fromDetail && entry != null -> sliceRepository.restoreLibrary(
                                owner, LocalId(entry.localLibraryEntryId), LocalId.random(), now,
                            )
                            libraryEntries().any { it.localUserTrackRefId == trackRefId && it.loved } ->
                                sliceRepository.setPlaybackPreference(owner, LocalId(trackRefId), LocalId.random(), "NEUTRAL", null, now)
                            else -> Unit
                        }
                    }.onSuccess {
                        setLibraryError(false)
                        if (selectedDetail() == DetailTarget(DetailKind.Track, trackRefId)) closeCoreDetail()
                    }.onFailure {
                        setLibraryError(true)
                        reportError("LIBRARY_UPDATE_UNAVAILABLE")
                    }
                } finally {
                    actionGate.complete(actionKey)
                }
            }
        },
        likeTrack = { trackRefId, fromLibrary ->
            val actionKey = "like:$trackRefId"
            if (actionGate.begin(actionKey)) scope.launch {
                try {
                    val result = runCatching {
                        val activeBinding = binding()
                        if (fromLibrary) {
                            libraryEntries().firstOrNull { it.loved && it.sources.isNotEmpty() && it.includes(trackRefId) }?.let {
                                sliceRepository.removeRecordingSelection(activeBinding, it, likesOnly = true, now = System.currentTimeMillis())
                                return@runCatching
                            }
                        }
                        val detail = checkNotNull(coreProductRepository.trackDetail(trackRefId, activeBinding?.serverProfileId?.value))
                        sliceRepository.setPlaybackPreference(
                            activeBinding,
                            LocalId(trackRefId),
                            LocalId.random(),
                            if (detail.preference.preference == "LIKED") "NEUTRAL" else "LIKED",
                            null,
                            System.currentTimeMillis(),
                        )
                    }
                    if (result.isSuccess) {
                        setLibraryError(false)
                        if (selectedDetail() == DetailTarget(DetailKind.Track, trackRefId)) {
                            setTrackDetail(coreProductRepository.trackDetail(trackRefId, binding()?.serverProfileId?.value))
                            setLoadedDetailContextKey(bindingContextKey())
                        }
                    } else {
                        setLibraryError(true)
                        reportError("PREFERENCE_UNAVAILABLE")
                    }
                } finally {
                    actionGate.complete(actionKey)
                }
            }
        },
        downloadTrack = download@{ trackRefId, alsoOnPhone ->
            val activeBinding = binding() ?: return@download
            val actionKey = "download:$trackRefId"
            if (!actionGate.begin(actionKey)) return@download
            preparingDownload(trackRefId, true)
            scope.launch {
                try {
                    val profile = activeBinding.serverProfileId.value
                    val user = activeBinding.userId.value
                    val store = CollectionDownloadStore(context)
                    val target = "$profile:$user:library_track:$trackRefId:false"
                    val previous = store.operation(target)
                    val result = previous?.let(store::result)
                    if (previous != null && result?.saved == 1) {
                        if (alsoOnPhone) {
                            store.setPhoneRequested(previous, true)
                            CatalogDownloadWorker.enqueuePhone(context, profile, user, previous, catalogue = false).await()
                        }
                    } else {
                        val operation = previous?.takeIf { result == null } ?: UUID.randomUUID().toString()
                        store.begin(target, operation, setOf(trackRefId), 0, vaultStage = true)
                        store.setPhoneRequested(operation, alsoOnPhone)
                        CatalogDownloadWorker.enqueue(context, profile, user, operation, "library_track", trackRefId,
                            alternatives = false, start = true, vaultStage = true).await()
                        val name = CatalogDownloadWorker.workName(operation, true)
                        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(name)
                            .first { jobs -> jobs.isNotEmpty() && jobs.all { it.state.isFinished } }
                        if (store.result(operation)?.saved != 1) reportError("DOWNLOAD_UNAVAILABLE")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    reportError("DOWNLOAD_UNAVAILABLE")
                } finally {
                    preparingDownload(trackRefId, false)
                    actionGate.complete(actionKey)
                }
            }
        },
    )
}

internal data class SearchActionState(
    val setCompleted: (Boolean) -> Unit,
    val setSessionId: (String?) -> Unit,
    val setResults: (List<LocalTrackSearchResult>) -> Unit,
    val setLoading: (Boolean) -> Unit,
    val setError: (Boolean) -> Unit,
    val setVaultLoading: (Boolean) -> Unit,
    val setVaultError: (Boolean) -> Unit,
    val setVaultResults: (List<VaultSearchResult>) -> Unit,
    val setVaultSearched: (Boolean) -> Unit,
)

internal data class SearchCommandActions(
    val submit: () -> Unit,
    val reset: () -> Unit,
    val changeQuery: (String) -> Unit,
    val changeVaultScope: (Boolean) -> Unit,
    val changeKind: (LibrarySearchKind) -> Unit,
)

internal fun buildSearchCommandActions(
    scope: CoroutineScope,
    context: Context,
    binding: () -> ClientEventBinding?,
    coreState: CoreProductUiState,
    generation: SearchGenerationGuard,
    resultStore: SearchResultStore<LocalTrackSearchResult>,
    vaultResultStore: SearchResultStore<VaultSearchResult>,
    searchRepository: LocalTrackSearchRepository,
    vaultPager: VaultSearchPager,
    state: SearchActionState,
    reportError: (String) -> Unit,
): SearchCommandActions {
    fun reset() {
        generation.invalidate()
        resultStore.invalidate()
        vaultResultStore.invalidate()
        state.setResults(emptyList())
        state.setCompleted(false)
        state.setSessionId(null)
        state.setLoading(false)
        state.setError(false)
        state.setVaultLoading(false)
        state.setVaultError(false)
        state.setVaultResults(emptyList())
        state.setVaultSearched(false)
    }

    fun submit() {
        if (coreState.query.isBlank()) return
        val activeBinding = binding()
        val activeScopes = automaticSearchScopes(activeBinding?.serverProfileId?.value)
        coreState.scopes = activeScopes
        val request = generation.begin(coreState.query, activeScopes, activeBinding.searchOwnerContextKey(), coreState.searchKind)
        state.setSessionId(LocalId.random().value)
        resultStore.start(request)
        vaultResultStore.start(request)
        state.setResults(emptyList())
        state.setLoading(true)
        state.setError(false)
        state.setVaultLoading(SearchScope.Vault in activeScopes && activeBinding != null)
        state.setVaultError(false)
        state.setVaultResults(emptyList())
        state.setVaultSearched(false)
        scope.launch {
            runCatching { searchRepository.search(request.normalizedQuery, activeBinding?.serverProfileId?.value, kind = request.kind) }
                .onSuccess {
                    if (generation.accepts(request) && resultStore.accept(request, it)) {
                        state.setResults(resultStore.results)
                        state.setCompleted(true)
                        state.setLoading(false)
                        state.setError(false)
                    }
                }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    if (generation.accepts(request)) {
                        state.setCompleted(true)
                        state.setLoading(false)
                        state.setError(true)
                        reportError("SEARCH_UNAVAILABLE")
                    }
                }
        }
        if (SearchScope.Vault in activeScopes && activeBinding != null) {
            scope.launch {
                runCatching {
                    vaultPager.first(activeBinding, request)
                }.onSuccess { rows ->
                    if (generation.accepts(request) && vaultResultStore.accept(request, rows)) {
                        state.setVaultResults(vaultResultStore.results)
                        state.setVaultSearched(true)
                        state.setVaultLoading(false)
                    }
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    if (generation.accepts(request)) {
                        state.setVaultLoading(false)
                        state.setVaultError(true)
                        state.setVaultSearched(true)
                    }
                }
            }
        }
    }

    return SearchCommandActions(
        submit = ::submit,
        changeKind = { kind ->
            // Auto and Tracks share the same Internet request. Keep it composed across
            // the field change, but invalidate both library stores and their pagination.
            val owner = binding()
            val previous = coreState.searchKind
            val alreadySubmitted = owner != null && previous != kind &&
                (previous == LibrarySearchKind.All || previous == LibrarySearchKind.Track) &&
                (kind == LibrarySearchKind.All || kind == LibrarySearchKind.Track) &&
                resultStore.matchesContext(coreState.query, coreState.scopes, owner.searchOwnerContextKey(), previous)
            coreState.searchKind = kind
            reset()
            if (alreadySubmitted) submit()
        },
        reset = ::reset,
        changeQuery = { value ->
            coreState.query = value.take(200)
            reset()
        },
        changeVaultScope = { selected ->
            coreState.scopes = if (selected && binding() != null) {
                coreState.scopes + SearchScope.Vault + SearchScope.Local
            } else {
                setOf(SearchScope.Local)
            }
            reset()
        },
    )
}
