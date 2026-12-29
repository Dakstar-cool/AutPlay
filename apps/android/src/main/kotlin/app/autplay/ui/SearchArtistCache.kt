package app.autplay.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import app.autplay.AutPlayRuntime
import app.autplay.application.artist.normalizedArtistName
import app.autplay.application.server.InternetMetadataDiscoveryCard
import app.autplay.artistOverviewCacheKey
import app.autplay.decodeArtistOverview
import app.autplay.tryCatalogCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** Read existing evidence only for collisions. Never fetch an artist page to resolve a search hit. */
@Composable
internal fun rememberSearchArtistEvidence(
    profile: String,
    user: String,
    library: List<CoreArtistUiItem>,
    catalog: List<InternetMetadataDiscoveryCard>,
): Map<String, SearchArtistEvidence> {
    val context = LocalContext.current
    val collisions = remember(library, catalog) {
        val names = library.mapTo(mutableSetOf()) { normalizedArtistName(it.name) }
        catalog.groupBy { normalizedArtistName(it.title) }
            .filter { (name, cards) -> cards.size > 1 || name in names }
            .values.flatten().map { it.entityId }
    }
    if (collisions.isEmpty()) return emptyMap()
    return key(profile, user) {
        var links by remember { mutableStateOf<Map<String, SearchArtistEvidence>>(emptyMap()) }
        LaunchedEffect(collisions) {
            val missing = collisions.filterNot(links::containsKey)
            if (missing.isEmpty()) return@LaunchedEffect
            val db = AutPlayRuntime.database(context)
            val found = withContext(Dispatchers.IO) {
                tryCatalogCache {
                    val confirmed = db.artistExclusions().resolved(profile, user).groupBy { it.mbid }
                    missing.associateWith { id ->
                        val cached = db.catalogProjectionDao().catalogPage(profile, artistOverviewCacheKey(user, id))
                        val overview = cached?.let {
                            runCatching { decodeArtistOverview(id, Json.parseToJsonElement(it.document).jsonObject) }.getOrNull()
                        }
                        SearchArtistEvidence(
                            libraryIds = (confirmed[id].orEmpty().map { it.id } + listOfNotNull(overview?.libraryArtistId)).toSet(),
                            recordings = overview?.tracks?.items.orEmpty().mapNotNull { it.recordingId }.toSet(),
                            releases = (overview?.releases?.items.orEmpty() + overview?.latest?.items.orEmpty())
                                .mapNotNull { it.releaseId }.toSet(),
                        )
                    }
                }
            }
            if (found != null) links = links + found
        }
        links
    }
}
