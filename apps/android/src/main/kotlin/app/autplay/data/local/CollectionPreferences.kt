package app.autplay.data.local

import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.PrimaryKey
import androidx.room3.Query
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.artist.artistScope
import app.autplay.application.artist.displayArtists
import app.autplay.application.artist.likedArtistKey
import app.autplay.application.artist.normalizedArtistName
import app.autplay.application.portableaccount.PortableAccountDataCodec
import app.autplay.application.portableaccount.PortableAccountDataRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.util.Locale

/** An append records both the preference change and its local ordering, including unlikes. */
@Entity(tableName = "collection_preference_event", indices = [Index(value = ["owner", "kind", "target"])])
data class CollectionPreferenceEvent(@PrimaryKey(autoGenerate = true) val sequence: Long = 0,
    val owner: String, val kind: String, val target: String, val liked: Boolean, val route: String? = null, val label: String? = null)

data class PreferenceCandidate(val ref: String, val kind: String, val target: String)

fun artistPreferenceTarget(artist: ArtistSummary): String =
    if (artist.preferenceByName)
        "tag:" + artist.name.trim().lowercase(Locale.ROOT)
    else artist.key.artistId.value

@Dao
interface CollectionPreferenceDao {
    @Insert suspend fun record(event: CollectionPreferenceEvent)
    @Query("SELECT liked FROM collection_preference_event WHERE owner=:owner AND kind=:kind AND target=:target ORDER BY sequence DESC LIMIT 1")
    fun observe(owner: String, kind: String, target: String): Flow<Boolean?>

    @Query("""SELECT e.* FROM collection_preference_event e WHERE owner=:owner AND liked=1 AND
        sequence=(SELECT max(sequence) FROM collection_preference_event n
            WHERE n.owner=e.owner AND n.kind=e.kind AND n.target=e.target)""")
    fun observeFavorites(owner: String): Flow<List<CollectionPreferenceEvent>>

    @Query("""SELECT e.* FROM collection_preference_event e WHERE owner=:owner AND kind='artist'
        AND sequence>:after AND sequence=(SELECT max(sequence) FROM collection_preference_event n
            WHERE n.owner=e.owner AND n.kind=e.kind AND n.target=e.target)
        ORDER BY sequence LIMIT :limit""")
    suspend fun legacyArtistPage(owner: String, after: Long, limit: Int): List<CollectionPreferenceEvent>

    @Query("""WITH candidates AS (
        SELECT u.* FROM user_track_ref u WHERE u.server_profile_id=:profile AND u.deleted_at_ms IS NULL
            AND u.local_user_track_ref_id IN (:ids)
    )
    SELECT u.local_user_track_ref_id AS ref,'artist' AS kind,n.server_artist_id AS target
    FROM candidates u JOIN catalog_artist_credit_link l ON l.server_profile_id=u.server_profile_id
        AND l.subject_type='RECORDING' AND l.subject_server_id=u.server_recording_id AND l.deleted_at_ms IS NULL
        AND l.owner_scope_complete=1
    JOIN artist_credit_name_projection n ON n.server_profile_id=l.server_profile_id AND n.server_artist_credit_id=l.server_artist_credit_id
    UNION ALL SELECT u.local_user_track_ref_id,'artist','mb:' || json_extract(c.document,'$.artist_mbid')
        FROM candidates u JOIN catalog_artist_credit_link l ON l.server_profile_id=u.server_profile_id
            AND l.subject_type='RECORDING' AND l.subject_server_id=u.server_recording_id
            AND l.owner_scope_complete=1 AND l.deleted_at_ms IS NULL
        JOIN artist_credit_name_projection n ON n.server_profile_id=l.server_profile_id
            AND n.server_artist_credit_id=l.server_artist_credit_id
        JOIN catalog_page c ON c.profile=:profile AND c.pageKey='ranking-v2:' || :owner || ':' || n.server_artist_id
        WHERE json_extract(c.document,'$.artist_mbid') IS NOT NULL
    UNION ALL SELECT u.local_user_track_ref_id,'credit',coalesce(json_extract(m.payload_json,'$.fields.artist'),u.raw_artist,'')
        FROM candidates u LEFT JOIN track_metadata_projection m ON m.server_profile_id=u.server_profile_id AND m.local_user_track_ref_id=u.local_user_track_ref_id
    UNION ALL SELECT u.local_user_track_ref_id,'album',rt.local_release_id
        FROM candidates u JOIN release_track_projection rt ON rt.local_recording_id=u.local_recording_id
    UNION ALL SELECT u.local_user_track_ref_id,'album',coalesce('mb:' || e.releaseMbid, 'catalog-edition:' || e.releaseId)
        FROM candidates u JOIN catalog_edition_track e ON e.profile=:profile AND e.recordingId=u.server_recording_id AND e.deleted=0
    UNION ALL SELECT u.local_user_track_ref_id,'album',CASE WHEN json_extract(m.payload_json,'$.album_group_v1.provider')='MUSICBRAINZ'
        THEN 'mb:' || json_extract(m.payload_json,'$.album_group_v1.release_id')
        ELSE 'metadata-album:' || json_extract(m.payload_json,'$.album_group_v1.key') END
        FROM candidates u JOIN track_metadata_projection m ON m.server_profile_id=u.server_profile_id
        AND m.local_user_track_ref_id=u.local_user_track_ref_id WHERE json_extract(m.payload_json,'$.album_group_v1.key') IS NOT NULL""")
    suspend fun candidates(owner: String, profile: String, ids: List<String>): List<PreferenceCandidate>
}

