package app.autplay

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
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

private const val HOME_RELEASE_REFRESH_MS = 60 * 60_000L
private const val HOME_PENDING_RELEASE_REFRESH_MS = 30_000L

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
): List<CoreReleaseSummary> {
    val mbid = document.getValue("artist_mbid").jsonPrimitive.content
    return decodeArtistOverview(mbid, document).latest.items.mapNotNull { item ->
        val target = item.browseTarget ?: return@mapNotNull null
        if (!isWeeklyArtistRelease(item.artist, item.releaseDate, artists, today)) return@mapNotNull null
        CoreReleaseSummary(
            target.entityId, item.title, item.artist, item.releaseDate, mbid = target.entityId, catalogueOnly = true,
        )
    }
}

internal fun mergeHomeWeeklyReleases(
    local: List<CoreReleaseSummary>,
    catalogue: List<CoreReleaseSummary>,
): List<CoreReleaseSummary> = (local + catalogue)
    .distinctBy { it.mbid ?: it.stableId }
    .sortedByDescending { it.releaseDateText }
