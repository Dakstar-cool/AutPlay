package app.autplay

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.recommendation.isWeeklyArtistRelease
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.entity.CatalogPage
import app.autplay.playback.PlaybackNetworkPriority
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val HOME_RELEASE_REFRESH_MS = 60 * 60_000L
internal const val HOME_PENDING_RELEASE_REFRESH_MS = 30_000L

@Composable
internal fun rememberHomeCatalogueReleases(
    context: Context,
    binding: ClientEventBinding?,
    artists: Set<String>,
    visible: Boolean,
    retry: Boolean,
): List<CoreReleaseSummary> {
    if (binding == null || artists.isEmpty()) return emptyList()
    return key(binding, artists) {
        produceState(emptyList<CoreReleaseSummary>(), visible, retry) {
            if (!visible) return@produceState
            val dao = AutPlayRuntime.database(context).catalogProjectionDao()
            val profile = binding.serverProfileId.value
            val today = LocalDate.now()
            val cached = artists.take(10).associateWith { name ->
                val key = "${binding.userId.value}:home-release-v1:${UUID.nameUUIDFromBytes(name.toByteArray(Charsets.UTF_8))}"
                val page = tryCatalogCache { dao.catalogPage(profile, key) }
                key to page
            }

            fun read(page: CatalogPage?): JsonObject? =
                runCatching { page?.document?.let { Json.parseToJsonElement(it).jsonObject } }.getOrNull()

            fun releases(doc: JsonObject?): List<CoreReleaseSummary> =
                runCatching { doc?.let { homeCatalogueReleaseCards(it, artists, today) }.orEmpty() }
                    .getOrDefault(emptyList())

            value = cached.values.flatMap { (_, page) -> releases(read(page)) }
            if (!myWaveNetworkAvailable(context)) return@produceState

            val server = try {
                AutPlayRuntime.serverFeatures(context, binding)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@produceState
            }
            val limit = Semaphore(2)
            val refreshed = coroutineScope {
                cached.map { (name, entry) ->
                    async {
                        limit.withPermit {
                            val (key, page) = entry
                            val doc = read(page)
                            val refreshing = doc?.get("refreshing")?.toString() == "true"
                            val ttl = if (refreshing) HOME_PENDING_RELEASE_REFRESH_MS else HOME_RELEASE_REFRESH_MS
                            if (doc != null && page != null && System.currentTimeMillis() - page.observedAtMs in 0 until ttl) {
                                return@withPermit releases(doc)
                            }
                            try {
                                val fresh = PlaybackNetworkPriority.current.afterAudio {
                                    withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) {
                                        val mbid = doc?.get("artist_mbid")?.jsonPrimitive?.contentOrNull
                                            ?: server.discoveryArtistIdentity(name)
                                            ?: return@withTimeoutOrNull null
                                        server.artistOverview(mbid, null)
                                    }
                                } ?: return@withPermit releases(doc)
                                val parsed = homeCatalogueReleaseCards(fresh, artists, today)
                                tryCatalogCache {
                                    dao.putCatalogPage(CatalogPage(profile, key, fresh.toString(), System.currentTimeMillis()))
                                    dao.trimCatalogPages(profile)
                                }
                                parsed
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                releases(doc)
                            }
                        }
                    }
                }.awaitAll()
            }
            value = refreshed.flatten()
        }.value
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
    return decodeArtistOverview(mbid, document).latest.items.mapNotNull { item ->
        val target = item.browseTarget ?: return@mapNotNull null
        if (followedArtist != null || likedArtist != null) {
            // decodeArtistOverview checks the requested MBID, including joint releases.
            val day = item.releaseDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val maxAge = if (likedArtist != null) 14L else 6L
            if (day == null || day !in today.minusDays(maxAge)..today) return@mapNotNull null
        } else if (!isWeeklyArtistRelease(item.artist, item.releaseDate, artists, today)) return@mapNotNull null
        CoreReleaseSummary(
            target.entityId, item.title, item.artist, item.releaseDate, mbid = target.entityId, catalogueOnly = true,
            fromSubscription = followedArtist != null,
        )
    }
}

