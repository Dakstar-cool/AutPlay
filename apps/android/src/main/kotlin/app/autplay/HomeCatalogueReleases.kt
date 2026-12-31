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
import app.autplay.application.library.editionTargetId
import app.autplay.application.library.ownedReleaseIds
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.server.catalogueUuid
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.dao.RecentRelevantReleaseRow
import app.autplay.data.local.entity.CatalogPage
import app.autplay.data.security.SessionRequiredException
import app.autplay.playback.PlaybackNetworkPriority
import app.autplay.ui.HomeReleaseStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val HOME_RELEASE_REFRESH_MS = 60 * 60_000L
internal const val HOME_PENDING_RELEASE_REFRESH_MS = 30_000L
private const val UNRESOLVED_ARTIST = """{"artist_mbid":null}"""

// Keep a server cooldown across Home visits and lifecycle restarts for this binding.
internal class HomeReleaseBackoff {
    private var notBeforeMs = 0L

    fun pause(now: Long, retryAfterMs: Long) {
        notBeforeMs = now + maxOf(HOME_PENDING_RELEASE_REFRESH_MS, retryAfterMs)
    }

    fun remaining(now: Long) = (notBeforeMs - now).coerceIn(0L, 86_400_000L)
}

// The transport turns a final 401 or 403 into SessionRequiredException before returning to Home.
internal fun stopsHomeReleaseRefresh(error: Throwable?): Boolean =
    error is SessionRequiredException ||
        (error is ServerFeatureHttpException && error.status in listOf(401, 403, 429))

@Composable
internal fun rememberPersonalReleases(
    context: Context, binding: ClientEventBinding?, visible: Boolean, retry: Boolean,
): HomeReleaseFeed {
    val backoff = remember(binding) { HomeReleaseBackoff() }
    if (!visible || binding == null) return HomeReleaseFeed()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return key(binding, retry) {
        produceState(HomeReleaseFeed(status = HomeReleaseStatus.Updating, verifiedAudience = true), lifecycle) {
            val dao = AutPlayRuntime.database(context).catalogProjectionDao()
            val profile = binding.serverProfileId.value
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                suspend fun server(): ServerFeatureRepository? {
                    // A local Sona can serve subscriptions on a LAN without Internet capability.
                    return try {
                        AutPlayRuntime.serverFeatures(context, binding)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) { null }
                }
                do {
                    var verified = true
                    val audience = try {
                        val api = checkNotNull(server())
                        PlaybackNetworkPriority.current.afterAudio {
                            try {
                                api.releaseAudience()
                            } catch (error: ServerFeatureHttpException) {
                                if (error.status != 404) throw error
                                verified = false
                                api.subscribedArtists().associateWith { true }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        // Older servers and servers with subscriptions disabled have no feed.
                        value = if (error is ServerFeatureHttpException && error.status == 404) HomeReleaseFeed()
                            else HomeReleaseFeed(status = HomeReleaseStatus.Unavailable)
                        return@repeatOnLifecycle
                    }
                    val day = LocalDate.now(ZoneOffset.UTC)
                    value = value.copy(verifiedAudience = verified)
                    loadHomeCatalogueReleases(
                        audience.keys, true, binding.userId.value, profile,
                        { LocalDate.now(ZoneOffset.UTC) },
                        explicitSubscriptions = audience.filterValues { it }.keys,
                        backoff = backoff,
                        read = { tryCatalogCache { dao.catalogPage(profile, it) } },
                        save = { page -> tryCatalogCache { dao.putCatalogPage(page) } },
                        discard = { page -> tryCatalogCache {
                            dao.discardUnchangedCatalogPage(profile, page.pageKey, page.observedAtMs, page.document)
                        } },
                        server = { server() },
                        publish = {},
                        publishEditions = { recent, earlier ->
                            value = value.copy(editions = recent, previous = earlier)
                        },
                        report = { value = value.copy(status = it) },
                        trim = { tryCatalogCache { dao.trimCatalogPages(profile) } },
                    )
                    // Refresh long-running visits and roll over the UTC release window.
                    val midnight = day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)
                    delay(minOf(6 * 3_600_000L, midnight.toEpochMilli() - Instant.now().toEpochMilli()))
                } while (true)
            }
        }.value
    }
}

private data class HomeReleaseArtist(val source: String, val key: String, val mbid: String?)
private data class HomeReleasePage(
    val artist: HomeReleaseArtist, val feed: HomeReleaseFeed, val status: HomeReleaseStatus,
    val page: CatalogPage, val externalRefreshing: Boolean,
)
private data class HomeReleaseRefresh(
    val revoked: HomeReleasePage?, val result: Result<HomeReleasePage?>, val unresolved: Boolean,
)

