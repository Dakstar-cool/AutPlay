package app.autplay

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.library.editionTargetId
import app.autplay.application.library.ownedReleaseIds
import app.autplay.application.recommendation.isWeeklyArtistRelease
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.server.catalogueUuid
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.dao.RecentRelevantReleaseRow
import app.autplay.data.local.entity.CatalogPage
import app.autplay.data.security.SessionRequiredException
import app.autplay.playback.PlaybackNetworkPriority
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val HOME_RELEASE_REFRESH_MS = 60 * 60_000L
internal const val HOME_PENDING_RELEASE_REFRESH_MS = 30_000L

// The transport turns a final 401 or 403 into SessionRequiredException before returning to Home.
internal fun stopsHomeReleaseRefresh(error: Throwable?): Boolean =
    error is SessionRequiredException ||
        (error is ServerFeatureHttpException && error.status in listOf(401, 403, 429))

@Composable
internal fun rememberHomeCatalogueReleases(
    context: Context,
    binding: ClientEventBinding?,
    artists: Set<String>,
    visible: Boolean,
    retry: Boolean,
): List<CoreReleaseSummary> {
    if (!visible || binding == null || artists.isEmpty()) return emptyList()
    return rememberHomeArtistPages(context, binding, artists, retry)
}

@Composable
internal fun rememberFollowedReleases(
    context: Context, binding: ClientEventBinding?, visible: Boolean, retry: Boolean,
): List<CoreReleaseSummary> {
    if (!subscriptionsAvailable || !visible || binding == null) return emptyList()
    return rememberHomeArtistPages(context, binding, null, retry)
}

/** A null recommendation set denotes subscriptions. Always re-read membership on resume. */
@Composable
private fun rememberHomeArtistPages(
    context: Context, binding: ClientEventBinding, recommendations: Set<String>?, retry: Boolean,
): List<CoreReleaseSummary> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return key(binding, recommendations, retry) {
        produceState(emptyList<CoreReleaseSummary>(), lifecycle) {
            val dao = AutPlayRuntime.database(context).catalogProjectionDao()
            val profile = binding.serverProfileId.value
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                suspend fun server(): ServerFeatureRepository? {
                    // A local Sona can serve subscriptions on a LAN without Internet capability.
                    if (recommendations != null && !myWaveNetworkAvailable(context)) return null
                    return try {
                        AutPlayRuntime.serverFeatures(context, binding)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) { null }
                }
                val artists = recommendations ?: try {
                    val api = server()
                    if (api == null) emptyList() else PlaybackNetworkPriority.current.afterAudio { api.subscribedArtists() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { emptyList() }
                loadHomeCatalogueReleases(
                    artists, recommendations == null, binding.userId.value, profile, { LocalDate.now() },
                    read = { tryCatalogCache { dao.catalogPage(profile, it) } },
                    save = { page -> tryCatalogCache { dao.putCatalogPage(page) } },
                    discard = { page -> tryCatalogCache {
                        dao.discardUnchangedCatalogPage(profile, page.pageKey, page.observedAtMs, page.document)
                    } },
                    server = { server() },
                    publish = { value = it },
                    trim = { tryCatalogCache { dao.trimCatalogPages(profile) } },
                )
            }
        }.value
    }
}

private data class HomeReleaseArtist(val source: String, val key: String, val mbid: String?)
private data class HomeReleasePage(
    val artist: HomeReleaseArtist, val cards: List<CoreReleaseSummary>, val refreshing: Boolean,
    val page: CatalogPage,
)
private data class HomeReleaseRefresh(val revoked: HomeReleasePage?, val result: Result<HomeReleasePage?>)

