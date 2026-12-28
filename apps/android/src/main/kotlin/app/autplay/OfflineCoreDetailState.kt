package app.autplay

import app.autplay.data.local.withDatabaseTimeoutOrNull
import app.autplay.data.local.dao.RecentRelevantReleaseRow

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.autplay.application.artist.ArtistAppearance
import app.autplay.application.artist.ArtistCatalogPort
import app.autplay.application.artist.ArtistCredit
import app.autplay.application.artist.ArtistDetail
import app.autplay.application.artist.ArtistId
import app.autplay.application.artist.ArtistKey
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.library.CorePlaylistDetail
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.PlaylistViewport
import app.autplay.application.library.page
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.library.CoreReleaseDetail
import app.autplay.application.library.CoreTrackDetail
import app.autplay.application.sync.ClientEventBinding
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import app.autplay.domain.ServerProfileId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val DETAIL_READ_TIMEOUT_MS = 8_000L
private const val TRACK_REFRESH_INTERVAL_MS = 500L

internal data class OfflineDetailRequestKey(
    val generation: Long,
    val contextKey: String,
    val profileId: String?,
    val target: DetailTarget?,
)

internal class OfflineDetailRequestGuard(initialGeneration: Long = 0L) {
    private var nextGeneration = initialGeneration
    private var active: OfflineDetailRequestKey? = null

    fun begin(contextKey: String, profileId: String?, target: DetailTarget?): OfflineDetailRequestKey =
        OfflineDetailRequestKey(++nextGeneration, contextKey, profileId, target).also { active = it }

    fun accepts(key: OfflineDetailRequestKey): Boolean = active == key
}

private val artistDetailKinds = setOf(DetailKind.Artist, DetailKind.ArtistTracks, DetailKind.ArtistCollaborations, DetailKind.ArtistAlbums)

