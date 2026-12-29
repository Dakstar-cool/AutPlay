package app.autplay.ui

import app.autplay.application.artist.normalizedArtistName
import app.autplay.application.server.InternetMetadataDiscoveryCard
import app.autplay.application.server.InternetMetadataDiscoveryEntity

/** Only owner-scoped identities and discographies already present on this device. */
internal data class SearchArtistEvidence(
    val libraryIds: Set<String> = emptySet(),
    val recordings: Set<String> = emptySet(),
    val releases: Set<String> = emptySet(),
)

internal data class SearchArtist(
    val library: CoreArtistUiItem?,
    val catalog: List<InternetMetadataDiscoveryCard>,
) {
    val key get() = library?.let { "artist:" + it.id } ?: catalog.first().id
    val name get() = library?.name ?: catalog.first().title
    val subtitle get() = listOfNotNull(
        library?.country ?: catalog.firstNotNullOfOrNull { it.country },
        library?.subtitle ?: catalog.firstNotNullOfOrNull { it.disambiguation },
    ).filter { it.isNotBlank() }.distinct().joinToString(" · ")
}

private fun compatible(a: String?, b: String?) =
    a.isNullOrBlank() || b.isNullOrBlank() || normalizedArtistName(a) == normalizedArtistName(b)

private fun SearchArtistEvidence.matches(other: SearchArtistEvidence): Boolean? {
    if (releases.any { it in other.releases } || recordings.count { it in other.recordings } >= 2) return true
    if (releases.isNotEmpty() && other.releases.isNotEmpty() ||
        recordings.isNotEmpty() && other.recordings.isNotEmpty()) return false
    return null
}

internal fun mergeSearchArtists(
    library: List<CoreArtistUiItem>,
    catalog: List<InternetMetadataDiscoveryCard>,
    evidence: Map<String, SearchArtistEvidence> = emptyMap(),
): List<SearchArtist> {
    val locals = library.distinctBy { it.id }
    val localByName = locals.groupBy { normalizedArtistName(it.name) }
    val cards = catalog.filter { it.browseTarget?.entity == InternetMetadataDiscoveryEntity.ARTIST }
        .distinctBy { it.entityId }
    val byName = cards.groupBy { normalizedArtistName(it.title) }
    val empty = SearchArtistEvidence()
    fun links(card: InternetMetadataDiscoveryCard) = evidence[card.entityId] ?: empty
    fun sameArtist(a: InternetMetadataDiscoveryCard, b: InternetMetadataDiscoveryCard): Boolean {
        val left = links(a).libraryIds
        val right = links(b).libraryIds
        if (left.isNotEmpty() && right.isNotEmpty()) return left.any { it in right }
        if (!compatible(a.country, b.country) || !compatible(a.disambiguation, b.disambiguation)) return false
        links(a).matches(links(b))?.let { return it }
        // A sparse second listing can complement one described listing. Never collapse
        // a pair of bare IDs, a third namesake, or conflicting country/credit evidence.
        val name = normalizedArtistName(a.title)
        return byName[name]?.size == 2 && localByName[name].orEmpty().size <= 1 &&
            !a.country.isNullOrBlank() && a.country.equals(b.country, ignoreCase = true) &&
            a.disambiguation.isNullOrBlank() != b.disambiguation.isNullOrBlank()
    }
    val groups = mutableListOf<MutableList<InternetMetadataDiscoveryCard>>()
    val groupedByName = mutableMapOf<String, MutableList<MutableList<InternetMetadataDiscoveryCard>>>()
    for (card in cards) {
        val sameName = groupedByName.getOrPut(normalizedArtistName(card.title)) { mutableListOf() }
        val group = sameName.singleOrNull { members -> members.all { sameArtist(it, card) } }
        if (group == null) {
            val newGroup = mutableListOf(card)
            groups.add(newGroup)
            sameName.add(newGroup)
        } else {
            group.add(card)
        }
    }
    val candidates = groups.map { members ->
        val linked = members.flatMap { links(it).libraryIds }.toSet()
        if (linked.isNotEmpty()) {
            locals.singleOrNull { it.id in linked || it.portraitArtistIds.any(linked::contains) }
        } else {
            localByName[normalizedArtistName(members.first().title)].orEmpty().singleOrNull { local ->
                members.all { compatible(local.country, it.country) && compatible(local.subtitle, it.disambiguation) }
            }
        }
    }
    val attached = mutableMapOf<String, List<InternetMetadataDiscoveryCard>>()
    val counts = candidates.filterNotNull().groupingBy { it.id }.eachCount()
    val separate = mutableListOf<SearchArtist>()
    groups.forEachIndexed { index, members ->
        val local = candidates[index]
        val ordered = members.sortedByDescending { !it.disambiguation.isNullOrBlank() }
        val confirmed = members.any { links(it).libraryIds.isNotEmpty() }
        if (local != null && (confirmed || counts[local.id] == 1) && local.id !in attached) {
            attached[local.id] = ordered
        } else separate += SearchArtist(null, ordered)
    }
    return locals.map { SearchArtist(it, attached[it.id].orEmpty()) } + separate
}
