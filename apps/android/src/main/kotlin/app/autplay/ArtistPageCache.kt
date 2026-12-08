package app.autplay

import app.autplay.data.local.withDatabaseTimeoutOrNull
import app.autplay.application.artist.ArtistAppearance
import app.autplay.application.artist.ArtistCatalogPort
import app.autplay.application.artist.ArtistDetail
import app.autplay.application.artist.ArtistKey
import app.autplay.application.artist.ArtistLocalTarget
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.sync.ClientEventBinding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class CachedArtistPage(
    val artist: ArtistDetail,
    val appearances: List<ArtistAppearance> = emptyList(),
    val albums: List<CoreReleaseSummary> = emptyList(),
    val completedRevision: Long? = null,
    val loading: Boolean = completedRevision == null,
)

/** Main-thread cache shared by the playback service and the artist screen. */
internal class ArtistPageCache(changes: Flow<Unit>? = null) {
    private data class CacheKey(val owner: ClientEventBinding?, val artist: ArtistKey)

    private class LoadingPage {
        val observers = mutableListOf<(CachedArtistPage) -> Unit>()
        val finished = CompletableDeferred<Boolean>()
        var result: CachedArtistPage? = null
    }

    private val pages = object : LinkedHashMap<CacheKey, CachedArtistPage>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CachedArtistPage>?): Boolean = size > 8
    }
    private val loading = mutableMapOf<CacheKey, LoadingPage>()
    private val mutableRevision = MutableStateFlow(0L)
    val revision = mutableRevision.asStateFlow()
    private val invalidation = changes?.let {
        CoroutineScope(Dispatchers.Main.immediate).launch { it.collect { invalidate() } }
    }

    fun invalidate() { mutableRevision.value++ }

    fun close() { invalidation?.cancel() }

    fun page(owner: ClientEventBinding?, key: ArtistKey): CachedArtistPage? = pages[CacheKey(owner, key)]

    fun rememberArtistSummary(owner: ClientEventBinding?, summary: ArtistSummary) {
        pages.putIfAbsent(CacheKey(owner, summary.key), CachedArtistPage(ArtistDetail(summary, emptyList())))
    }

    fun rememberListenedArtist(owner: ClientEventBinding?, preview: CachedArtistPage) {
        val key = CacheKey(owner, preview.artist.summary.key)
        if (pages[key]?.appearances.isNullOrEmpty() && pages[key]?.completedRevision == null) {
            pages[key] = preview
        }
    }

    suspend fun load(
        repository: CoreProductRepository,
        catalog: ArtistCatalogPort,
        owner: ClientEventBinding?,
        key: ArtistKey,
        profileId: String?,
        onPage: (CachedArtistPage) -> Unit = {},
    ): CachedArtistPage? {
        val cacheKey = CacheKey(owner, key)
        while (true) {
            val currentRevision = revision.value
            val previous = pages[cacheKey]
            previous?.let(onPage)
            if (previous?.completedRevision == currentRevision) return previous

            val existing = loading[cacheKey]
            if (existing != null) {
                existing.observers += onPage
                try {
                    if (existing.finished.await()) return existing.result
                } finally {
                    existing.observers -= onPage
                }
                // A skip or service shutdown may have cancelled the preload while we were waiting.
                continue
            }

            val request = LoadingPage()
            request.observers += onPage
            loading[cacheKey] = request
            fun publish(page: CachedArtistPage) {
                pages[cacheKey] = page
                request.observers.toList().forEach { it(page) }
            }

            try {
                var detail: ArtistDetail? = null
                val completed = withDatabaseTimeoutOrNull(ARTIST_PAGE_TIMEOUT_MS) {
                    val appearances = catalog.loadArtistPage(key, 100, 50) {
                        detail = it
                        if (previous?.completedRevision == null) {
                            publish(CachedArtistPage(it, pages[cacheKey]?.appearances.orEmpty()))
                        }
                    }
                    if (appearances == null) {
                        pages.remove(cacheKey)
                    } else {
                        val partial = CachedArtistPage(requireNotNull(detail), appearances)
                        if (previous?.completedRevision == null) publish(partial)
                        val albums = withContext(Dispatchers.Default) {
                            val tracks = appearances.mapNotNull { (it.localTarget as? ArtistLocalTarget.Track)?.localUserTrackRefId }.toSet()
                            repository.artistReleases(profileId ?: "legacy-unscoped", tracks)
                        }
                        val page = partial.copy(albums = albums, completedRevision = currentRevision, loading = false)
                        request.result = page
                        publish(page)
                    }
                    true
                } ?: false
                if (!completed) {
                    val page = pages[cacheKey]?.copy(loading = false) ?: throw ArtistPageTimeout()
                    request.result = page
                    publish(page)
                }
                request.finished.complete(completed || request.result != null)
                return request.result
            } finally {
                loading.remove(cacheKey)
                request.finished.complete(false)
            }
        }
    }

    private class ArtistPageTimeout : Exception()

    private companion object {
        const val ARTIST_PAGE_TIMEOUT_MS = 25_000L
    }
}
