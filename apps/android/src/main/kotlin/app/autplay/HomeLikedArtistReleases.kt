package app.autplay

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.server.catalogueUuid
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.CollectionPreferenceEvent
import app.autplay.data.local.entity.CatalogPage
import app.autplay.playback.PlaybackNetworkPriority
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** An explicit artist like is independent of play history, track likes and server subscriptions. */
internal data class LikedReleaseArtist(val target: String, val name: String?) {
    val mbid = target.takeIf { it.startsWith("mb:") }?.removePrefix("mb:")

    fun cacheKey(owner: String): String = if (mbid != null) artistOverviewCacheKey(owner, mbid)
        else "$owner:liked-release-v1:${UUID.nameUUIDFromBytes(target.toByteArray(Charsets.UTF_8))}"

    suspend fun resolve(server: ServerFeatureRepository): String? = when {
        mbid != null -> mbid
        target.startsWith("tag:") -> name?.let { server.discoveryArtistIdentity(it) }
        else -> server.artistRanking(target, name)["artist_mbid"]?.jsonPrimitive?.contentOrNull?.let(::catalogueUuid)
    }
}

internal fun likedReleaseArtists(owner: String, favorites: List<CollectionPreferenceEvent>): List<LikedReleaseArtist> =
    favorites.asSequence().filter { it.owner == owner && it.kind == "artist" && it.liked }.mapNotNull { item ->
        val target = item.target
        if (!target.startsWith("tag:") && runCatching { catalogueUuid(target.removePrefix("mb:")) }.isFailure)
            return@mapNotNull null
        val name = (if (target.startsWith("tag:")) target.removePrefix("tag:") else item.label)
            ?.trim()?.takeIf { it.isNotEmpty() && it.length <= 500 }
        if (target.startsWith("tag:") && name == null) return@mapNotNull null
        LikedReleaseArtist(target, name)
    }.distinctBy { it.target }.toList()

// A completed lookup without a unique match is different from a timeout.
private data class ArtistMatch(val mbid: String?)

/** Confined to one resumed Home visit. Midnight changes only eligibility, not cache age or artist identity. */
internal class LikedReleaseWindow(
    private val now: () -> Instant = Instant::now,
    private val publish: (List<CoreReleaseSummary>) -> Unit,
) {
    private var candidates = emptyList<HomeReleaseCandidate>()
    private var shownOn: LocalDate? = null

    fun update(rows: List<HomeReleaseCandidate>) {
        candidates = rows
        // The cache read or any of the successive network requests may have crossed midnight.
        show(now().atOffset(ZoneOffset.UTC).toLocalDate())
    }

    private fun show(day: LocalDate) {
        shownOn = day
        publish(candidates.cardsOn(day).distinctBy { it.mbid })
    }

    suspend fun watchUtcDay(wait: suspend (Long) -> Unit = { delay(it) }) {
        while (currentCoroutineContext().isActive) {
            val instant = now()
            val day = instant.atOffset(ZoneOffset.UTC).toLocalDate()
            if (shownOn != null && shownOn != day) show(day)
            val midnight = day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)
            wait(midnight.toEpochMilli() - instant.toEpochMilli())
        }
    }
}

