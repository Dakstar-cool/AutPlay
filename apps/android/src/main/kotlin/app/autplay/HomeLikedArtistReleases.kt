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
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.server.catalogueUuid
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.CollectionPreferenceEvent
import app.autplay.data.local.entity.CatalogPage
import app.autplay.playback.PlaybackNetworkPriority
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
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

/** Read owner-scoped public pages first. A failed refresh must not erase a valid cached card. */
internal suspend fun loadLikedArtistReleases(
    artists: List<LikedReleaseArtist>, owner: String, profile: String, today: LocalDate,
    read: suspend (String) -> CatalogPage?, save: suspend (CatalogPage) -> Unit,
    server: suspend () -> ServerFeatureRepository?, publish: (List<CoreReleaseSummary>) -> Unit,
): Boolean {
    val cards = linkedMapOf<String, List<CoreReleaseSummary>>()
    val due = mutableListOf<LikedReleaseArtist>()
    var pending = false
    fun snapshot() = publish(cards.values.flatten().distinctBy { it.mbid })
    fun accept(id: String, doc: JsonObject): Boolean {
        cards[id] = homeCatalogueReleaseCards(doc, emptySet(), today, likedArtist = id)
        return doc["refreshing"]?.jsonPrimitive?.contentOrNull == "true"
    }
    for (artist in artists) {
        val page = read(artist.cacheKey(owner))
        val fresh = page != null && runCatching {
            val doc = Json.parseToJsonElement(page.document).jsonObject
            val id = artist.mbid ?: catalogueUuid(doc.getValue("artist_mbid").jsonPrimitive.content)
            val refreshing = accept(id, doc)
            val ttl = if (refreshing) HOME_PENDING_RELEASE_REFRESH_MS else HOME_RELEASE_REFRESH_MS
            val valid = System.currentTimeMillis() - page.observedAtMs in 0 until ttl
            if (valid && refreshing) pending = true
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
            val id = PlaybackNetworkPriority.current.afterAudio {
                withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) { artist.resolve(api) }
            } ?: continue
            val doc = PlaybackNetworkPriority.current.afterAudio {
                withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) { api.artistOverview(id, null) }
            } ?: continue
            if (accept(id, doc)) pending = true
            snapshot()
            save(CatalogPage(profile, artist.cacheKey(owner), doc.toString(), System.currentTimeMillis()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ServerFeatureHttpException) {
            if (error.status in listOf(401, 403, 429)) return false
        } catch (_: Exception) {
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
                repeat(3) {
                    var written = false
                    val pending = loadLikedArtistReleases(
                        artists, owner, profile, LocalDate.now(ZoneOffset.UTC),
                        read = { tryCatalogCache { dao.catalogPage(profile, it) } },
                        save = { page -> tryCatalogCache { dao.putCatalogPage(page) }; written = true },
                        server = {
                            try {
                                if (myWaveNetworkAvailable(context)) AutPlayRuntime.serverFeatures(context, binding) else null
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) { null }
                        },
                        publish = { value = it },
                    )
                    if (written) tryCatalogCache { dao.trimCatalogPages(profile) }
                    if (!pending || it == 2) return@repeatOnLifecycle
                    delay(HOME_PENDING_RELEASE_REFRESH_MS)
                }
            }
        }.value
    }
}