/** Keeps detail loading data-flow out of the root Compose declaration. */
@Stable
internal class OfflineCoreDetailState(
    private val artistCache: ArtistPageCache = ArtistPageCache(),
    private val owner: ClientEventBinding? = null,
) {
    var track: CoreTrackDetail? by mutableStateOf(null)
    var release: CoreReleaseDetail? by mutableStateOf(null)
    var playlist: CorePlaylistDetail? by mutableStateOf(null)
        private set
    private val playlistViewport = MutableStateFlow(PlaylistViewport())

    fun updatePlaylistViewport(anchorId: String?, firstIndex: Int, lastIndex: Int) {
        playlistViewport.value = PlaylistViewport(anchorId, firstIndex, lastIndex)
    }
    var artist: ArtistDetail? by mutableStateOf(null)
    var artistAlbums: List<CoreReleaseSummary> by mutableStateOf(emptyList())
    var artistAppearances: List<ArtistAppearance> by mutableStateOf(emptyList())
    var subjectArtistCredits: List<ArtistCredit> by mutableStateOf(emptyList())
    var loading: Boolean by mutableStateOf(false)
    var error: Boolean by mutableStateOf(false)
    var loadedContextKey: String? by mutableStateOf(null)
    var loadedTarget: DetailTarget? by mutableStateOf(null)
    private val requestGuard = OfflineDetailRequestGuard()
    var artistContentLoading by mutableStateOf(false)
        private set
    var retryGeneration by mutableIntStateOf(0)
        private set

    fun retry() {
        error = false
        loading = playlist == null && artist == null
        retryGeneration++
    }

    private fun showArtist(page: CachedArtistPage, contextKey: String, target: DetailTarget) {
        artist = page.artist
        artistAppearances = page.appearances
        artistAlbums = page.albums
        artistContentLoading = page.loading
        loading = false
        error = false
        loadedContextKey = contextKey
        loadedTarget = target
    }

    fun rememberArtistPreview(target: DetailTarget, artists: List<ArtistSummary>) {
        if (target.kind != DetailKind.Artist) return
        artists.firstOrNull { it.key.artistId.value == target.stableId }?.let {
            artistCache.rememberArtistSummary(owner, it)
        }
    }

    fun restoreArtist(profileId: String?, contextKey: String, target: DetailTarget?) {
        if (target == null || target.kind !in artistDetailKinds) return
        val key = runCatching { ArtistKey(app.autplay.application.artist.artistScope(profileId), ArtistId(target.stableId)) }.getOrNull()
        key?.let { artistCache.page(owner, it) }?.let { showArtist(it, contextKey, target) }
    }

    private fun reset(target: DetailTarget?) {
        track = null
        release = null
        playlist = null
        artist = null
        artistContentLoading = false
        artistAlbums = emptyList()
        artistAppearances = emptyList()
        subjectArtistCredits = emptyList()
        error = false
        loadedContextKey = null
        loadedTarget = null
        loading = target != null
    }

    internal suspend fun load(
        repository: CoreProductRepository,
        artistCatalogPort: ArtistCatalogPort,
        target: DetailTarget?,
        profileId: String?,
        contextKey: String,
        weeklyRelease: RecentRelevantReleaseRow? = null,
        reportError: (String) -> Unit,
    ) {
        val request = requestGuard.begin(contextKey, profileId, target)
        if (!matches(contextKey, target)) reset(target)
        if (target == null) return
        try {
            when (target.kind) {
                DetailKind.CatalogRelease, DetailKind.CatalogArtistTracks -> Unit
                DetailKind.Track -> {
                    val loadedTrack = repository.trackDetail(target.stableId, profileId)
                    val credits = loadedTrack?.serverRecordingId?.let { recordingId ->
                        loadSubjectCredits(artistCatalogPort, profileId, SUBJECT_RECORDING, recordingId.value)
                    }.orEmpty()
                    if (requestGuard.accepts(request)) {
                        track = loadedTrack
                        subjectArtistCredits = credits
                    }
                }
                DetailKind.Release -> {
                    val loadedRelease = repository.releaseDetail(target.stableId, profileId, weeklyRelease)
                    val credits = loadedRelease?.serverReleaseId?.let { releaseId ->
                        loadSubjectCredits(artistCatalogPort, profileId, SUBJECT_RELEASE, releaseId.value)
                    }.orEmpty()
                    if (requestGuard.accepts(request)) {
                        release = loadedRelease
                        subjectArtistCredits = credits
                    }
                }
                DetailKind.Playlist -> error("Use observePlaylist for playlist details")
                DetailKind.Artist, DetailKind.ArtistTracks, DetailKind.ArtistCollaborations, DetailKind.ArtistAlbums -> {
                    val key = ArtistKey(app.autplay.application.artist.artistScope(profileId), ArtistId(target.stableId))
                    val page = artistCache.load(repository, artistCatalogPort, owner, key, profileId) {
                        if (requestGuard.accepts(request)) showArtist(it, contextKey, target)
                    }
                    if (!requestGuard.accepts(request)) return
                    if (page == null) reset(target)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (requestGuard.accepts(request)) {
                error = artist == null
                artistContentLoading = false
                loading = false
                loadedContextKey = contextKey
                loadedTarget = target
                reportError("DETAIL_UNAVAILABLE")
            }
            return
        }
        if (!requestGuard.accepts(request)) return
        loadedContextKey = contextKey
        loadedTarget = target
        error = when (target.kind) {
            DetailKind.CatalogRelease, DetailKind.CatalogArtistTracks -> false
            DetailKind.Track -> track == null
            DetailKind.Release -> release == null
            DetailKind.Playlist -> playlist == null
            DetailKind.Artist, DetailKind.ArtistTracks, DetailKind.ArtistCollaborations, DetailKind.ArtistAlbums -> artist == null
        }
        if (error) reportError("DETAIL_UNAVAILABLE")
        loading = false
    }

    internal suspend fun observePlaylist(
        repository: CoreProductRepository,
        target: DetailTarget,
        profileId: String?,
        contextKey: String,
        reportError: (String) -> Unit,
    ) = coroutineScope {
        fun present(detail: CorePlaylistDetail?) {
            playlist = detail
            loading = false
            error = detail == null
            loadedContextKey = contextKey
            loadedTarget = target
        }
        var viewportJob: Job? = null
        suspend fun refresh() {
            try {
                val preview = if (playlist == null) {
                    val firstPage = readPlaylistPage { repository.playlistBrowse(target.stableId, profileId, completeOrder = false) }
                    present(firstPage)
                    if (firstPage == null) return
                    firstPage
                } else null
                val current = if (preview != null && preview.order.size == preview.totalEntries) preview else readPlaylistPage {
                    repository.playlistBrowse(target.stableId, profileId, completeOrder = true,
                        viewport = playlistViewport.value, previewRows = preview?.rowsById.orEmpty())
                }
                // Continue serving scroll requests from the current order until its replacement is ready.
                if (viewportJob?.isActive == true && current == playlist) return
                viewportJob?.cancelAndJoin()
                present(current)
                if (current == null) return
                viewportJob = launch { observePlaylistRows(repository, current, profileId, reportError, ::present) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (playlist == null) present(null)
                reportError("DETAIL_UNAVAILABLE")
            }
        }
        // Opening the playlist must not wait for Room's invalidation observer to subscribe.
        // The observer's initial event then refreshes any updates made during the first read.
        refresh()
        repository.playlistChanges().conflate().collect { tables ->
            refresh()
            // An import invalidates all track references, even if none belongs to this playlist.
            // Keep the first refresh immediate and conflate bursts without starving the final update.
            if (tables.singleOrNull() == "user_track_ref" && playlist?.let { it.totalEntries > it.entries.size } == true) {
                delay(TRACK_REFRESH_INTERVAL_MS)
            }
        }
    }

    private suspend fun readPlaylistPage(read: suspend () -> CorePlaylistDetail?): CorePlaylistDetail? {
        val result = withDatabaseTimeoutOrNull(DETAIL_READ_TIMEOUT_MS) { Result.success(read()) } ?: throw PlaylistReadTimeout()
        return result.getOrThrow()
    }

    private class PlaylistReadTimeout : Exception()

    private suspend fun observePlaylistRows(
        repository: CoreProductRepository,
        current: CorePlaylistDetail,
        profileId: String?,
        reportError: (String) -> Unit,
        present: (CorePlaylistDetail) -> Unit,
    ) {
        var cached = current.rowsById
        playlistViewport.map { viewport -> viewport.aroundAnchor(current.order).pages(current.order.size) }
            .distinctUntilChanged().collectLatest { pages ->
                val wanted = pages.flatMap { current.order.page(it) }
                if (wanted.size == cached.size && wanted.all { it.localPlaylistEntryId in cached }) return@collectLatest
                try {
                    val missing = wanted.filter { it.localPlaylistEntryId !in cached }
                    val loaded = withDatabaseTimeoutOrNull(DETAIL_READ_TIMEOUT_MS) {
                        repository.playlistRows(missing, profileId).associateBy { it.localPlaylistEntryId }
                    } ?: throw PlaylistReadTimeout()
                    val rows = wanted.mapNotNull { cached[it.localPlaylistEntryId] ?: loaded[it.localPlaylistEntryId] }
                    cached = rows.associateBy { it.localPlaylistEntryId }
                    present(current.copy(entries = rows))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    reportError("DETAIL_UNAVAILABLE")
                }
            }
    }

    internal fun matches(contextKey: String, target: DetailTarget?): Boolean =
        loadedContextKey == contextKey && (loadedTarget == target ||
            (target != null && target.kind in artistDetailKinds && loadedTarget?.kind in artistDetailKinds &&
                loadedTarget?.stableId == target.stableId))

    private suspend fun loadSubjectCredits(
        artistCatalogPort: ArtistCatalogPort,
        profileId: String?,
        subjectType: String,
        subjectId: String,
    ): List<ArtistCredit> {
        val activeProfile = profileId?.let(::ServerProfileId) ?: return emptyList()
        return artistCatalogPort.subjectCredits(
            activeProfile,
            subjectType,
            app.autplay.domain.ServerId(subjectId),
            MAX_SUBJECT_CREDITS,
        ).mapNotNull { link ->
            artistCatalogPort.credit(activeProfile, link.creditId, MAX_SUBJECT_CREDIT_MEMBERS)
        }
    }

    private companion object {
        const val SUBJECT_RECORDING = "RECORDING"
        const val SUBJECT_RELEASE = "RELEASE"
        const val MAX_SUBJECT_CREDITS = 8
        const val MAX_SUBJECT_CREDIT_MEMBERS = 50
    }
}

@Composable
internal fun rememberOfflineCoreDetailState(
    repository: CoreProductRepository,
    artistCatalogPort: ArtistCatalogPort,
    cache: ArtistPageCache,
    target: DetailTarget?,
    profileId: String?,
    contextKey: String,
    owner: ClientEventBinding?,
    weeklyRelease: RecentRelevantReleaseRow? = null,
    reportError: (String) -> Unit,
): OfflineCoreDetailState {
    val route = if (target != null && target.kind in artistDetailKinds) DetailTarget(DetailKind.Artist, target.stableId) else target
    val state = remember(cache, owner, contextKey, route) {
        OfflineCoreDetailState(cache, owner).also { it.restoreArtist(profileId, contextKey, route) }
    }
    LaunchedEffect(state, weeklyRelease, state.retryGeneration) {
        if (route?.kind == DetailKind.Artist) {
            cache.revision.collect {
                state.load(repository, artistCatalogPort, route, profileId, contextKey, reportError = reportError)
            }
        } else if (target?.kind == DetailKind.Track) {
            repository.trackMetadataChanges(target.stableId, profileId).collectLatest {
                state.load(repository, artistCatalogPort, target, profileId, contextKey, reportError = reportError)
            }
        } else if (target?.kind == DetailKind.Playlist) {
            state.observePlaylist(repository, target, profileId, contextKey, reportError)
        } else if (target?.kind == DetailKind.Release) {
            repository.releaseChanges().collectLatest {
                state.load(repository, artistCatalogPort, target, profileId, contextKey, weeklyRelease, reportError)
            }
        } else state.load(repository, artistCatalogPort, target, profileId, contextKey, reportError = reportError)
    }
    return state
}

internal data class ArtistPopularity(
    val artistMbid: String? = null,
    val counts: Map<String, Long> = emptyMap(),
    val publicCounts: Map<String, Long> = emptyMap(),
    val libraryRecordings: Map<String, String> = emptyMap(),
    val loading: Boolean = false,
)

internal fun artistRankingCacheKey(user: String, artist: String): String = "ranking-v2:$user:$artist"

@Composable
internal fun rememberArtistRanking(context: android.content.Context, binding: app.autplay.application.sync.ClientEventBinding?,
    artist: String?, summary: app.autplay.application.artist.ArtistSummary? = null, name: String? = summary?.name,
    forArtwork: Boolean = false): ArtistPopularity {
    val recent = remember(binding) { android.util.LruCache<String, Pair<Long, ArtistPopularity>>(8) }
    val saved = remember(recent, artist) { artist?.let(recent::get) }
    var counts by remember(recent, artist) { mutableStateOf(saved?.second ?: ArtistPopularity(loading = binding != null && artist != null)) }
    LaunchedEffect(binding, artist, name, summary?.countryCode, summary?.disambiguation, forArtwork) {
        if (binding == null || artist == null) return@LaunchedEffect
        if (saved?.second?.artistMbid != null && android.os.SystemClock.elapsedRealtime() - saved.first < 60_000L) return@LaunchedEffect
        if (runCatching { java.util.UUID.fromString(artist) }.isFailure) {
            counts = ArtistPopularity()
            return@LaunchedEffect
        }
        val dao = AutPlayRuntime.database(context).catalogProjectionDao()
        val key = artistRankingCacheKey(binding.userId.value, artist)
        val profile = binding.serverProfileId.value
        fun decode(value: kotlinx.serialization.json.JsonObject): ArtistPopularity {
            fun counts(field: String) = (value[field] as? kotlinx.serialization.json.JsonObject).orEmpty()
                .mapNotNull { (id, count) -> count.toString().toLongOrNull()?.takeIf { it >= 0 }?.let { id to it } }.toMap()
            val identities = (value["library_recordings"] as? kotlinx.serialization.json.JsonObject).orEmpty()
                .mapNotNull { (mbid, id) -> (id as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { mbid to it } }.toMap()
            val mbid = (value["artist_mbid"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }?.content?.takeIf { runCatching { java.util.UUID.fromString(it).toString() == it }.getOrDefault(false) }
            return ArtistPopularity(mbid,
                counts("counts"), counts("recording_counts"), identities)
        }
        fun publish(value: ArtistPopularity) {
            counts = value
            recent.put(artist, android.os.SystemClock.elapsedRealtime() to value)
        }
        try {
            val cached = tryCatalogCache { dao.catalogPage(profile, key) }
            val previous = cached ?: tryCatalogCache { dao.catalogPage(profile, "ranking:${binding.userId.value}:$artist") }
            val prior = previous?.let { row -> withContext(Dispatchers.Default) {
                runCatching {
                    val json = kotlinx.serialization.json.Json.parseToJsonElement(row.document) as kotlinx.serialization.json.JsonObject
                    json to decode(json)
                }.getOrNull()
            } }
            if (prior != null) {
                counts = prior.second
                if (cached != null && prior.second.artistMbid != null && System.currentTimeMillis() - cached.observedAtMs in 0 until 3_600_000L) {
                    publish(prior.second)
                    return@LaunchedEffect
                }
            }
            suspend fun ranking() = withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) {
                AutPlayRuntime.serverFeatures(context, binding).artistRanking(artist, name,
                    summary?.countryCode, summary?.disambiguation)
            }
            val document = if (forArtwork) {
                app.autplay.playback.PlaybackNetworkPriority.current.afterAudio { ranking() }
            } else ranking()
            if (document == null) {
                counts = counts.copy(loading = false)
                return@LaunchedEffect
            }
            if (document["ranking_available"]?.toString() == "false") {
                val identity = withContext(Dispatchers.Default) { decode(document) }
                val sameArtist = counts.artistMbid == identity.artistMbid
                publish(if (sameArtist) identity.copy(counts = counts.counts, publicCounts = counts.publicCounts) else identity)
                val merged = if (prior != null && sameArtist) {
                    kotlinx.serialization.json.JsonObject(document + prior.first.filterKeys { it == "counts" || it == "recording_counts" })
                } else document
                dao.putCatalogPage(app.autplay.data.local.entity.CatalogPage(profile, key, merged.toString(), 0L))
                dao.trimCatalogPages(profile)
                return@LaunchedEffect
            }
            publish(withContext(Dispatchers.Default) { decode(document) })
            dao.putCatalogPage(app.autplay.data.local.entity.CatalogPage(profile, key, document.toString(), System.currentTimeMillis()))
            dao.trimCatalogPages(profile)
        } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { counts = counts.copy(loading = false) }
    }
    return counts
}