internal suspend fun loadHomeCatalogueReleases(
    artists: Collection<String>, followed: Boolean, owner: String, profile: String,
    today: () -> LocalDate, read: suspend (String) -> CatalogPage?, save: suspend (CatalogPage) -> Unit,
    discard: suspend (CatalogPage) -> Unit,
    server: suspend () -> ServerFeatureRepository?, publish: (List<CoreReleaseSummary>) -> Unit,
    waitForRefresh: suspend (Long) -> Unit = { delay(it) }, now: () -> Long = System::currentTimeMillis,
    trim: suspend () -> Unit = {},
    publishLast: (CoreReleaseSummary?) -> Unit = {},
    publishExternal: (ExternalReleaseFeed) -> Unit = {},
    explicitSubscriptions: Set<String>? = null,
    publishEditions: ((List<CoreReleaseSummary>, List<CoreReleaseSummary>) -> Unit)? = null,
    report: (HomeReleaseStatus) -> Unit = {},
    backoff: HomeReleaseBackoff = HomeReleaseBackoff(),
) {
    val selected = artists.distinct()
    val results = linkedMapOf<String, HomeReleaseFeed>()
    val statuses = mutableMapOf<String, HomeReleaseStatus>()
    fun snapshot() {
        publishEditions?.invoke(results.values.flatMap { it.editions }, results.values.flatMap { it.previous })
        publish(results.values.flatMap { it.cards }.distinctBy { it.mbid ?: it.stableId })
        publishExternal(results.values.externalSnapshot())
        publishLast(results.values.mapNotNull { it.lastRelease }.maxByOrNull { it.releaseDateText.orEmpty() })
    }

    fun decode(artist: HomeReleaseArtist, doc: JsonObject, page: CatalogPage): HomeReleasePage {
        val id = catalogueUuid(doc.getValue("artist_mbid").jsonPrimitive.content)
        require(artist.mbid == null || artist.mbid == id)
        val day = today()
        val overview = decodeArtistOverview(id, doc)
        val links = doc.externalReleases(id, artist.source.takeUnless { followed })
        val subscribed = followed && (explicitSubscriptions?.contains(id) ?: true)
        val cards = (if (followed) {
            val candidates = overview.releaseCandidates(subscribed)
            // Only a real release MBID can match the Vault. Service IDs never become app routes.
            val linked = links.mapNotNull { link ->
                val mbid = link.coverMbid ?: return@mapNotNull null
                CoreReleaseSummary(mbid, link.title, link.artist, link.date, mbid = mbid,
                    catalogueOnly = true, fromSubscription = subscribed)
            }
            val ordinary = candidates.cardsOn(day, 6)
            val extra = releaseFeedOn(linked, day, 6)
            // An edition may occur in multiple artist pages. Keep the sources until the
            // final Vault selection, including those from cached overviews.
            val editions = (ordinary.editions + extra.editions).map {
                it.copy(artistMbid = id, libraryArtistId = overview.libraryArtistId)
            }
            ordinary.copy(editions = editions, previous = ordinary.previous + extra.previous)
        } else overview.releaseCards(setOf(artist.source), day, false, liked = false))
            .copy(external = links.externalFeedOn(day, 6))
        return HomeReleasePage(artist.copy(mbid = id), cards, overview.releaseStatus(day, 6), page, doc.externalRefreshing())
    }

    val due = mutableListOf<HomeReleaseArtist>()
    val stale = mutableMapOf<String, HomeReleasePage>()
    val pending = mutableListOf<HomeReleaseArtist>()
    var lastPendingMs = 0L
    fun rememberPending(page: HomeReleasePage) {
        if (page.status != HomeReleaseStatus.Updating && !page.externalRefreshing) return
        pending += page.artist
        lastPendingMs = maxOf(lastPendingMs, page.page.observedAtMs)
    }
    for (source in selected) {
        val key = if (followed) "$owner:home-follow-v1:$source"
            else "$owner:home-release-v1:${UUID.nameUUIDFromBytes(source.toByteArray(Charsets.UTF_8))}"
        val artist = HomeReleaseArtist(source, key, source.takeIf { followed })
        fun cachedPage(page: CatalogPage?) = page?.takeIf { it.profile == profile }?.let {
            runCatching { decode(artist, Json.parseToJsonElement(it.document).jsonObject, it) }.getOrNull()
        }
        val stored = read(key)
        // A confirmed non-match gets the same TTL as a successful name resolution. Never cache timeouts.
        if (!followed && stored != null && stored.profile == profile && stored.document == UNRESOLVED_ARTIST &&
            now() - stored.observedAtMs in 0 until HOME_RELEASE_REFRESH_MS) {
            statuses[source] = HomeReleaseStatus.Ready
            continue
        }
        val cached = cachedPage(stored)
        // The artist screen may have completed D01 after Home cached an empty preview.
        // Use it only after confirming membership. It cannot replace the subscription
        // poll, which also lets Sona check an approved Vault delivery.
        val newer = if (!followed) null else cachedPage(read(artistOverviewCacheKey(owner, source))?.takeIf {
            it.observedAtMs <= now() && (cached == null || it.observedAtMs > cached.page.observedAtMs)
        })
        if (newer != null) {
            results[source] = newer.feed
            due += artist
            continue
        }
        results[source] = cached?.feed ?: HomeReleaseFeed()
        val ttl = if (cached?.status == HomeReleaseStatus.Updating || cached?.externalRefreshing == true)
            HOME_PENDING_RELEASE_REFRESH_MS else HOME_RELEASE_REFRESH_MS
        val age = cached?.let { now() - it.page.observedAtMs }
        when {
            cached == null || age == null -> due += artist
            age in 0 until ttl -> {
                statuses[source] = cached.status
                rememberPending(cached)
            }
            // Retry an unfinished overview by ID. Refresh a name-based match once its hour expires.
            followed || age in 0 until HOME_RELEASE_REFRESH_MS -> {
                if (cached.externalRefreshing && age in 0 until HOME_RELEASE_REFRESH_MS) statuses[source] = cached.status
                due += cached.artist
            }
            else -> {
                // Expired name resolutions must be checked again before an external link can be shown.
                results[source] = cached.feed.copy(external = ExternalReleaseFeed())
                stale[source] = cached
                due += artist
            }
        }
    }
    snapshot()
    // A provider poll can fail without invalidating the completed native overview.
    // An ordinary retry after a transient catalogue error must still use the full retry budget.
    fun externalOnly(artist: HomeReleaseArtist) = statuses[artist.source] in
        setOf(HomeReleaseStatus.Ready, HomeReleaseStatus.PartialDate)
    if ((due + pending).any { !externalOnly(it) }) report(HomeReleaseStatus.Updating)
    else if (pending.isNotEmpty() || due.isNotEmpty()) report(statuses.values.combinedReleaseStatus())

    suspend fun fetch(artist: HomeReleaseArtist, api: ServerFeatureRepository): HomeReleaseRefresh {
        var revoked: HomeReleasePage? = null
        var unresolved = false
        val result = try {
            val fresh = PlaybackNetworkPriority.current.afterAudio {
                withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) {
                    val id = artist.mbid ?: api.discoveryArtistIdentity(artist.source).also { resolved ->
                        unresolved = resolved == null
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
        return HomeReleaseRefresh(revoked, result, unresolved)
    }

    suspend fun refresh(batch: List<HomeReleaseArtist>): Boolean {
        if (batch.isEmpty()) return true
        val remaining = backoff.remaining(now())
        if (remaining > 0) waitForRefresh(remaining)
        val api = server() ?: return batch.all(::externalOnly)
        var written = false
        // Bound in-flight work independently of the size of the listening history.
        val width = if (followed) 1 else 2
        for ((index, group) in batch.chunked(width).withIndex()) {
            val pages = coroutineScope {
                group.map { artist -> async { fetch(artist, api) } }.awaitAll()
            }
            var stop = false
            var defer = false
            for ((artist, response) in group.zip(pages)) {
                val (revoked, result, unresolved) = response
                if (revoked != null) {
                    results.remove(revoked.artist.source)
                    snapshot()
                    discard(revoked.page)
                }
                if (stopsHomeReleaseRefresh(result.exceptionOrNull())) stop = true
                if (unresolved) {
                    save(CatalogPage(profile, artist.key, UNRESOLVED_ARTIST, now()))
                    written = true
                    statuses[artist.source] = HomeReleaseStatus.Ready
                    continue
                }
                val fresh = result.getOrNull()
                if (fresh == null) {
                    val error = result.exceptionOrNull()
                    if (error is ServerFeatureHttpException && error.status == 503 &&
                        (error.retryable != false || error.errorCode == "music_discovery_disabled")) {
                        // All artists share catalogue capacity. A new artist must not bypass
                        // Retry-After or multiply the two retries by the size of the audience.
                        val wait = error.retryAfterMs ?: 0L
                        backoff.pause(now(), wait)
                        if (followed && wait <= HOME_PENDING_RELEASE_REFRESH_MS &&
                            error.errorCode != "music_discovery_disabled") defer = true
                        else stop = true
                    }
                    if (externalOnly(artist)) continue
                    val retryable = error == null || error is java.io.IOException ||
                        (error is ServerFeatureHttpException && error.status in listOf(502, 503, 504) &&
                            error.retryable != false && (error.retryAfterMs ?: 0) <= HOME_PENDING_RELEASE_REFRESH_MS)
                    if (followed && retryable && !stopsHomeReleaseRefresh(error)) {
                        pending += artist
                        lastPendingMs = maxOf(lastPendingMs, now())
                    }
                    statuses[artist.source] = HomeReleaseStatus.Unavailable
                    continue
                }
                statuses[artist.source] = fresh.status
                results[fresh.artist.source] = fresh.feed
                snapshot()
                rememberPending(fresh)
                save(fresh.page)
                written = true
            }
            if (stop) {
                if (written) trim()
                return batch.all(::externalOnly)
            }
            if (defer) {
                for (artist in batch.drop((index + 1) * width)) {
                    if (!externalOnly(artist)) statuses[artist.source] = HomeReleaseStatus.Unavailable
                    pending += artist
                }
                lastPendingMs = now()
                break
            }
        }
        if (written) trim()
        return true
    }

    if (!refresh(due)) return report(HomeReleaseStatus.Unavailable)
    // Sona can enqueue catalogue work after replying. As for liked artists, allow two more
    // passes during this foreground visit. Keep finished pages even if the cache is busy.
    for (attempt in 1..2) {
        if (pending.isEmpty()) break
        val age = (now() - lastPendingMs).coerceIn(0L, HOME_PENDING_RELEASE_REFRESH_MS)
        if (age < HOME_PENDING_RELEASE_REFRESH_MS) waitForRefresh(HOME_PENDING_RELEASE_REFRESH_MS - age)
        val next = pending.toList()
        pending.clear()
        lastPendingMs = 0L
        if (!refresh(next)) return report(HomeReleaseStatus.Unavailable)
    }
    report(statuses.values.map { if (it == HomeReleaseStatus.Updating) HomeReleaseStatus.Delayed else it }
        .combinedReleaseStatus())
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
    return decodeArtistOverview(mbid, document).releaseCards(artists, today, followedArtist != null, likedArtist != null).cards
}

private fun ArtistOverview.releaseCards(
    artists: Set<String>, today: LocalDate, followed: Boolean, liked: Boolean,
): HomeReleaseFeed = releaseCandidates(followed).cardsOn(today, if (liked) 14 else 6,
    artists.takeUnless { followed || liked })

/** Keep only navigable summaries for the current visit, never whole overviews. */
internal class HomeReleaseCandidates(
    val latest: List<CoreReleaseSummary>, val other: List<CoreReleaseSummary>,
    val links: List<ExternalHomeRelease> = emptyList(),
) {
    fun cardsOn(today: LocalDate, daysBack: Long, artists: Set<String>? = null): HomeReleaseFeed =
        releaseFeedOn(latest + other, today, daysBack, artists, latest.size)
            .copy(external = links.externalFeedOn(today, daysBack))
}

internal fun ArtistOverview.releaseCandidates(
    followed: Boolean, links: List<ExternalHomeRelease> = emptyList(),
): HomeReleaseCandidates {
    fun cards(page: app.autplay.application.server.InternetMetadataDiscoveryPage) = page.items.mapNotNull { item ->
        val target = item.browseTarget ?: return@mapNotNull null
        if (item.disambiguation?.let(::isHomeReissue) == true) return@mapNotNull null
        val group = (item.rawPayload["release_group_id"] as? JsonPrimitive)?.takeIf { it.isString }
            ?.let { runCatching { catalogueUuid(it.content) }.getOrNull() }
        CoreReleaseSummary(
            target.entityId, item.title, item.artist, item.releaseDate, mbid = target.entityId, catalogueOnly = true,
            fromSubscription = followed, releaseGroup = group?.let { "mb:$it" },
        )
    }
    return HomeReleaseCandidates(cards(latest), cards(releases), links)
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
        .distinctBy { it.releaseGroup ?: "edition:${it.stableId}" }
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