/** Read owner-scoped public pages first. A failed refresh must not erase a valid cached card. */
internal suspend fun loadLikedArtistReleases(
    artists: List<LikedReleaseArtist>, owner: String, profile: String,
    read: suspend (String) -> CatalogPage?, save: suspend (CatalogPage) -> Unit,
    discard: suspend (CatalogPage) -> Unit,
    server: suspend () -> ServerFeatureRepository?, window: LikedReleaseWindow,
): Boolean {
    val cards = linkedMapOf<String, List<HomeReleaseCandidate>>()
    val due = mutableListOf<LikedReleaseArtist>()
    val stale = mutableMapOf<String, Pair<String, CatalogPage>>()
    var pending = false
    fun snapshot() = window.update(cards.values.flatten())
    fun accept(target: String, id: String, doc: JsonObject): Boolean {
        cards[target] = homeReleaseCandidates(id, doc, followed = false)
        return doc["refreshing"]?.jsonPrimitive?.contentOrNull == "true"
    }
    for (artist in artists) {
        val page = read(artist.cacheKey(owner))
        val fresh = page != null && runCatching {
            val doc = Json.parseToJsonElement(page.document).jsonObject
            val id = artist.mbid ?: catalogueUuid(doc.getValue("artist_mbid").jsonPrimitive.content)
            val refreshing = accept(artist.target, id, doc)
            val ttl = if (refreshing) HOME_PENDING_RELEASE_REFRESH_MS else HOME_RELEASE_REFRESH_MS
            val valid = System.currentTimeMillis() - page.observedAtMs in 0 until ttl
            if (valid && refreshing) pending = true
            if (!valid && artist.mbid == null) stale[artist.target] = id to page
            valid
        }.getOrDefault(false)
        if (!fresh) due += artist
    }
    snapshot()
    if (due.isEmpty()) return pending
    val api = server() ?: return false
    // Keep at most one optional request in flight, behind playback. Publish incrementally.
    for (artist in due) {
        try {
            val match = PlaybackNetworkPriority.current.afterAudio {
                withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) { ArtistMatch(artist.resolve(api)) }
            } ?: continue
            val previous = stale[artist.target]
            if (previous != null && previous.first != match.mbid) {
                // Revoke only this alias, even if an explicit like names the same artist.
                cards[artist.target] = emptyList()
                snapshot()
                discard(previous.second)
            }
            val id = match.mbid ?: continue
            val doc = PlaybackNetworkPriority.current.afterAudio {
                withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) { api.artistOverview(id, null) }
            } ?: continue
            if (accept(artist.target, id, doc)) pending = true
            snapshot()
            save(CatalogPage(profile, artist.cacheKey(owner), doc.toString(), System.currentTimeMillis()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (stopsHomeReleaseRefresh(error)) return false
            // One invalid overview cannot suppress the remaining artists.
        }
    }
    return pending
}

@Composable
internal fun rememberLikedArtistReleases(
    context: Context, binding: ClientEventBinding?, favorites: List<CollectionPreferenceEvent>,
    visible: Boolean, retry: Boolean,
): List<CoreReleaseSummary> {
    if (!visible || binding == null) return emptyList()
    val owner = binding.userId.value
    val artists = remember(owner, favorites) { likedReleaseArtists(owner, favorites) }
    if (artists.isEmpty()) return emptyList()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return key(binding, artists, retry) {
        produceState(emptyList<CoreReleaseSummary>(), lifecycle) {
            val profile = binding.serverProfileId.value
            val dao = AutPlayRuntime.database(context).catalogProjectionDao()
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val window = LikedReleaseWindow { value = it }
                launch { window.watchUtcDay() }
                repeat(3) {
                    var written = false
                    val pending = loadLikedArtistReleases(
                        artists, owner, profile,
                        read = { tryCatalogCache { dao.catalogPage(profile, it) } },
                        save = { page -> tryCatalogCache { dao.putCatalogPage(page) }; written = true },
                        discard = { page -> tryCatalogCache {
                            dao.discardUnchangedCatalogPage(profile, page.pageKey, page.observedAtMs, page.document)
                        } },
                        server = {
                            try {
                                if (myWaveNetworkAvailable(context)) AutPlayRuntime.serverFeatures(context, binding) else null
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) { null }
                        },
                        window = window,
                    )
                    if (written) tryCatalogCache { dao.trimCatalogPages(profile) }
                    if (!pending || it == 2) return@repeatOnLifecycle
                    delay(HOME_PENDING_RELEASE_REFRESH_MS)
                }
            }
        }.value
    }
}
