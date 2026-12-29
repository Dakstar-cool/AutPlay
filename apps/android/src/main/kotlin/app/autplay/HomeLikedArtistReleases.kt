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
import app.autplay.ui.HomeReleaseStatus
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
    private val publishLast: (CoreReleaseSummary?) -> Unit = {},
    private val publishExternal: (ExternalReleaseFeed) -> Unit = {},
    private val publish: (List<CoreReleaseSummary>) -> Unit,
) {
    private var candidates = emptyList<HomeReleaseCandidates>()
    private var shownOn: LocalDate? = null

    fun update(rows: List<HomeReleaseCandidates>) {
        candidates = rows
        // The cache read or any of the successive network requests may have crossed midnight.
        show(now().atOffset(ZoneOffset.UTC).toLocalDate())
    }

    private fun show(day: LocalDate) {
        shownOn = day
        val feeds = candidates.map { it.cardsOn(day, 14) }
        publish(feeds.flatMap { it.cards }.distinctBy { it.mbid ?: it.stableId })
        publishExternal(feeds.externalSnapshot())
        publishLast(feeds.mapNotNull { it.lastRelease }.maxByOrNull { it.releaseDateText.orEmpty() })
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
    report: (HomeReleaseStatus) -> Unit = {},
): Boolean {
    val cards = linkedMapOf<String, HomeReleaseCandidates>()
    val due = mutableListOf<LikedReleaseArtist>()
    val stale = mutableMapOf<String, Pair<String, CatalogPage>>()
    var pending = false
    val statuses = mutableMapOf<String, HomeReleaseStatus>()
    fun finish(): Boolean {
        report(statuses.values.combinedReleaseStatus())
        return pending
    }
    fun snapshot() = window.update(cards.values.toList())
    val externalOnly = mutableSetOf<String>()
    fun accept(target: String, id: String, doc: JsonObject, allowLinks: Boolean = true): Boolean {
        val overview = decodeArtistOverview(id, doc)
        val links = if (allowLinks) doc.externalReleases(id, target.takeIf { it.startsWith("tag:") }?.removePrefix("tag:"))
            else emptyList()
        cards[target] = overview.releaseCandidates(followed = false, links = links)
        statuses[target] = overview.releaseStatus(LocalDate.now(ZoneOffset.UTC), 14)
        return statuses[target] == HomeReleaseStatus.Updating || doc.externalRefreshing()
    }
    for (artist in artists) {
        val page = read(artist.cacheKey(owner))?.takeIf { it.profile == profile }
        val fresh = page != null && runCatching {
            val doc = Json.parseToJsonElement(page.document).jsonObject
            val id = artist.mbid ?: catalogueUuid(doc.getValue("artist_mbid").jsonPrimitive.content)
            val recent = System.currentTimeMillis() - page.observedAtMs in 0 until HOME_RELEASE_REFRESH_MS
            val refreshing = accept(artist.target, id, doc, allowLinks = artist.mbid != null || recent)
            if (recent && refreshing && statuses[artist.target] != HomeReleaseStatus.Updating) externalOnly += artist.target
            val ttl = if (refreshing) HOME_PENDING_RELEASE_REFRESH_MS else HOME_RELEASE_REFRESH_MS
            val valid = System.currentTimeMillis() - page.observedAtMs in 0 until ttl
            if (valid && refreshing) pending = true
            if (!valid && artist.mbid == null) stale[artist.target] = id to page
            valid
        }.getOrDefault(false)
        if (!fresh) due += artist
    }
    snapshot()
    if (due.isEmpty()) return finish()
    val optional = due.all { it.target in externalOnly }
    report(if (optional) statuses.values.combinedReleaseStatus() else HomeReleaseStatus.Updating)
    val api = server() ?: run {
        if (!optional) report(HomeReleaseStatus.Unavailable)
        return false
    }
    // Keep at most one optional request in flight, behind playback. Publish incrementally.
    for (artist in due) {
        if (artist.target !in externalOnly) statuses[artist.target] = HomeReleaseStatus.Unavailable
        try {
            val match = PlaybackNetworkPriority.current.afterAudio {
                withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) { ArtistMatch(artist.resolve(api)) }
            } ?: continue
            val previous = stale[artist.target]
            if (previous != null && previous.first != match.mbid) {
                // Revoke only this alias, even if an explicit like names the same artist.
                cards.remove(artist.target)
                snapshot()
                discard(previous.second)
            }
            if (match.mbid == null) {
                statuses.remove(artist.target)
                continue
            }
            val id = match.mbid
            val doc = PlaybackNetworkPriority.current.afterAudio {
                withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) { api.artistOverview(id, null) }
            } ?: continue
            if (accept(artist.target, id, doc)) pending = true
            snapshot()
            save(CatalogPage(profile, artist.cacheKey(owner), doc.toString(), System.currentTimeMillis()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (stopsHomeReleaseRefresh(error)) {
                report(if (optional) statuses.values.combinedReleaseStatus() else HomeReleaseStatus.Unavailable)
                return false
            }
            // One invalid overview cannot suppress the remaining artists.
        }
    }
    return finish()
}

@Composable
internal fun rememberLikedArtistReleases(
    context: Context, binding: ClientEventBinding?, favorites: List<CollectionPreferenceEvent>,
    visible: Boolean, retry: Boolean,
): HomeReleaseFeed {
    if (!visible || binding == null) return HomeReleaseFeed()
    val owner = binding.userId.value
    val artists = remember(owner, favorites) { likedReleaseArtists(owner, favorites) }
    if (artists.isEmpty()) return HomeReleaseFeed()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return key(binding, artists, retry) {
        produceState(HomeReleaseFeed(status = HomeReleaseStatus.Updating), lifecycle) {
            val profile = binding.serverProfileId.value
            val dao = AutPlayRuntime.database(context).catalogProjectionDao()
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val window = LikedReleaseWindow(
                    publishLast = { value = value.copy(lastRelease = it) },
                    publishExternal = { value = value.copy(external = it) },
                ) {
                    value = value.copy(cards = it)
                }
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
                        report = { state -> value = value.copy(status = state) },
                    )
                    if (written) tryCatalogCache { dao.trimCatalogPages(profile) }
                    if (!pending) return@repeatOnLifecycle
                    if (it == 2) {
                        if (value.status == HomeReleaseStatus.Updating) value = value.copy(status = HomeReleaseStatus.Delayed)
                        return@repeatOnLifecycle
                    }
                    delay(HOME_PENDING_RELEASE_REFRESH_MS)
                }
            }
        }.value
    }
}
