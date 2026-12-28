package app.autplay.ui

import android.content.Context
import android.net.ConnectivityManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import app.autplay.AutPlayRuntime
import app.autplay.application.artist.ArtistLocalTarget
import app.autplay.application.importing.LEGACY_PROFILE_ID
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.dao.ArtistPlaybackRef
import app.autplay.data.local.dao.ArtistPlaybackSource
import app.autplay.download.MediaDownloadComponents
import androidx.media3.exoplayer.offline.Download
import java.io.IOException
import app.autplay.networkAvailability
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flowOf
import app.autplay.application.artist.ArtistAppearance
import app.autplay.application.server.InternetMetadataDiscoveryCard
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

internal data class ArtistRecording(
    val key: String,
    val local: ArtistAppearance?,
    val card: InternetMetadataDiscoveryCard?,
    val publicCount: Long?,
    val guest: Boolean,
) {
    val personalCount: Long? get() = local?.listenCount?.toLong()?.takeIf { it > 0 }
    val count: Long? get() = publicCount ?: personalCount
    val catalogPerformers: List<Pair<String, String>> get() =
        card?.performerLinks().orEmpty()
    val title: String? = card?.title ?: local?.let { appearance ->
        val mainArtist = appearance.performers.firstOrNull()?.name
        if (mainArtist == null) appearance.title else
            app.autplay.application.artist.trackNames(appearance.title, mainArtist, hasArtist = true).title
    }
    val displayKey: String get() = local?.displayKey ?: key
}

// Prefer the public count for a recording, then its local count. Unknown counts come last.
private val artistRecordingOrder = compareByDescending<ArtistRecording> { it.count }
    .thenBy(nullsLast(String.CASE_INSENSITIVE_ORDER)) { it.title }
    .thenBy { it.key }

internal fun artistRecordings(state: CoreProductDetailUiState): List<ArtistRecording> {
    val publicCards = state.publicRecordings.filter { it.entityType == "recording" && it.recordingId == it.entityId }
        .distinctBy { it.entityId }.associateBy { it.entityId }
    val byLocalId = state.libraryRecordings.entries.associate { (mbid, id) -> id to mbid }
    val rows = linkedMapOf<String, ArtistRecording>()
    fun guest(card: InternetMetadataDiscoveryCard?) =
        (card?.rawPayload?.get("guest_artist_ids") as? JsonArray).orEmpty()
            .any { (it as? JsonPrimitive)?.content == state.artistMbid }
    for (local in state.artistAppearances.filter { it.subjectType == "RECORDING" }) {
        val mbid = byLocalId[local.displayKey]
        val key = mbid ?: "library:${local.displayKey}"
        val card = publicCards[mbid]
        rows.putIfAbsent(key, ArtistRecording(key, local, card,
            state.publicCounts[mbid] ?: state.ranking[local.displayKey], local.guest || guest(card)))
    }
    for ((mbid, card) in publicCards) {
        rows.putIfAbsent(mbid, ArtistRecording(mbid, null, card, state.publicCounts[mbid], guest(card)))
    }
    return rows.values.sortedWith(artistRecordingOrder)
}

internal fun artistPlaybackTrackIds(
    rankedRows: List<ArtistRecording>,
    available: List<ArtistPlaybackRef>,
    publicCounts: Map<String, Long>,
): List<String> {
    val availableById = available.associateBy { it.trackId }
    val availableByMbid = available.filter { it.mbid != null }
        .groupBy { it.mbid }.mapValues { (_, variants) ->
            variants.sortedWith(compareByDescending<ArtistPlaybackRef> { it.downloaded }.thenBy { it.trackId }).first()
        }
    val shown = rankedRows.mapTo(hashSetOf()) { it.key }
    // Some ranked recordings already have audio in the library but have no loaded catalogue card.
    val extra = publicCounts.mapNotNull { (mbid, count) ->
        if (mbid !in shown && mbid in availableByMbid) ArtistRecording(mbid, null, null, count, false) else null
    }
    val rows = if (extra.isEmpty()) rankedRows else (rankedRows + extra).sortedWith(artistRecordingOrder)
    return rows.mapNotNull { row ->
        val localId = (row.local?.localTarget as? ArtistLocalTarget.Track)?.localUserTrackRefId
        val direct = availableById[localId]
        val variant = availableByMbid[direct?.mbid ?: row.key]
        if (variant?.downloaded == true) variant else direct ?: variant
    }.distinctBy { it.mbid ?: it.trackId }.sortedByDescending { it.downloaded }.map { it.trackId }
}

