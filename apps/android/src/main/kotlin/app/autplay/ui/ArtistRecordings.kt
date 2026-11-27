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
    val count: Long?,
    val guest: Boolean,
) {
    val catalogPerformers: List<Pair<String, String>> get() =
        card?.performerLinks().orEmpty()
    val title = card?.title ?: local?.let { appearance ->
        val mainArtist = appearance.performers.firstOrNull()?.name
        if (mainArtist == null) appearance.title else
            app.autplay.application.artist.trackNames(appearance.title, mainArtist, hasArtist = true).title
    }
    val displayKey get() = local?.displayKey ?: key
}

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
            state.publicCounts[mbid] ?: state.ranking[local.displayKey] ?: local.listenCount.toLong().takeIf { it > 0 }, local.guest || guest(card)))
    }
    for ((mbid, card) in publicCards) {
        rows.putIfAbsent(mbid, ArtistRecording(mbid, null, card, state.publicCounts[mbid], guest(card)))
    }
    return rows.values.sortedWith(compareByDescending<ArtistRecording> { it.count }
        .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title.orEmpty() }.thenBy { it.key })
}

@Composable
internal fun rememberArtistPlaybackTracks(context: Context, binding: ClientEventBinding?, state: CoreProductDetailUiState,
    rankingLoading: Boolean): List<String> {
    val network = remember(context) { context.getSystemService(ConnectivityManager::class.java) }
    val online by remember(network) { networkAvailability(network) }.collectAsState(initial = network.activeNetwork != null)
    if (online && rankingLoading && state.publicCounts.isEmpty() && state.ranking.isEmpty()) return emptyList()
    val profile = binding?.serverProfileId?.value ?: LEGACY_PROFILE_ID
    val rows = remember(state.artistAppearances, state.libraryRecordings, state.publicRecordings, state.publicCounts, state.ranking, state.artistMbid) {
        artistRecordings(state)
    }
    return key(profile, state.target?.stableId, rows, state.publicCounts, state.ranking, online) {
        remember {
            val refs = rows.mapNotNull { (it.local?.localTarget as? ArtistLocalTarget.Track)?.localUserTrackRefId }.distinct().chunked(400)
            val knownMbids = (state.publicCounts.keys + rows.filterNot { it.key.startsWith("library:") }.map { it.key }).chunked(400)
            val dao = AutPlayRuntime.database(context).searchDao()
            val sources = List(maxOf(refs.size, knownMbids.size)) { i ->
                dao.artistPlaybackRefs(profile, refs.getOrElse(i) { emptyList() }, knownMbids.getOrElse(i) { emptyList() }, binding != null && online)
            }
            if (sources.isEmpty()) flowOf(emptyList()) else combine(sources) { pages ->
                val available = pages.flatMap { it }
                val ids = available.mapTo(hashSetOf()) { it.trackId }
                val byMbid = available.filter { it.mbid != null }.associateBy { it.mbid }
                val candidates = rows.mapNotNull { row ->
                    val ref = (row.local?.localTarget as? ArtistLocalTarget.Track)?.localUserTrackRefId?.takeIf(ids::contains)
                        ?: byMbid[row.key]?.trackId ?: return@mapNotNull null
                    ref to (state.publicCounts[row.key] ?: state.ranking[row.displayKey])
                }
                val ranked = state.publicCounts.mapNotNull { (mbid, count) -> byMbid[mbid]?.trackId?.let { it to count } }
                val mbids = available.associate { it.trackId to it.mbid }
                (candidates + ranked).sortedByDescending { it.second }
                    .distinctBy { mbids[it.first] ?: it.first }.map { it.first }
            }.flowOn(Dispatchers.Default)
        }.collectAsState(initial = emptyList()).value
    }
}

internal fun InternetMetadataDiscoveryCard.performerLinks(): List<Pair<String, String>> =
        (rawPayload["artist_members"] as? JsonArray).orEmpty().mapNotNull { value ->
            val member = value as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            val id = (member["mbid"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            val name = (member["name"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            id.takeIf { runCatching { java.util.UUID.fromString(it).toString() == it }.getOrDefault(false) }?.let { it to name }
        }
