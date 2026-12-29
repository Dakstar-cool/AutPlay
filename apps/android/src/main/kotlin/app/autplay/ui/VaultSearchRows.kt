package app.autplay.ui

/** Source results may split a weak local match. Use the actual merged snapshot, including
 * matches with a provider, but never let provider ordering decide a tie in Vault. */
internal fun SearchScreenUiState.autoTracks(
    rows: List<SearchTrackRow>,
    sourceKeys: List<String>? = null,
): List<VaultAutoHit.Track> {
    val localRank = results.withIndex().associate { it.value.id to it.index }
    val vaultRank = visibleVaultTracks.withIndex().associate { it.value.id to it.index + results.size }
    var index = 0
    return rows.mapNotNull { row ->
        val source = if (row.sources.isEmpty()) null else sourceKeys?.get(index++)
        when {
            row.local == null && row.vault == null -> source?.let { VaultAutoHit.Track(row, it) }
            source == null && row.sources.isNotEmpty() -> VaultAutoHit.Track(row.copy(sources = emptyList()))
            else -> VaultAutoHit.Track(row)
        }
    }.sortedBy { localRank[it.local?.id] ?: vaultRank[it.vault?.id] ?: Int.MAX_VALUE }
}

internal data class VaultAutoPlacement(
    val rows: VaultAutoResults,
    val inline: Map<String, Int>,
)

/** Reuse the previous order while ranking another page of the same query. Never
 * keep an action or a collection target that disappeared from the latest snapshot. */
internal data class VaultRankInput(
    val tracks: List<VaultAutoHit.Track>,
    val artists: List<CoreArtistUiItem>,
    val albums: List<CoreCollectionUiItem>,
    val catalog: InternetAutoCatalog = InternetAutoCatalog(),
) {
    fun retain(previous: VaultAutoResults): VaultAutoResults {
        val current = tracks.associateBy { it.key }
        val artistIds = artists.mapTo(hashSetOf()) { it.id }
        val availableAlbums = albums.toSet()
        fun keep(hit: VaultAutoHit): VaultAutoHit? = when (hit) {
            is VaultAutoHit.Track -> current[hit.key]
            is VaultAutoHit.Collection -> when {
                hit.searchAlbum != null -> hit.takeIf {
                    hit.searchAlbum.editions.all { edition -> availableAlbums.containsAll(edition.library) &&
                        (edition.catalog == null || edition.catalog in catalog.albums) }
                }
                hit.searchArtist != null -> hit.takeIf {
                    (hit.targetId == null || hit.targetId in artistIds) &&
                        catalog.artists.containsAll(hit.searchArtist.catalog)
                }
                hit.targetId != null -> hit.takeIf { hit.targetId in artistIds }
                else -> {
                    val members = hit.members.mapNotNull { old -> current[old.key]?.takeIf {
                        it.local == old.local && it.vault == old.vault
                    } }
                    if (members.isEmpty()) null else hit.copy(members = members)
                }
            }
        }
        return VaultAutoResults(previous.best.mapNotNull(::keep), previous.more.mapNotNull(::keep))
    }
}

/** An exact library hit or an expanded collection can borrow an existing provider row
 * with all its actions. Every other provider match stays in its original section. */
internal fun VaultAutoResults.placeTracks(grouped: List<SearchTrackRow>?, expanded: String?,
    sourceKeys: List<String>? = null): VaultAutoPlacement {
    val visible = expand(expanded)
    if (grouped == null) return VaultAutoPlacement(visible, emptyMap())
    val providers = buildMap {
        var index = 0
        for (row in grouped) {
            if (row.sources.isEmpty()) continue
            if (row.local != null || row.vault != null) put(row.libraryKey, index)
            else if (sourceKeys != null) put(sourceKeys[index], index)
            index++
        }
    }
    if (providers.isEmpty()) return VaultAutoPlacement(visible, emptyMap())
    val promoted = visible.best.mapTo(hashSetOf()) { it.key }
    if (expanded != null) {
        val selected = (best + more).firstOrNull { it.key == expanded } as? VaultAutoHit.Collection
        selected?.members?.mapTo(promoted) { it.key }
    }
    val inline = providers.filterKeys { it in promoted }
    val more = visible.more.filterNot { it.key in providers && it.key !in inline }
    return VaultAutoPlacement(visible.copy(more = more), inline)
}
