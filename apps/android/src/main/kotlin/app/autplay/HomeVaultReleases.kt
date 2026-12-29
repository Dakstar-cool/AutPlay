package app.autplay

import app.autplay.application.library.TrackMetadata
import app.autplay.application.library.albumGroup
import app.autplay.application.library.editionTargetId
import app.autplay.data.local.dao.CatalogProjectionDao
import app.autplay.data.local.dao.HomeVaultReleaseRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

internal data class HomeVaultTarget(val id: String, val artworkTrackId: String?)

/** Availability is profile-scoped. It never writes a personal save or a like. */
internal fun homeVaultReleaseIds(
    dao: CatalogProjectionDao, profile: String, mbids: List<String>,
): Flow<Map<String, String>> = homeVaultTargets(dao, profile, mbids).map { targets ->
    targets.mapValues { it.value.id }
}

internal fun homeVaultTargets(
    dao: CatalogProjectionDao, profile: String, mbids: List<String>,
): Flow<Map<String, HomeVaultTarget>> {
    if (mbids.isEmpty()) return flowOf(emptyMap())
    // Both branches of the Room query bind the requested IDs.
    val batches = mbids.distinct().chunked(400).map { batch ->
        dao.homeVaultReleases(profile, batch).map(::verifiedVaultTargets)
    }
    return combine(batches) { maps -> buildMap<String, HomeVaultTarget> { maps.forEach { putAll(it) } } }
        .distinctUntilChanged().flowOn(Dispatchers.Default)
}

internal fun vaultReleaseTargets(rows: List<HomeVaultReleaseRow>): Map<String, String> =
    verifiedVaultTargets(rows).mapValues { it.value.id }

internal fun verifiedVaultTargets(rows: List<HomeVaultReleaseRow>): Map<String, HomeVaultTarget> = buildMap {
    for ((mbid, matches) in rows.groupBy { it.mbid }) {
        val editions = matches.mapNotNull { it.editionId }.distinct()
        if (editions.isNotEmpty()) {
            editions.singleOrNull()?.let { id ->
                val ref = matches.filter { it.editionId == id }.mapNotNull { it.trackRef }.minOrNull()
                put(mbid, HomeVaultTarget(editionTargetId(id), ref))
            }
            continue
        }
        // Some acquisitions have confirmed metadata before edition tracks reach this profile.
        val target = matches.firstNotNullOfOrNull { row ->
            val payload = row.metadata ?: return@firstNotNullOfOrNull null
            runCatching { TrackMetadata.decode(Json.parseToJsonElement(payload).jsonObject).albumGroup() }
                .getOrNull()?.takeIf { it.provider == "MUSICBRAINZ" && it.releaseId == mbid }
                ?.let { HomeVaultTarget(it.stableId, row.trackRef) }
        }
        if (target != null) put(mbid, target)
    }
}