internal suspend fun loadHomeCatalogueReleases(
    artists: Collection<String>, followed: Boolean, owner: String, profile: String,
    today: () -> LocalDate, read: suspend (String) -> CatalogPage?, save: suspend (CatalogPage) -> Unit,
    discard: suspend (CatalogPage) -> Unit,
    server: suspend () -> ServerFeatureRepository?, publish: (List<CoreReleaseSummary>) -> Unit,
    waitForRefresh: suspend (Long) -> Unit = { delay(it) }, now: () -> Long = System::currentTimeMillis,
    trim: suspend () -> Unit = {},
) {
    val selected = if (followed) artists.distinct() else artists.take(10)
    val names = if (followed) emptySet() else artists.toSet()
    val results = linkedMapOf<String, List<CoreReleaseSummary>>()
    fun snapshot() = publish(results.values.flatten().distinctBy { it.mbid })

    fun decode(artist: HomeReleaseArtist, doc: JsonObject, page: CatalogPage): HomeReleasePage {
        val id = catalogueUuid(doc.getValue("artist_mbid").jsonPrimitive.content)
        require(artist.mbid == null || artist.mbid == id)
        val cards = homeCatalogueReleaseCards(doc, names, today(), followedArtist = id.takeIf { followed })
        return HomeReleasePage(artist.copy(mbid = id), cards, doc.getValue("refreshing").jsonPrimitive.boolean, page)
    }

    val due = mutableListOf<HomeReleaseArtist>()
    val stale = mutableMapOf<String, HomeReleasePage>()
    val pending = mutableListOf<HomeReleaseArtist>()
    var lastPendingMs = 0L
    fun rememberPending(page: HomeReleasePage) {
        if (!page.refreshing) return
        pending += page.artist
        lastPendingMs = maxOf(lastPendingMs, page.page.observedAtMs)
    }
    for (source in selected) {
        val key = if (followed) "$owner:home-follow-v1:$source"
            else "$owner:home-release-v1:${UUID.nameUUIDFromBytes(source.toByteArray(Charsets.UTF_8))}"
        val artist = HomeReleaseArtist(source, key, source.takeIf { followed })
        val page = read(key)
        val cached = page?.let {
            runCatching { decode(artist, Json.parseToJsonElement(it.document).jsonObject, it) }.getOrNull()
        }
        results[source] = cached?.cards.orEmpty()
        val ttl = if (cached?.refreshing == true) HOME_PENDING_RELEASE_REFRESH_MS else HOME_RELEASE_REFRESH_MS
        val age = cached?.let { now() - it.page.observedAtMs }
        when {
            cached == null || age == null -> due += artist
            age in 0 until ttl -> rememberPending(cached)
            // Retry an unfinished overview by ID. Refresh a name-based match once its hour expires.
            followed || age in 0 until HOME_RELEASE_REFRESH_MS -> due += cached.artist
            else -> {
                stale[source] = cached
                due += artist
            }
        }
    }
    snapshot()

    suspend fun fetch(artist: HomeReleaseArtist, api: ServerFeatureRepository): HomeReleaseRefresh {
        var revoked: HomeReleasePage? = null
        val result = try {
            val fresh = PlaybackNetworkPriority.current.afterAudio {
                withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) {
                    val id = artist.mbid ?: api.discoveryArtistIdentity(artist.source).also { resolved ->
                        revoked = stale[artist.source]?.takeIf { it.artist.mbid != resolved }
                    } ?: return@withTimeoutOrNull null
                    val doc = api.artistOverview(id, null)
                    decode(artist.copy(mbid = id), doc, CatalogPage(profile, artist.key, doc.toString(), now()))
                }
            }
            Result.success(fresh)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
        return HomeReleaseRefresh(revoked, result)
    }

    suspend fun refresh(batch: List<HomeReleaseArtist>): Boolean {
        if (batch.isEmpty()) return true
        val api = server() ?: return false
        var written = false
        // At most one request for subscriptions, or two for the ten recommended artists.
        for (group in batch.chunked(if (followed) 1 else 2)) {
            val pages = coroutineScope {
                group.map { artist -> async { fetch(artist, api) } }.awaitAll()
            }
            var stop = false
            for ((revoked, result) in pages) {
                if (revoked != null) {
                    results[revoked.artist.source] = emptyList()
                    snapshot()
                    discard(revoked.page)
                }
                if (stopsHomeReleaseRefresh(result.exceptionOrNull())) stop = true
                val fresh = result.getOrNull() ?: continue
                results[fresh.artist.source] = fresh.cards
                snapshot()
                rememberPending(fresh)
                save(fresh.page)
                written = true
            }
            if (stop) {
                if (written) trim()
                return false
            }
        }
        if (written) trim()
        return true
    }

    if (!refresh(due)) return
    // Sona can enqueue catalogue work after replying. As for liked artists, allow two more
    // passes during this foreground visit. Keep finished pages even if the cache is busy.
    repeat(2) {
        if (pending.isEmpty()) return
        val age = (now() - lastPendingMs).coerceIn(0L, HOME_PENDING_RELEASE_REFRESH_MS)
        if (age < HOME_PENDING_RELEASE_REFRESH_MS) waitForRefresh(HOME_PENDING_RELEASE_REFRESH_MS - age)
        val next = pending.toList()
        pending.clear()
        lastPendingMs = 0L
        if (!refresh(next)) return
    }
}