internal data class CollectionFavoriteState(
    val favorites: List<CollectionPreferenceEvent> = emptyList(),
    val artistKeysByRoute: Map<String, String> = emptyMap(),
)

internal fun AutPlayDatabase.observeCollectionFavorites(owner: String, profile: String?): Flow<List<CollectionPreferenceEvent>> =
    observeCollectionFavoriteState(owner, profile).map { it.favorites }

internal fun AutPlayDatabase.observeCollectionFavoriteState(owner: String, profile: String?): Flow<CollectionFavoriteState> {
    val local = collectionPreferences().observeFavorites(owner)
    if (owner == PortableAccountDataRepository.STANDALONE_PROFILE) return local.map { CollectionFavoriteState(it) }
    return combine(local, portableAccountDao().observeArtistPreferences(owner)) { legacy, records ->
        val preferences = records.sortedBy { it.contentHash }.map { PortableAccountDataRepository.decode(it).document }
            .sortedBy { it.getValue("updated_at_ms").jsonPrimitive.long }
        fun tagRoute(target: String) =
            likedArtistKey(artistScope(profile), normalizedArtistName(target.removePrefix("tag:"))).artistId.value
        val keysByRoute = preferences.flatMap { document ->
            val key = document.getValue("artist_key").jsonPrimitive.content
            PortableAccountDataCodec.artistAliases(document).mapNotNull { alias ->
                alias.substringAfter('/').takeIf { alias.substringBefore('/') == profile }?.let { it to key }
            }
        }.groupBy({ it.first }, { it.second }).mapNotNull { (route, keys) ->
            keys.distinct().singleOrNull()?.let { route to it }
        }.toMap()
        fun artistTarget(key: String, route: String?): String =
            keysByRoute[route] ?: keysByRoute[if (key.startsWith("tag:")) tagRoute(key) else key] ?: key
        val favorites = legacy.associateByTo(linkedMapOf()) {
            it.kind to if (it.kind == "artist") artistTarget(it.target, it.route) else it.target
        }
        for (document in preferences) {
            val savedKey = document.getValue("artist_key").jsonPrimitive.content
            val target = artistTarget(savedKey, null)
            val key = "artist" to target
            val original = favorites.remove(key)
            if (!document.getValue("liked").jsonPrimitive.boolean) continue
            val name = document.getValue("name").jsonPrimitive.contentOrNull ?: original?.label
            val route = original?.route ?: if (target.startsWith("tag:")) tagRoute(target) else target
            favorites[key] = CollectionPreferenceEvent(owner = owner, kind = "artist", target = target,
                liked = true, route = route, label = name)
        }
        CollectionFavoriteState(favorites.values.toList(), keysByRoute)
    }.flowOn(Dispatchers.Default)
}

/** A collection like can move a candidate up two positions without adding tracks to the queue. */
internal suspend fun AutPlayDatabase.preferCollections(owner: String, profile: String, ids: List<String>): List<String> {
    val liked = buildSet {
        observeCollectionFavorites(owner, profile.takeUnless { it == PortableAccountDataRepository.STANDALONE_PROFILE }).first().forEach { favorite ->
            add(favorite.kind to favorite.target)
            favorite.route?.let { add(favorite.kind to it) }
            if (favorite.kind == "artist" && favorite.target == "mb:" + app.autplay.application.artist.ARTIST_25_17_MBID) {
                add("artist" to "tag:25/17")
            }
        }
    }
    if (liked.isEmpty() || ids.size < 2) return ids
    val boosted = ids.chunked(500).flatMap { collectionPreferences().candidates(owner, profile, it) }.filter { row ->
        if (row.kind == "credit") displayArtists(row.target).any { ("artist" to "tag:${it.lowercase(Locale.ROOT)}") in liked }
        else (row.kind to row.target) in liked
    }.mapTo(hashSetOf()) { it.ref }
    return ids.withIndex().sortedBy { it.index - if (it.value in boosted) 2 else 0 }.map { it.value }
}
