package app.autplay

import android.content.Context
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.server.CATALOG_PAGE_FRESH_MS
import app.autplay.application.server.InternetMetadataDiscoveryCard
import app.autplay.application.server.InternetMetadataDiscoveryCodec
import app.autplay.application.server.SavedCatalogDocument
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.server.albumTracklistKey
import app.autplay.application.server.decodeAlbumTracklist
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.entity.CatalogPage
import app.autplay.playback.PlaybackNetworkPriority
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal fun albumDocumentKey(
    owner: ClientEventBinding, mbid: String?, discogs: String?, title: String?, artist: String?, year: String?,
): String = "${owner.userId.value}:tracklist:" + albumTracklistKey(mbid, discogs, title, artist, year)

internal fun savedAlbumDocument(row: CatalogPage?): SavedCatalogDocument? = row?.let {
    val document = catalogDocument(it)?.get("page") as? JsonObject ?: return@let null
    SavedCatalogDocument(document, it.observedAtMs)
}

private fun catalogDocument(row: CatalogPage): JsonObject? =
    runCatching { Json.parseToJsonElement(row.document).jsonObject }.getOrNull()

private fun CatalogPage.isFresh() = System.currentTimeMillis() - observedAtMs in 0 until CATALOG_PAGE_FRESH_MS

internal suspend fun <T> artistPrefetchRequest(block: suspend () -> T): T? = try {
    PlaybackNetworkPriority.current.afterAudio {
        withTimeoutOrNull(ARTIST_CATALOGUE_REQUEST_TIMEOUT_MS) { block() }
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    // Let the playback collector stop this track's entire batch on a service-wide failure.
    if (error is ServerFeatureHttpException && (error.status == 429 || error.status == 503)) throw error
    null
}

internal suspend fun warmArtistCatalogue(context: Context, owner: ClientEventBinding, summary: ArtistSummary) {
    val dao = AutPlayRuntime.database(context).catalogProjectionDao()
    val server = AutPlayRuntime.serverFeatures(context, owner)
    val profile = owner.serverProfileId.value
    val ownerId = owner.userId.value
    suspend fun save(key: String, document: JsonObject) {
        tryCatalogCache {
            dao.putCatalogPage(CatalogPage(profile, key, document.toString(), System.currentTimeMillis()))
            dao.trimCatalogPages(profile)
        }
    }
    val artist = summary.key.artistId.value
    val rankingKey = artistRankingCacheKey(ownerId, artist)
    val cached = tryCatalogCache { dao.catalogPage(profile, rankingKey) }
    val cachedRanking = cached?.let(::catalogDocument)
    val ranking = if (cached?.isFresh() == true) cachedRanking else {
        val fresh = artistPrefetchRequest { server.artistRanking(artist, summary.name, summary.countryCode, summary.disambiguation) }
        if (fresh != null && fresh["ranking_available"]?.toString() != "false") save(rankingKey, fresh)
        fresh ?: cachedRanking
    }
    val mbid = ranking?.get("artist_mbid")?.jsonPrimitive?.contentOrNull ?: return
    val overviewKey = artistOverviewCacheKey(ownerId, mbid)
    val saved = tryCatalogCache { dao.catalogPage(profile, overviewKey) }
    val previousOverview = saved?.let(::catalogDocument)
        ?.let { runCatching { decodeArtistOverview(mbid, it) }.getOrNull() }
    val overview = if (saved?.isFresh() == true && previousOverview?.refreshing == false) previousOverview else {
        val response = artistPrefetchRequest { server.artistOverview(mbid, previousOverview?.baselineId) }
        val fresh = response?.let { runCatching { decodeArtistOverview(mbid, it, previousOverview) }.getOrNull() }
        if (fresh != null) {
            save(overviewKey, JsonObject(response + mapOf(
                "tracks" to fresh.tracks.rawPayload, "releases" to fresh.releases.rawPayload,
            )))
        }
        fresh ?: previousOverview
    }

    val releases = linkedMapOf<String, InternetMetadataDiscoveryCard>()
    fun addReleases(cards: List<InternetMetadataDiscoveryCard>) {
        cards.filter { it.entityType == "release" }.forEach { releases.putIfAbsent(it.entityId, it) }
    }
    addReleases(overview?.latest?.items.orEmpty())
    for (editions in listOf(true, false)) {
        var offset: Int? = 0
        while (offset != null) {
            val current = offset
            val key = artistCatalogCacheKey(ownerId, mbid, editions, current)
            val old = tryCatalogCache { dao.catalogPage(profile, key) }
            val decoded = old?.let(::catalogDocument)?.let { document ->
                runCatching { InternetMetadataDiscoveryCodec.decode(document) }.getOrNull()
            }?.takeIf { it.offset == current && it.limit == 25 }
            val overviewPage = if (editions) overview?.releases else overview?.tracks
            val page = when {
                decoded != null && old.isFresh() && !decoded.truncated -> decoded
                current == 0 && overviewPage != null && !overviewPage.truncated -> {
                    save(key, overviewPage.rawPayload)
                    overviewPage
                }
                else -> {
                    val fresh = artistPrefetchRequest {
                        if (editions) server.discoveryArtistReleases(mbid, offset = current)
                        else server.discoveryArtistTracks(mbid, offset = current)
                    }?.takeIf { it.offset == current && it.limit == 25 }
                    if (fresh != null) save(key, fresh.rawPayload)
                    fresh ?: decoded ?: break
                }
            }
            if (editions) addReleases(page.items)
            offset = page.nextOffset?.takeIf { it > current }
        }
    }

    // Album documents use the same persistent keys as the foreground album screen.
    for ((id, card) in releases) {
        val key = albumDocumentKey(owner, id, null, card.title, card.artist, null)
        val old = tryCatalogCache { dao.catalogPage(profile, key) }
        if (old?.isFresh() == true && savedAlbumDocument(old) != null) continue
        val document = artistPrefetchRequest { server.albumTracklistDocument(id, null, card.title, card.artist, null) } ?: continue
        if (runCatching { decodeAlbumTracklist(document) }.isFailure) continue
        save(key, buildJsonObject { put("page", document) })
    }
}
