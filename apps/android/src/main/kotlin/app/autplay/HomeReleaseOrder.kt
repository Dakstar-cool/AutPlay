package app.autplay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import app.autplay.application.artist.artistSearchKey
import app.autplay.application.artist.displayArtists
import app.autplay.application.library.CoreLibraryEntrySummary
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.CollectionPreferenceEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class ReleaseTaste(
    val hearts: Set<String> = emptySet(),
    val likes: Map<String, Int> = emptyMap(),
    val listenedMs: Map<String, Long> = emptyMap(),
)

@Composable
internal fun rememberReleaseTaste(
    binding: ClientEventBinding?, entries: List<CoreLibraryEntrySummary>,
    favorites: List<CollectionPreferenceEvent>, listenedMs: Map<String, Long>,
): ReleaseTaste {
    if (binding == null) return ReleaseTaste()
    val hearts = remember(binding, favorites) {
        favorites.asSequence().filter { it.owner == binding.userId.value && it.kind == "artist" && it.liked }
            .map { releaseHeartKey(it.target) }.toSet()
    }
    // Never carry the previous owner's counts while the new library is being read.
    val likes = key(binding) {
        produceState<Map<String, Int>>(emptyMap(), entries) {
            value = withContext(Dispatchers.Default) { releaseLikes(binding.serverProfileId.value, entries) }
        }.value
    }
    return remember(hearts, likes, listenedMs) { ReleaseTaste(hearts, likes, listenedMs) }
}

internal fun releaseHeartKey(target: String): String =
    if (target.startsWith("tag:")) "tag:" + artistSearchKey(target.removePrefix("tag:")) else target

/** The library projection has already merged aliases of the same recording. */
internal fun releaseLikes(profile: String, entries: List<CoreLibraryEntrySummary>): Map<String, Int> {
    val result = mutableMapOf<String, Int>()
    val seen = hashSetOf<String>()
    for (entry in entries) {
        if (entry.serverProfileId != profile || !entry.loved || entry.removed) continue
        val artist = entry.artistName?.takeIf { it.isNotBlank() } ?: continue
        if (!seen.add(entry.serverRecordingId ?: entry.localUserTrackRefId)) continue
        for (name in displayArtists(artist).map(::artistSearchKey).distinct()) {
            if (name.length in 1..500) result[name] = (result[name] ?: 0) + 1
        }
    }
    return result
}

private data class ArtistPriority(val heart: Boolean, val likes: Int, val listenedMs: Long)
private val priority = compareByDescending<ArtistPriority> { it.heart }
    .thenByDescending { it.likes }.thenByDescending { it.listenedMs }

/** Rank already playable cards. Group selection and the last playable fallback stay chronological. */
internal fun orderReleases(
    cards: List<CoreReleaseSummary>, sources: List<CoreReleaseSummary>, taste: ReleaseTaste,
): List<CoreReleaseSummary> {
    if (cards.size < 2) return cards
    val pages = sources.filter { it.artistMbid != null }
    // Only a solo credit can attach a name to a page. A shared billing is not an alias.
    val names = pages.mapNotNull { page ->
        val solo = displayArtists(page.artistName.orEmpty()).singleOrNull() ?: return@mapNotNull null
        artistSearchKey(solo) to requireNotNull(page.artistMbid)
    }
    val unique = names.groupBy({ it.first }, { it.second })
        .mapValues { (_, ids) -> ids.distinct().singleOrNull() }
    val aliases = names.distinct().filter { (name, id) -> unique[name] == id }.groupBy({ it.second }, { it.first })
    val byEdition = pages.groupBy { it.mbid }
    val scores = mutableMapOf<String, ArtistPriority>()
    fun score(id: String, local: String?, keys: List<String>) {
        val candidate = ArtistPriority(
            id in taste.hearts || local in taste.hearts || keys.any { "tag:$it" in taste.hearts },
            keys.maxOfOrNull { taste.likes[it] ?: 0 } ?: 0,
            keys.maxOfOrNull { taste.listenedMs[it] ?: 0L } ?: 0L,
        )
        val old = scores[id]
        if (old == null || priority.compare(candidate, old) < 0) scores[id] = candidate
    }
    val groups = cards.map { card ->
        val ids = byEdition[card.mbid].orEmpty().map { page ->
            val artist = requireNotNull(page.artistMbid)
            val id = "mb:" + artist
            score(id, page.libraryArtistId, aliases[artist].orEmpty())
            id
        }
        // A collaboration can be the only release for all participants. In that case
        // consider its credits for this card, without assigning guest names to a page.
        val credits = displayArtists(card.artistName.orEmpty())
        val extra = if (ids.isEmpty() || credits.size > 1) credits.mapNotNull { artist ->
            val name = artistSearchKey(artist)
            if (name in unique && unique[name] == null) return@mapNotNull null
            val id = unique[name]?.let { "mb:$it" } ?: "tag:$name"
            score(id, null, listOf(name))
            id
        } else emptyList()
        ids + extra
    }
    val order = compareBy<String, ArtistPriority>(priority) { scores.getValue(it) }.thenBy { it }
    val owner = groups.map { it.minWithOrNull(order) }
    val byArtist = cards.indices.groupBy { owner[it] }
    val artists = byArtist.keys.filterNotNull().sortedWith(
        compareBy<String, ArtistPriority>(priority) { scores.getValue(it) }
            .thenByDescending { key -> byArtist.getValue(key).maxOf { cards[it].releaseDateText.orEmpty() } }
            .thenBy { it }
    )
    val ranks = artists.withIndex().associate { it.value to it.index }
    return cards.mapIndexed { i, card -> card.copy(artistRank = ranks[owner[i]] ?: Int.MAX_VALUE) }
        .sortedWith(compareBy<CoreReleaseSummary> { it.artistRank }.thenByDescending { it.releaseDateText }
            .thenBy { it.mbid ?: it.stableId })
}