internal fun mergeHomeWeeklyReleases(
    local: List<CoreReleaseSummary>,
    catalogue: List<CoreReleaseSummary>,
    followed: List<CoreReleaseSummary> = emptyList(),
    library: List<CoreReleaseSummary> = emptyList(),
    liked: List<CoreReleaseSummary> = emptyList(),
): List<CoreReleaseSummary> {
    val explicit = (followed + liked).distinctBy { it.mbid ?: it.stableId }
    val owned = if (explicit.isEmpty()) emptyMap() else (library + local)
        .filter { it.mbid != null && !it.catalogueOnly }.associateBy { it.mbid }
    val preferred = explicit.map { card ->
        owned[card.mbid]?.copy(fromSubscription = card.fromSubscription, releaseDateText = card.releaseDateText) ?: card
    }
    return (preferred + local + catalogue).distinctBy { it.mbid ?: it.stableId }
        .sortedByDescending { it.releaseDateText }
}

/** Re-read membership on return from the artist or another device. Cache public pages only. */
@Composable
internal fun rememberFollowedReleases(
    context: Context, binding: ClientEventBinding?, visible: Boolean, retry: Boolean,
): List<CoreReleaseSummary> {
    if (!subscriptionsAvailable || !visible || binding == null) return emptyList()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return key(binding, retry) {
        produceState(emptyList<CoreReleaseSummary>(), lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val server = try {
                    AutPlayRuntime.serverFeatures(context, binding)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    value = emptyList()
                    return@repeatOnLifecycle
                }
                val artists = try {
                    PlaybackNetworkPriority.current.afterAudio { server.subscribedArtists() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    value = emptyList()
                    return@repeatOnLifecycle
                }
                val today = LocalDate.now()
                val profile = binding.serverProfileId.value
                val dao = AutPlayRuntime.database(context).catalogProjectionDao()
                val results = linkedMapOf<String, List<CoreReleaseSummary>>()
                fun snapshot() = results.values.flatten().distinctBy { it.mbid }
                val due = mutableListOf<String>()
                fun pageKey(id: String) = "${binding.userId.value}:home-follow-v1:$id"
                fun cards(doc: JsonObject, id: String) = homeCatalogueReleaseCards(doc, emptySet(), today, id)
                for (id in artists) {
                    val page = tryCatalogCache { dao.catalogPage(profile, pageKey(id)) }
                    val fresh = page != null && runCatching {
                        val doc = Json.parseToJsonElement(page.document).jsonObject
                        results[id] = cards(doc, id)
                        val pending = doc["refreshing"]?.jsonPrimitive?.contentOrNull == "true"
                        val ttl = if (pending) HOME_PENDING_RELEASE_REFRESH_MS else HOME_RELEASE_REFRESH_MS
                        System.currentTimeMillis() - page.observedAtMs in 0 until ttl
                    }.getOrDefault(false)
                    if (!fresh) due += id
                }
                value = snapshot()
                // One in flight, behind audio. Do not start a coroutine per subscription.
                for (id in due) {
                    try {
                        val doc = PlaybackNetworkPriority.current.afterAudio {
                            withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) { server.artistOverview(id, null) }
                        } ?: continue
                        results[id] = cards(doc, id)
                        value = snapshot()
                        tryCatalogCache {
                            dao.putCatalogPage(CatalogPage(profile, pageKey(id), doc.toString(), System.currentTimeMillis()))
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: app.autplay.application.server.ServerFeatureHttpException) {
                        if (failure.status in listOf(401, 403, 429)) break
                    } catch (_: Exception) {
                        // A missing catalogue page cannot suppress another artist.
                    }
                }
                if (due.isNotEmpty()) tryCatalogCache { dao.trimCatalogPages(profile) }
            }
        }.value
    }
}
