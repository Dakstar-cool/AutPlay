package app.autplay.ui

import app.autplay.application.artist.normalizedArtistName
import app.autplay.application.server.InternetMetadataDiscoveryCard
import app.autplay.application.server.InternetMetadataDiscoveryEntity
import kotlinx.serialization.json.JsonPrimitive

internal data class SearchEdition(
    val library: List<CoreCollectionUiItem>,
    val catalog: InternetMetadataDiscoveryCard?,
) {
    val title get() = library.firstOrNull()?.title ?: checkNotNull(catalog).title
    val artist get() = library.firstOrNull()?.subtitle ?: catalog?.artist
    val date get() = library.firstOrNull()?.releaseDate ?: catalog?.releaseDate
    val key get() = library.firstOrNull()?.let { "library:" + it.id } ?: checkNotNull(catalog).id
}

internal data class SearchAlbum(val editions: List<SearchEdition>) {
    val first get() = editions.first()
    val key get() = first.key
}

/** Release IDs identify track lists. Group IDs only control which card contains the editions. */
internal fun mergeSearchAlbums(
    library: List<CoreCollectionUiItem>,
    catalog: List<InternetMetadataDiscoveryCard>,
): List<SearchAlbum> {
    val cards = catalog.filter { it.browseTarget?.entity == InternetMetadataDiscoveryEntity.RELEASE }
        .distinctBy { it.entityId }
    val local = library.distinctBy { it.id }
    val publicByEdition = cards.associateBy { it.entityId }
    // A saved catalogue favourite may carry the public release only in its route.
    fun mbid(row: CoreCollectionUiItem) = row.releaseMbid ?: row.id.takeIf { it.startsWith("mb:") }?.removePrefix("mb:")
    val localEditions = local.groupBy { mbid(it)?.let { id -> "mb:" + id } ?: "local:" + it.id }
        .values.map { rows ->
            val card = publicByEdition[mbid(rows.first())]
            // A saved mb: route already opens this exact catalogue detail.
            val targets = rows.filterNot { card != null && it.id == "mb:" + card.entityId }
            SearchEdition(targets, card)
        }
    val linked = localEditions.mapNotNull { it.catalog?.entityId }.toSet()
    val editions = localEditions + cards.filterNot { it.entityId in linked }.map { SearchEdition(emptyList(), it) }
    // A matched MBID bridges the Sona and MusicBrainz group namespaces. Labels alone
    // are not edition evidence, even for the same artist on the same day.
    return editions.linkedSearchResults { edition ->
        val group = (edition.catalog?.rawPayload?.get("release_group_id") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
        val artist = edition.artist?.let(::normalizedArtistName)
        fun scoped(id: String?) = id?.takeIf { it.isNotBlank() }?.let { it + ":" + artist.orEmpty() }
        listOf(scoped(edition.library.firstNotNullOfOrNull { it.releaseGroup }), scoped(group))
    }.map(::SearchAlbum)
}