internal fun availableArtistRefs(sources: List<ArtistPlaybackSource>, completed: Set<String>): List<ArtistPlaybackRef> =
    sources.groupBy { it.trackId }.mapNotNull { (id, copies) ->
        val downloaded = copies.any { it.downloadId in completed }
        if (downloaded || copies.any { it.fallback }) ArtistPlaybackRef(id, copies.first().mbid, downloaded) else null
    }

// A completed Room intent can outlive a removed Media3 file. Check the index
// once per change, before choosing among equivalent copies of the recording.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun completedDownloads(context: Context): Set<String> = try {
    val index = MediaDownloadComponents.get(context).downloadManager.downloadIndex
    index.getDownloads(Download.STATE_COMPLETED).use { cursor ->
        buildSet { while (cursor.moveToNext()) add(cursor.download.request.id) }
    }
} catch (_: IOException) {
    emptySet()
}

@Composable
internal fun rememberArtistPlaybackTracks(context: Context, binding: ClientEventBinding?, state: CoreProductDetailUiState): List<String> {
    val network = remember(context) { context.getSystemService(ConnectivityManager::class.java) }
    val online by remember(network) { networkAvailability(network) }.collectAsState(initial = network.activeNetwork != null)
    val profile = binding?.serverProfileId?.value ?: LEGACY_PROFILE_ID
    val rows = rememberArtistRecordings(state)
    val refs = remember(rows) {
        rows.mapNotNull { (it.local?.localTarget as? ArtistLocalTarget.Track)?.localUserTrackRefId }
            .distinct().sorted().chunked(400)
    }
    val knownMbids = remember(rows, state.publicCounts) {
        (state.publicCounts.keys + rows.filterNot { it.key.startsWith("library:") }.map { it.key })
            .sorted().chunked(400)
    }
    val vault = binding != null && online
    val available = key(profile, state.target?.stableId, refs, knownMbids, vault) {
        remember {
            val dao = AutPlayRuntime.database(context).searchDao()
            val sources = List(maxOf(refs.size, knownMbids.size)) { i ->
                dao.artistPlaybackRefs(profile, refs.getOrElse(i) { emptyList() }, knownMbids.getOrElse(i) { emptyList() }, vault)
            }
            if (sources.isEmpty()) flowOf(emptyList())
            else combine(sources) { pages ->
                val candidates = pages.flatMap { it }
                val completed = if (candidates.any { it.downloadId != null }) completedDownloads(context) else emptySet()
                availableArtistRefs(candidates, completed)
            }.flowOn(Dispatchers.IO)
        }.collectAsState(initial = emptyList()).value
    }
    return remember(rows, available, state.publicCounts) { artistPlaybackTrackIds(rows, available, state.publicCounts) }
}

@Composable
internal fun rememberArtistRecordings(state: CoreProductDetailUiState): List<ArtistRecording> =
    remember(state.artistAppearances, state.libraryRecordings, state.publicRecordings, state.publicCounts, state.ranking, state.artistMbid) {
        artistRecordings(state)
    }

internal fun rankedArtistCards(
    cards: List<InternetMetadataDiscoveryCard>,
    publicCounts: Map<String, Long>,
): List<InternetMetadataDiscoveryCard> =
    artistRecordings(CoreProductDetailUiState(null, publicRecordings = cards, publicCounts = publicCounts))
        .mapNotNull { it.card }

internal fun InternetMetadataDiscoveryCard.performerLinks(): List<Pair<String, String>> =
    performerLinks(rawPayload["artist_members"] as? JsonArray)

internal fun performerLinks(members: JsonArray?): List<Pair<String, String>> =
    members.orEmpty().mapNotNull { value ->
        val member = value as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
        val id = (member["mbid"] as? JsonPrimitive)?.content ?: return@mapNotNull null
        val name = (member["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        id.takeIf { runCatching { java.util.UUID.fromString(it).toString() == it }.getOrDefault(false) }?.let { it to name }
    }.distinctBy { it.first }
