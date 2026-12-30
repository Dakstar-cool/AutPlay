package app.autplay

import android.content.Context
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.autplay.application.server.InternetMetadataDiscoveryCard
import app.autplay.application.server.InternetMetadataDiscoveryCodec
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.entity.CatalogPage
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.ui.catalogueErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

public sealed interface ArtistCatalogIssue {
    public data object Truncated : ArtistCatalogIssue
    public data class Failure(val code: String) : ArtistCatalogIssue
}

internal data class ArtistCatalogPages(
    val items: List<InternetMetadataDiscoveryCard> = emptyList(),
    val issue: ArtistCatalogIssue? = null,
    val retry: () -> Unit = {},
    val loading: Boolean = false,
    val hasMore: Boolean = false,
)

private data class ArtistCatalogProgress(
    val items: List<InternetMetadataDiscoveryCard>,
    val nextOffset: Int?,
    val savedAt: Long,
    val truncated: Boolean,
)

internal fun artistCatalogCacheKey(user: String, artist: String, editions: Boolean, offset: Int): String =
    "$user:ARTIST-CREDITS-2:$artist:$editions:$offset"

@Composable
internal fun rememberArtistCatalogPages(
    context: Context,
    binding: ClientEventBinding?,
    artistMbid: String?,
    editions: Boolean,
    firstPageOnly: Boolean = false,
): ArtistCatalogPages {
    val recent = remember(binding, editions) { LruCache<String, ArtistCatalogProgress>(8) }
    val previous = remember(recent, artistMbid, firstPageOnly) { artistMbid?.let(recent::get) }
    var snapshot by remember(recent, artistMbid, firstPageOnly) {
        mutableStateOf(ArtistCatalogPages(previous?.items.orEmpty(),
            loading = binding != null && artistMbid != null && (previous == null || (!firstPageOnly && previous.nextOffset != null)),
            issue = ArtistCatalogIssue.Truncated.takeIf { previous?.truncated == true },
            hasMore = previous?.nextOffset != null))
    }
    var attempt by remember(binding, artistMbid, editions, firstPageOnly) { mutableIntStateOf(0) }
    LaunchedEffect(binding, artistMbid, editions, firstPageOnly, attempt) {
        if (binding == null || artistMbid == null) return@LaunchedEffect
        val resume = recent.get(artistMbid)?.takeIf {
            attempt == 0 && SystemClock.elapsedRealtime() - it.savedAt < 60_000L && !it.truncated
        }
        if (resume != null && (firstPageOnly || resume.nextOffset == null)) return@LaunchedEffect

        val profile = binding.serverProfileId.value
        val dao = AutPlayRuntime.database(context).catalogProjectionDao()
        var client: ServerFeatureRepository? = null
        val results = resume?.items.orEmpty().associateByTo(linkedMapOf()) { it.id }
        var offset = resume?.nextOffset ?: 0
        var refreshFailure: ArtistCatalogIssue.Failure? = null
        fun display(items: List<InternetMetadataDiscoveryCard>, loading: Boolean, issue: ArtistCatalogIssue? = null,
            hasMore: Boolean = snapshot.hasMore) {
            val visible = if ((loading || issue != null || hasMore) && snapshot.items.size > items.size) snapshot.items else items
            snapshot = ArtistCatalogPages(visible, issue = issue, loading = loading, hasMore = hasMore, retry = { attempt++ })
        }
        try {
            if (attempt > 0) display(snapshot.items, loading = true)
            // Assemble the contiguous saved pages before waiting for a refresh of the first page.
            if (resume == null) {
                val cachedItems = linkedMapOf<String, InternetMetadataDiscoveryCard>()
                var cachedOffset: Int? = 0
                while (cachedOffset != null) {
                    val current = cachedOffset
                    val key = artistCatalogCacheKey(binding.userId.value, artistMbid, editions, current)
                    val row = tryCatalogCache { dao.catalogPage(profile, key) } ?: break
                    val page = withContext(Dispatchers.Default) {
                        runCatching { InternetMetadataDiscoveryCodec.decode(row.document) }.getOrNull()
                    }?.takeIf { it.offset == current && it.limit == 25 } ?: break
                    page.items.forEach { cachedItems.putIfAbsent(it.id, it) }
                    cachedOffset = page.nextOffset?.takeIf { it > current }
                    if (firstPageOnly) break
                }
                if (cachedItems.isNotEmpty()) display(cachedItems.values.toList(), loading = true, hasMore = cachedOffset != null)
            }
            while (true) {
                val key = artistCatalogCacheKey(binding.userId.value, artistMbid, editions, offset)
                val saved = tryCatalogCache { dao.catalogPage(profile, key) }
                val cached = saved?.let { row -> withContext(Dispatchers.Default) {
                    runCatching { InternetMetadataDiscoveryCodec.decode(row.document) }.getOrNull()
                } }?.takeIf { it.offset == offset && it.limit == 25 }
                val fresh = saved != null && System.currentTimeMillis() - saved.observedAtMs in 0 until 3_600_000L
                val page = if (refreshFailure != null) {
                    cached ?: break
                } else if (cached != null && fresh) {
                    cached
                } else {
                    if (cached != null) {
                        val fallback = (results.values + cached.items).distinctBy { it.id }
                        display(fallback, loading = true)
                    }
                    try {
                        val server = client ?: AutPlayRuntime.serverFeatures(context, binding).also { client = it }
                        val response = withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) {
                            if (editions) server.discoveryArtistReleases(artistMbid, offset = offset)
                            else server.discoveryArtistTracks(artistMbid, offset = offset)
                        } ?: throw java.io.IOException("Artist catalogue request timed out")
                        check(response.offset == offset && response.limit == 25)
                        tryCatalogCache {
                            dao.putCatalogPage(CatalogPage(profile, key, response.rawPayload.toString(), System.currentTimeMillis()))
                            dao.trimCatalogPages(profile)
                        }
                        response
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        refreshFailure = ArtistCatalogIssue.Failure(catalogueErrorCode(failure))
                        cached ?: throw failure
                    }
                }
                page.items.forEach { results.putIfAbsent(it.id, it) }
                val next = page.nextOffset
                val items = results.values.toList()
                val more = next != null && !firstPageOnly
                if (refreshFailure == null && (next == null || items.size >= snapshot.items.size)) {
                    recent.put(artistMbid, ArtistCatalogProgress(items, next, SystemClock.elapsedRealtime(), page.truncated))
                }
                display(items, loading = more, issue = ArtistCatalogIssue.Truncated.takeIf { page.truncated }, hasMore = next != null)
                if (next == null || firstPageOnly) break
                offset = next
            }
            if (refreshFailure != null) display(snapshot.items, loading = false, issue = refreshFailure)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            display(snapshot.items, loading = false, issue = ArtistCatalogIssue.Failure(catalogueErrorCode(failure)))
        }
    }
    return snapshot
}