internal fun homeCatalogueReleaseCards(
    document: JsonObject,
    artists: Set<String>,
    today: LocalDate,
    followedArtist: String? = null,
    likedArtist: String? = null,
): List<CoreReleaseSummary> {
    require(followedArtist == null || likedArtist == null)
    val mbid = followedArtist ?: likedArtist ?: document.getValue("artist_mbid").jsonPrimitive.content
    val candidates = homeReleaseCandidates(mbid, document, followedArtist != null)
    if (followedArtist != null || likedArtist != null) return candidates.cardsOn(today)
    return candidates.map { it.card }.filter { isWeeklyArtistRelease(it.artistName, it.releaseDateText, artists, today) }
}

/** Retain only navigable cards and their exact dates, never the artist's whole overview. */
internal class HomeReleaseCandidate(val card: CoreReleaseSummary, val date: LocalDate)

internal fun List<HomeReleaseCandidate>.cardsOn(today: LocalDate): List<CoreReleaseSummary> {
    val likedSince = today.minusDays(14)
    val followedSince = today.minusDays(6)
    return mapNotNull { candidate ->
        val since = if (candidate.card.fromSubscription) followedSince else likedSince
        candidate.card.takeIf { candidate.date in since..today }
    }
}

internal fun homeReleaseCandidates(mbid: String, document: JsonObject, followed: Boolean): List<HomeReleaseCandidate> =
    decodeArtistOverview(mbid, document).latest.items.mapNotNull { item ->
        val target = item.browseTarget ?: return@mapNotNull null
        val day = item.releaseDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return@mapNotNull null
        val card = CoreReleaseSummary(
            target.entityId, item.title, item.artist, item.releaseDate, mbid = target.entityId, catalogueOnly = true,
            fromSubscription = followed,
        )
        HomeReleaseCandidate(card, day)
    }

internal fun mergeHomeWeeklyReleases(
    local: List<CoreReleaseSummary>,
    catalogue: List<CoreReleaseSummary>,
    followed: List<CoreReleaseSummary> = emptyList(),
    library: List<CoreReleaseSummary> = emptyList(),
    liked: List<CoreReleaseSummary> = emptyList(),
    ownedIds: Map<String, String> = ownedReleaseIds(library + local),
    weekly: List<RecentRelevantReleaseRow> = emptyList(),
): List<CoreReleaseSummary> {
    val cards = (followed + liked + local + catalogue).distinctBy { it.mbid ?: it.stableId }
    // The Room query for the weekly feed can see releases outside the bounded library list.
    // release_projection uniquely maps a server edition to its local navigation key.
    val aliases = buildMap {
        for (row in weekly) row.serverReleaseId?.takeIf { it.isNotBlank() }?.let {
            put(editionTargetId(it), row.localReleaseId)
        }
    }
    val visible = if (ownedIds.isEmpty() || cards.none { it.catalogueOnly }) emptyMap()
        else (library + local).associateBy { it.stableId }
    return cards.map { card ->
        if (!card.catalogueOnly) {
            return@map aliases[card.stableId]?.let { card.copy(stableId = it) } ?: card
        }
        val target = ownedIds[card.mbid] ?: return@map card
        val id = aliases[target] ?: target
        // The catalogue supplies the qualifying date. Ownership changes only the destination.
        val album = (visible[target] ?: visible[id])?.takeIf {
            !it.catalogueOnly && (it.mbid == null || it.mbid == card.mbid)
        }
        album?.copy(stableId = id, mbid = card.mbid, fromSubscription = card.fromSubscription,
            releaseDateText = card.releaseDateText)
            ?: card.copy(stableId = id, catalogueOnly = false)
    }.distinctBy { it.stableId }.sortedByDescending { it.releaseDateText }
}
